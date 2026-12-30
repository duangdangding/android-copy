package com.clipditto.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.core.widget.addTextChangedListener
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.clipditto.app.App
import com.clipditto.app.R
import com.clipditto.app.data.ClipItem
import com.clipditto.app.data.ClipRepository
import com.clipditto.app.data.ClipType
import com.clipditto.app.sync.relay.RelaySyncManager
import com.clipditto.app.ui.DetailPreview
import com.clipditto.app.ui.HistoryAdapter
import com.clipditto.app.ui.ItemActionButtons
import com.clipditto.app.ui.MainActivity
import com.clipditto.app.ui.SwipeActions
import com.clipditto.app.ui.showExpanded
import com.clipditto.app.util.AppSettings
import com.clipditto.app.util.CustomBackground
import com.clipditto.app.util.FuzzySearch
import com.clipditto.app.util.Haptics
import com.clipditto.app.util.MediaFiles
import com.clipditto.app.util.StorageStats
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 核心服务：
 * 1. 前台服务常驻，监听系统剪贴板变化并存入数据库；
 * 2. 悬浮球：单击展开/收起剪贴板列表面板，可拖动；
 * 3. 点击列表项：文字 -> 直接粘贴到当前输入框（需无障碍），媒体 -> 放回系统剪贴板。
 *
 * Android 10+ 后台无法直接读剪贴板，这里用"1px 不可见聚焦悬浮窗"临时夺取窗口焦点后再读取。
 */
class ClipboardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var wm: WindowManager
    private lateinit var clipboard: ClipboardManager
    private lateinit var repo: ClipRepository

    private var ballView: View? = null
    private var panelView: View? = null
    private var focusTrickView: View? = null

    /** 自己往剪贴板写内容时置为 true，避免监听器再次入库 */
    @Volatile
    private var ignoreNextChange = false

    /** 暂停监听期间发生过复制 */
    @Volatile
    private var dirtyWhilePaused = false

    /** 恢复监听时的剪贴板"基线"：暂停期间复制的内容永不补录 */
    @Volatile
    private var baselineSig: String? = null

    /** 最近一次已处理的剪贴板签名：签名未变则跳过，避免重复入库/置顶。
     *  持久化存储：进程重启后也记得，删除记录后残留的剪贴板内容不会被重新捕获 */
    private var lastHandledSig: String?
        get() = getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_HANDLED_SIG, null)
        set(value) = getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_HANDLED_SIG, value).apply()

    /** 上次轮询时间（节流用） */
    @Volatile
    private var lastPollAt = 0L

    /**
     * 系统剪贴板变化回调是否送达过（仅作日志诊断用）。
     * 部分 ROM（如 HyperOS）对后台监听不下发回调；回调是否可用不再影响读取策略——
     * 无 Shizuku 时统一等面板/主页打开再补读
     */
    @Volatile
    private var systemCallbackSeen = false

    /** 上一次轮询是否读到了新内容：命中则跳过一次补读，减少焦点悬浮窗的添加/移除次数 */
    @Volatile
    private var lastPollFoundNew = false

    /**
     * 主页是否在前台。此时本应用持有窗口焦点，读剪贴板无需 1px 悬浮窗抢焦点；
     * 也作为"界面打开中，允许读取"的判定之一
     */
    @Volatile
    var mainForeground = false

    /**
     * 无障碍服务检测到可能的复制行为时回调。
     *
     * 2026-10-12 起：无 Shizuku 时不再做任何事件驱动读取——每次读取都要
     * 添加/移除一次抢焦点的 1px 悬浮窗，复制/滑动/窗口切换途中触发都会卡屏。
     * 剪贴板内容留在系统里，等悬浮面板或主页打开时统一补读。
     * 只有 Shizuku 通道（shell 身份读取，无界面副作用）才实时兜底轮询。
     */
    private fun onPossibleClipboardCopy(signal: CopySignal) {
        if (!isMonitorEnabled()) {
            dirtyWhilePaused = true
            return
        }
        // Shizuku 通道：读剪贴板不抢窗口焦点，输入法/选区/系统弹窗全部无需避让，
        // 直接延迟读取兜底（复制事件先于剪贴板写入）
        if (ShizukuClipboard.isChannelActive()) {
            val now0 = SystemClock.uptimeMillis()
            if (now0 - lastPollAt < 350) return
            lastPollAt = now0
            handler.postDelayed({
                pollClipboard()
                handler.postDelayed({ if (!lastPollFoundNew) pollClipboard() }, 900)
            }, 300)
        }
        // 无 Shizuku：直接忽略信号，不读取（见函数头注释）
    }

    /** 读一次剪贴板，签名变了才走入库流程 */
    private fun pollClipboard() {
        readClipboardSafely { clip ->
            val sig = sigOf(clip)
            lastPollFoundNew = sig != null && sig != lastHandledSig
            if (lastPollFoundNew) {
                Log.d(TAG, "轮询发现新内容，入库")
                handleClip(clip)
            }
        }
    }

    /** 是否监听系统剪贴板（默认开启）；关闭后复制的内容不入库 */
    private fun isMonitorEnabled(): Boolean =
        getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE)
            .getBoolean(BootReceiver.KEY_MONITOR_ENABLED, true)

    private fun setMonitorEnabled(enabled: Boolean) {
        getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(BootReceiver.KEY_MONITOR_ENABLED, enabled)
            .apply()
    }

    /** 当前剪贴板内容的签名（文字或 Uri），用于识别"暂停期间复制的内容" */
    private fun sigOf(clip: ClipData?): String? {
        if (clip == null || clip.itemCount == 0) return null
        val item = clip.getItemAt(0) ?: return null
        return item.text?.toString() ?: item.uri?.toString()
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        Log.d(TAG, "监听到剪贴板变化")
        if (ignoreNextChange) {
            ignoreNextChange = false
            Log.d(TAG, "本次变化来自自身写入，跳过")
            return@OnPrimaryClipChangedListener
        }
        // 其他 App 的写入能触发回调，才证明本 ROM 的系统级通知可用
        // （部分 ROM 对自身写入有回调、对后台监听其他 App 没有）
        systemCallbackSeen = true
        if (!isMonitorEnabled()) {
            dirtyWhilePaused = true
            Log.d(TAG, "监听已暂停，标记脏数据")
            return@OnPrimaryClipChangedListener
        }
        // 无 Shizuku 时后台不做任何读取（每次都要抢一次窗口焦点，卡屏）：
        // 只有悬浮面板打开中 / 主页前台时才实时读取；其余情况内容留在系统
        // 剪贴板里，等面板或主页打开时统一补读。Shizuku 通道不受此限
        if (!ShizukuClipboard.isChannelActive() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            panelView == null && !mainForeground
        ) {
            Log.d(TAG, "界面未打开且无 Shizuku，暂不读取，待打开时补读")
            return@OnPrimaryClipChangedListener
        }
        readClipboardSafely()
    }

    /**
     * 主页获得窗口焦点时补读一次剪贴板（本应用前台直读，无界面副作用）。
     * 无 Shizuku 时后台不监听，复制的内容在主页/面板打开时才入库
     */
    fun ingestForegroundClipboard() {
        if (!isMonitorEnabled()) return
        val clip = clipboard.primaryClip ?: return
        val sig = sigOf(clip)
        if (sig == null || sig == lastHandledSig) return
        Log.d(TAG, "主页前台补读：发现新内容，入库")
        handleClip(clip)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        repo = ClipRepository(this)
        Log.d(TAG, "服务 onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            // 悬浮球独立开关：只增删悬浮球，不影响剪贴板监听
            ACTION_SHOW_BALL -> {
                startForeground(NOTIFY_ID, buildNotification())
                showBall()
                return START_STICKY
            }
            ACTION_HIDE_BALL -> {
                startForeground(NOTIFY_ID, buildNotification())
                hideBall()
                hidePanel()
                return START_STICKY
            }
            // 设置页调整了悬浮球大小/透明度、弹窗列表透明度/窗口效果：立即应用到已显示的悬浮窗
            ACTION_REFRESH_APPEARANCE -> {
                startForeground(NOTIFY_ID, buildNotification())
                applyBallAppearance()
                panelView?.alpha = AppSettings.getPanelAlpha(this) / 100f
                // 窗口效果涉及窗口 flags（模糊开关），需要 updateViewLayout 才生效；
                // 自定义背景启用时优先铺背景图并关闭底层模糊
                val pv = panelView
                val pp = panelParams
                if (pv != null && pp != null) {
                    if (CustomBackground.applyToPanel(this, pv)) {
                        clearPanelBlur(pp)
                    } else {
                        applyPanelEffect(pv, pp)
                    }
                    runCatching { wm.updateViewLayout(pv, pp) }
                }
                return START_STICKY
            }
        }
        startForeground(NOTIFY_ID, buildNotification())
        clipboard.addPrimaryClipChangedListener(clipListener)
        // HyperOS/MIUI 上系统剪贴板回调可能不下发，改由无障碍事件驱动轮询兜底
        PasteAccessibilityService.copyTrigger = { signal -> onPossibleClipboardCopy(signal) }
        // 悬浮球按设置决定是否显示；关闭悬浮球不影响后台监听
        if (AppSettings.isBallEnabled(this)) showBall()
        Log.d(TAG, "服务已启动，剪贴板监听已注册")
        return START_STICKY
    }

    override fun onDestroy() {
        clipboard.removePrimaryClipChangedListener(clipListener)
        PasteAccessibilityService.copyTrigger = null
        hideBall()
        hidePanel()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------- 前台通知 ----------------

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_clipboard)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_running))
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    // ---------------- 剪贴板读取 ----------------

    /** 上一次读取未完成时排队的读取动作（避免连续复制时事件被丢弃） */
    @Volatile
    private var pendingRead: (() -> Unit)? = null

    private fun readClipboardSafely(onRead: (ClipData?) -> Unit = { handleClip(it) }) {
        // Shizuku 通道：以 shell 身份读取，完全不抢窗口焦点，无任何界面副作用
        if (ShizukuClipboard.isChannelActive()) {
            val clip = ShizukuClipboard.readClipboard()
            // 已连接时 null 即"剪贴板为空"，直接结束；未连接（异步绑定中）才回退焦点读取
            if (clip != null || ShizukuClipboard.isBound()) {
                Log.d(TAG, "Shizuku 通道读取：${if (clip == null) "空" else "items=${clip.itemCount}"}")
                onRead(clip)
                return
            }
        }
        // 主页在前台：本应用持有窗口焦点，可直接读取，无需 1px 悬浮窗抢焦点
        if (mainForeground) {
            onRead(clipboard.primaryClip)
            return
        }
        // Android 10 以下可直接读取；10+ 需要窗口焦点，用 1px 不可见聚焦悬浮窗取巧
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onRead(clipboard.primaryClip)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "无悬浮窗权限，无法读取")
            return
        }
        if (focusTrickView != null) {
            // 上一次读取还在进行：排队而不是丢弃，结束后紧接着再读一次。
            // 连续复制多条时，如果不排队，中间几次复制事件会被直接丢掉
            Log.d(TAG, "上一次读取未完成，本次排队")
            pendingRead = { readClipboardSafely(onRead) }
            return
        }

        val view = View(this)
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 不加 NOT_FOCUSABLE：需要焦点才能读剪贴板；
            // NOT_TOUCHABLE：触摸直接穿透，1px 窗口绝不拦截下层 App 的点击
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = 0f
            gravity = Gravity.TOP or Gravity.START
            // 关键：不能影响下层 App 的键盘状态，否则焦点被抢时键盘被收起、
            // 输入框可能随之隐藏，无障碍树里就找不到可编辑节点了
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        focusTrickView = view
        runCatching { wm.addView(view, params) }
        handler.postDelayed({
            val clip = clipboard.primaryClip
            Log.d(TAG, "读取结果：${if (clip == null) "null（焦点未授予？）" else "items=${clip.itemCount}"}")
            if (clip == null) {
                // 焦点可能尚未授予本窗口，稍等重试一次再放弃
                handler.postDelayed({ finishRead(onRead) }, 150)
            } else {
                onRead(clip)
                finishRead(null)
            }
        }, 200)
    }

    /** 结束一次读取：移除聚焦悬浮窗，并执行排队中的下一次读取 */
    private fun finishRead(onRead: ((ClipData?) -> Unit)?) {
        if (onRead != null) {
            val clip = clipboard.primaryClip
            Log.d(TAG, "重试读取结果：${if (clip == null) "仍为 null" else "items=${clip.itemCount}"}")
            onRead(clip)
        }
        focusTrickView?.let { runCatching { wm.removeView(it) } }
        focusTrickView = null
        val pending = pendingRead
        pendingRead = null
        pending?.invoke()
    }

    private fun handleClip(clip: ClipData?) {
        if (clip == null || clip.itemCount == 0) {
            Log.w(TAG, "handleClip：内容为空，不入库")
            return
        }
        val sig = sigOf(clip)
        // 与"恢复监听基线"一致：说明是暂停期间复制的内容，丢弃一次，永不补录
        // （先清基线再做签名闸门：基线内容可能恰好等于上次处理的签名，不能被闸门吞掉清理动作）
        if (sig != null && sig == baselineSig) {
            baselineSig = null
            lastHandledSig = sig
            Log.d(TAG, "命中暂停基线，丢弃不补录")
            return
        }
        // 签名闸门：同一内容已处理过直接返回——监听器和轮询兜底可能在主线程先后触发，
        // 这里同步检查+置位（主线程天然串行），从根上避免重复入库
        if (sig != null && sig == lastHandledSig) {
            Log.d(TAG, "签名未变，跳过")
            return
        }
        if (sig != null) lastHandledSig = sig
        val item = clip.getItemAt(0) ?: return

        scope.launch {
            val text = item.text?.toString()
                ?: item.htmlText?.let { android.text.Html.fromHtml(it).toString() }
            Log.d(TAG, "handleClip：uri=${item.uri != null} text=${text?.take(20)}")

            when {
                item.uri != null -> saveUriClip(item.uri, clip.description)
                !text.isNullOrBlank() -> saveTextClip(text)
                else -> Log.w(TAG, "handleClip：既无 uri 也无 text，跳过")
            }
        }
    }

    private suspend fun saveTextClip(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        // 内容相同则不新增，把已有记录顶到最前
        val dup = repo.findDuplicateText(trimmed)
        if (dup != null) {
            Log.d(TAG, "文字去重：已有相同记录，置顶 id=${dup.id}")
            repo.touch(dup.id)
            return
        }
        val newItem = ClipItem(
            type = ClipType.TEXT,
            text = trimmed,
            mimeType = ClipDescription.MIMETYPE_TEXT_PLAIN
        )
        val id = repo.insert(newItem)
        Log.d(TAG, "文字入库成功 id=$id")
        // 云端中继：本机新条目双通道外发（未启用/未连接时内部直接丢弃）
        RelaySyncManager.onLocalText(newItem.copy(id = id))
    }

    private suspend fun saveUriClip(uri: Uri, desc: ClipDescription?) {
        val mime = desc?.let { d ->
            (0 until d.mimeTypeCount).map { d.getMimeType(it) }
                .firstOrNull { it != ClipDescription.MIMETYPE_TEXT_PLAIN }
        } ?: contentResolver.getType(uri)

        val type = when {
            mime?.startsWith("image/") == true -> ClipType.IMAGE
            mime?.startsWith("video/") == true -> ClipType.VIDEO
            mime?.startsWith("audio/") == true -> ClipType.AUDIO
            else -> ClipType.FILE
        }
        val file = repo.saveUriContent(uri, mime) ?: run {
            Log.w(TAG, "媒体内容保存失败 uri=$uri mime=$mime")
            return
        }
        // 内容相同（类型+大小一致）则不新增：删掉新文件，把已有记录顶到最前
        val dup = repo.findDuplicateMedia(type, file)
        if (dup != null) {
            Log.d(TAG, "媒体去重：已有相同记录，置顶 id=${dup.id}")
            file.delete()
            repo.touch(dup.id)
            return
        }
        val newItem = ClipItem(
            type = type,
            text = uri.lastPathSegment ?: file.name,
            filePath = file.absolutePath,
            mimeType = mime
        )
        val id = repo.insert(newItem)
        Log.d(TAG, "媒体入库成功 id=$id type=$type")
        // 云端中继：图片可选经中继同步（开关 + ≤4MB 限制在内部判断）
        if (type == ClipType.IMAGE) {
            RelaySyncManager.onLocalImage(newItem.copy(id = id), file)
        }
    }

    // ---------------- 悬浮球 ----------------

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showBall() {
        if (ballView != null || !Settings.canDrawOverlays(this)) return
        val view = LayoutInflater.from(this).inflate(R.layout.view_floating_ball, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 300
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        // 长按悬浮球 = 隐藏悬浮球（后台监听不受影响，可到主页/设置页重新开启）
        val longPressHide = Runnable {
            if (!moved) {
                // 长按触感反馈（设置里可关）
                Haptics.longPress(this@ClipboardService, view)
                AppSettings.setBallEnabled(this@ClipboardService, false)
                hidePanel()
                hideBall()
                Toast.makeText(
                    this@ClipboardService,
                    "悬浮球已隐藏，可到主页「悬浮球」按钮重新开启",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // 按压反馈：球体轻微缩小
                    view.animate().scaleX(0.85f).scaleY(0.85f).setDuration(120).start()
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    handler.postDelayed(longPressHide, 600)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (Math.abs(dx) > 12 || Math.abs(dy) > 12)) {
                        moved = true
                        handler.removeCallbacks(longPressHide)
                        // 进入拖动：球体恢复原大小
                        view.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                    }
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(view, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressHide)
                    // 松手回弹：带过冲的缩放恢复
                    view.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(OvershootInterpolator()).start()
                    if (!moved && ballView != null) {
                        // 已加锁时先跳解锁页（解锁成功后直接展开面板），不直接展开
                        if (com.clipditto.app.util.AppLockManager.isLocked(this)) {
                            com.clipditto.app.ui.LockScreenActivity.startUnlockForPanel(this)
                        } else {
                            togglePanel()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressHide)
                    view.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                    true
                }
                else -> false
            }
        }

        ballView = view
        ballParams = params
        runCatching { wm.addView(view, params) }
        // 应用外观设置（大小/透明度）
        applyBallAppearance()
    }

    private var ballParams: WindowManager.LayoutParams? = null

    /** 面板弹出后把悬浮球重新置顶（同类型窗口后添加的在上层，不移除重加球会被面板盖住） */
    private fun bringBallToFront() {
        val view = ballView ?: return
        val params = ballParams ?: return
        runCatching {
            wm.removeView(view)
            wm.addView(view, params)
        }
    }

    private fun hideBall() {
        val view = ballView
        ballView = null
        ballParams = null
        // 淡出后移除，避免一闪而没
        if (view != null) {
            view.animate().cancel()
            view.animate()
                .alpha(0f)
                .setDuration(150)
                .withEndAction { runCatching { wm.removeView(view) } }
                .start()
        }
    }

    // ---------------- 悬浮球外观 ----------------

    /** 应用外观设置：悬浮球大小 + 透明度（设置页调整后经 refreshAppearance 触发） */
    private fun applyBallAppearance() {
        val view = ballView ?: return
        val params = ballParams ?: return
        val dm = resources.displayMetrics
        val sizePx = (AppSettings.getBallSizeDp(this) * dm.density).toInt()
        view.layoutParams.width = sizePx
        view.layoutParams.height = sizePx
        // 内边距随大小等比缩放（布局里 40dp 球配 9dp 内边距）
        val pad = sizePx * 9 / 40
        view.setPadding(pad, pad, pad, pad)
        view.animate().cancel()
        view.alpha = AppSettings.getBallAlpha(this) / 100f
        // 按压/拖动反馈动画改过的缩放/轴心一并复位
        view.scaleX = 1f
        view.scaleY = 1f
        view.pivotX = sizePx / 2f
        view.pivotY = sizePx / 2f
        runCatching { wm.updateViewLayout(view, params) }
    }

    // ---------------- 悬浮面板 ----------------

    private fun togglePanel() {
        if (panelView != null) hidePanel() else showPanel()
    }

    @SuppressLint("InflateParams")
    private fun showPanel() {
        if (panelView != null || !Settings.canDrawOverlays(this)) return
        // Service 上下文不带应用主题（面板里有 MaterialCardView 等 Material 组件），需显式包裹主题再 inflate
        val themedCtx = ContextThemeWrapper(this, R.style.Theme_ClipDitto)
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.view_floating_panel, null)
        // 弹窗列表整体透明度（设置页可调）
        view.alpha = AppSettings.getPanelAlpha(this) / 100f
        // 按圆角背景轮廓投射柔和阴影，浮起感更强
        view.elevation = 12 * resources.displayMetrics.density

        val dm = resources.displayMetrics
        val prefs = getSharedPreferences(BootReceiver.PREFS, Context.MODE_PRIVATE)
        val defWidth = (dm.widthPixels * 0.92f).toInt()
        val defListH = (360 * dm.density).toInt()
        // 「记录调整后的弹窗列表大小」关闭时：忽略已保存的宽高，也不保存调整结果
        val rememberSize = AppSettings.isRememberPanelSize(this)
        val savedW = if (rememberSize)
            prefs.getInt("panel_w", defWidth).coerceIn(dm.widthPixels / 2, dm.widthPixels)
        else defWidth
        val savedH = if (rememberSize)
            prefs.getInt("panel_h", defListH)
                .coerceIn((200 * dm.density).toInt(), (dm.heightPixels * 0.75f).toInt())
        else defListH
        val savedX = prefs.getInt("panel_x", (dm.widthPixels - savedW) / 2)
        val savedY = prefs.getInt("panel_y", (dm.heightPixels * 0.15f).toInt())

        val params = WindowManager.LayoutParams(
            savedW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 不抢焦点：光标留在下层 App 的输入框里，点列表项直接粘贴到光标处；
            // 不拦外部触摸（外部点击正常落到下层 App）；
            // 收起面板统一由悬浮球单击 / 「收起」按钮控制，
            // 不用 WATCH_OUTSIDE_TOUCH，避免点悬浮球时先触发"外部触摸收起"又被重新打开
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        // 窗口效果（默认/亚克力/半透明）：设置页调整后经 refreshAppearance 立即重设；
        // 启用自定义背景且应用到悬浮列表时，背景图优先于窗口效果背景（圆角经轮廓裁剪保持）
        if (!CustomBackground.applyToPanel(this, view)) applyPanelEffect(view, params)

        val recycler = view.findViewById<RecyclerView>(R.id.panelRecycler)
        val tvEmpty = view.findViewById<TextView>(R.id.tvPanelEmpty)
        recycler.layoutManager = LinearLayoutManager(this)
        // 应用记住的列表高度
        recycler.layoutParams.height = savedH

        // ---- 标题栏拖动：移动面板位置 ----
        val header = view.findViewById<View>(R.id.panelHeader)
        header.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        startX = params.x; startY = params.y
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = startX + (event.rawX - downX).toInt()
                        params.y = startY + (event.rawY - downY).toInt()
                        runCatching { wm.updateViewLayout(view, params) }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        prefs.edit().putInt("panel_x", params.x).putInt("panel_y", params.y).apply()
                        return true
                    }
                }
                return false
            }
        })

        // ---- 右下角手柄拖动：调整面板宽度和列表高度 ----
        val resizeHandle = view.findViewById<View>(R.id.panelResize)
        resizeHandle.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f; var downY = 0f; var startW = 0; var startH = 0
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        startW = params.width; startH = recycler.layoutParams.height
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.width = (startW + (event.rawX - downX).toInt())
                            .coerceIn(dm.widthPixels / 2, dm.widthPixels)
                        recycler.layoutParams.height = (startH + (event.rawY - downY).toInt())
                            .coerceIn((200 * dm.density).toInt(), (dm.heightPixels * 0.75f).toInt())
                        recycler.requestLayout()
                        runCatching { wm.updateViewLayout(view, params) }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (rememberSize) {
                            prefs.edit()
                                .putInt("panel_w", params.width)
                                .putInt("panel_h", recycler.layoutParams.height)
                                .apply()
                        }
                        return true
                    }
                }
                return false
            }
        })
        val adapter = HistoryAdapter(
            onClick = { item -> onItemPicked(item) },
            onLongClick = { item -> showPanelItemMenu(item) },
            onSelectionChanged = { updatePanelSelectionUi() },
            // 点「打开」跳浏览器后自动收起面板
            onOpenUrl = { hidePanel() }
        )
        recycler.adapter = adapter
        panelAdapter = adapter
        panelEmptyView = tvEmpty
        // 滑动操作：右滑收藏，左滑直接删除（与面板长按菜单行为一致）
        SwipeActions.attach(
            recycler, adapter,
            onFav = { item ->
                scope.launch {
                    repo.toggleFavorite(item)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@ClipboardService,
                            if (item.favorite) "已取消收藏" else "已收藏置顶",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            },
            onDelete = { item -> showPanelDeleteConfirm(item) }
        )

        view.findViewById<View>(R.id.btnSelectionClear).setOnClickListener { adapter.clearSelection() }
        view.findViewById<View>(R.id.btnSelectAll).setOnClickListener { adapter.selectAllVisible() }
        view.findViewById<View>(R.id.btnBatchMerge).setOnClickListener { pasteMergedSelection() }
        view.findViewById<View>(R.id.btnBatchPin).setOnClickListener { togglePinPanelSelection() }
        view.findViewById<View>(R.id.btnBatchDelete).setOnClickListener { confirmDeletePanelSelection() }

        view.findViewById<ImageButton>(R.id.btnPanelClose).setOnClickListener { hidePanel() }
        view.findViewById<ImageButton>(R.id.btnPanelApp).setOnClickListener {
            // 打开主界面前先收起面板，避免悬浮列表盖在主界面上层
            hidePanel()
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }

        // 监听开关：暂停后复制的内容不入库；图标随状态切换（暂停 ⏸ / 恢复 ▶）
        val btnMonitor = view.findViewById<ImageButton>(R.id.btnPanelMonitor)
        fun refreshMonitorBtn() {
            val on = isMonitorEnabled()
            btnMonitor.setImageResource(if (on) R.drawable.ic_pause else R.drawable.ic_play)
            btnMonitor.contentDescription = if (on) "暂停监听" else "恢复监听"
        }
        refreshMonitorBtn()
        btnMonitor.setOnClickListener {
            val now = !isMonitorEnabled()
            setMonitorEnabled(now)
            refreshMonitorBtn()
            if (now) {
                // 恢复监听：把当前剪贴板设为基线，暂停期间复制的内容直接丢弃，不会补录
                // （面板默认不持焦点，走 1px 聚焦悬浮窗读取）
                readClipboardSafely { clip ->
                    baselineSig = sigOf(clip)
                    dirtyWhilePaused = false
                }
            }
            Toast.makeText(
                this,
                if (now) "已恢复剪贴板监听" else "已暂停监听，复制内容将不会记录",
                Toast.LENGTH_SHORT
            ).show()
        }

        // 模糊搜索框：面板默认不持焦点，点搜索框时临时切换为可聚焦以弹出键盘
        panelQuery = ""
        val etSearch = view.findViewById<EditText>(R.id.etPanelSearch)
        etSearch.setOnTouchListener { v, _ ->
            makePanelFocusable(true)
            v.post {
                v.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
            }
            false   // 不消费事件，EditText 正常定位光标
        }
        etSearch.addTextChangedListener { text ->
            panelQuery = text?.toString() ?: ""
            applyPanelFilter()
        }

        panelView = view
        panelParams = params
        runCatching { wm.addView(view, params) }
        // 保证悬浮球永远在面板之上
        bringBallToFront()
        // 入场动画：从悬浮球位置放大展开
        run {
            val targetAlpha = AppSettings.getPanelAlpha(this) / 100f
            val ball = ballView
            val bp = ballParams
            if (ball != null && bp != null) {
                // 缩放轴心对准悬浮球中心（相对面板左上角）
                val bw = ball.width.takeIf { it > 0 }
                    ?: (AppSettings.getBallSizeDp(this) * dm.density).toInt()
                view.pivotX = (bp.x + bw / 2f - params.x).coerceIn(0f, params.width.toFloat())
                view.pivotY = (bp.y + bw / 2f - params.y).coerceAtLeast(0f)
            }
            view.alpha = 0f
            view.scaleX = 0.7f
            view.scaleY = 0.7f
            view.animate()
                .alpha(targetAlpha)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.1f))
                .start()
        }
        // 面板打开后主动读一次剪贴板（无 Shizuku 时走 1px 聚焦悬浮窗）：
        // 这是无 Shizuku 下的主要捕获入口——后台不再监听，复制的内容在打开面板时入库；
        // 暂停监听时不读取；暂停期间复制过内容则把当前剪贴板设为基线，不补录
        handler.postDelayed({
            if (panelView != null && isMonitorEnabled()) {
                if (dirtyWhilePaused) {
                    readClipboardSafely { clip ->
                        dirtyWhilePaused = false
                        baselineSig = sigOf(clip)
                    }
                } else {
                    ignoreNextChange = false
                    // 与轮询共用签名闸门：已处理过的内容（即使记录被删）不再重复入库
                    pollClipboard()
                }
            }
        }, 300)
        // 面板打开期间实时订阅数据库：复制入库 / 去重置顶 / 同步写入都会立即刷新列表
        panelFlowJob?.cancel()
        panelFlowJob = scope.launch {
            repo.clips.collectLatest { list ->
                panelFullList = list
                panelAdapter?.pruneSelection(list)
                applyPanelFilter()
            }
        }
    }

    private var panelParams: WindowManager.LayoutParams? = null

    /**
     * 应用窗口效果到悬浮面板：
     * 默认 = 不透明纯色底；亚克力 = 半透明底 + 系统模糊底层内容（Android 12+，低版本自动降级为半透明底）；
     * 半透明 = 半透明纯色底，全版本可用。切换效果经 refreshAppearance 对已显示面板即时生效。
     */
    private fun applyPanelEffect(view: android.view.View, params: WindowManager.LayoutParams) {
        when (AppSettings.getWindowEffect(this)) {
            AppSettings.WINDOW_EFFECT_ACRYLIC -> {
                view.setBackgroundResource(R.drawable.bg_panel_acrylic)
                if (Build.VERSION.SDK_INT >= 31) {
                    params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                    params.blurBehindRadius =
                        (18 * resources.displayMetrics.density).toInt().coerceIn(1, 150)
                }
            }
            AppSettings.WINDOW_EFFECT_TRANSLUCENT -> {
                view.setBackgroundResource(R.drawable.bg_panel_translucent)
                clearPanelBlur(params)
            }
            else -> {
                view.setBackgroundResource(R.drawable.bg_panel)
                clearPanelBlur(params)
            }
        }
    }

    /** 关闭面板窗口的底层模糊（切回默认/半透明效果时调用） */
    private fun clearPanelBlur(params: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= 31) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            params.blurBehindRadius = 0
        }
    }

    /** 切换面板是否持有窗口焦点（搜索框输入时需要焦点弹出键盘，其余时间不抢焦点） */
    private fun makePanelFocusable(focusable: Boolean) {
        val view = panelView ?: return
        val params = panelParams ?: return
        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private var panelAdapter: HistoryAdapter? = null
    private var panelEmptyView: TextView? = null
    private var panelFullList: List<ClipItem> = emptyList()
    private var panelQuery: String = ""

    /** 面板打开期间订阅数据库变化：新复制/去重置顶/局域网同步写入都实时刷新列表 */
    private var panelFlowJob: Job? = null

    private fun refreshPanel() {
        scope.launch {
            panelFullList = repo.getAll()
            applyPanelFilter()
        }
    }

    /** 按搜索词过滤面板列表（模糊匹配） */
    private fun applyPanelFilter() {
        panelAdapter?.highlightQuery = panelQuery.trim()
        val filtered = panelFullList.filter { FuzzySearch.matches(panelQuery, it.text) }
        panelAdapter?.submit(filtered)
        panelEmptyView?.apply {
            text = if (panelQuery.isBlank()) "暂无记录" else "没有匹配「$panelQuery」的记录"
            visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    /** 刷新悬浮面板的多选操作栏。 */
    private fun updatePanelSelectionUi() {
        val view = panelView ?: return
        val selected = panelAdapter?.selectedItems(panelFullList).orEmpty()
        view.findViewById<View>(R.id.selectionBar).visibility =
            if (selected.isEmpty()) View.GONE else View.VISIBLE
        view.findViewById<TextView>(R.id.tvSelectionCount).text = "已选 ${selected.size} 项"
        view.findViewById<Button>(R.id.btnBatchPin).text =
            if (selected.isNotEmpty() && selected.all { it.favorite }) "取消置顶" else "置顶"
    }

    /** 按勾选顺序用换行拼接文字，并复用单条记录的无障碍直贴链路。 */
    private fun pasteMergedSelection() {
        if (com.clipditto.app.util.AppLockManager.isLocked(this)) {
            hidePanel()
            com.clipditto.app.ui.LockScreenActivity.startUnlockForPanel(this)
            return
        }
        val selected = panelAdapter?.selectedItems(panelFullList).orEmpty()
        if (selected.isEmpty()) return
        if (selected.any { it.type != ClipType.TEXT }) {
            Toast.makeText(this, "合并粘贴仅支持文字记录，请取消选择媒体或文件", Toast.LENGTH_LONG).show()
            return
        }
        val merged = selected.joinToString("\n") { it.text.orEmpty() }
        panelAdapter?.clearSelection()
        pasteText(merged)
    }

    /** 全部已置顶时执行取消置顶，否则把所选记录统一置顶。 */
    private fun togglePinPanelSelection() {
        val selected = panelAdapter?.selectedItems(panelFullList).orEmpty()
        if (selected.isEmpty()) return
        val unpin = selected.all { it.favorite }
        panelAdapter?.clearSelection()
        scope.launch {
            repo.setFavorite(selected, !unpin)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@ClipboardService,
                    if (unpin) "已取消置顶 ${selected.size} 条" else "已置顶 ${selected.size} 条",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** 批量删除需明确确认；媒体文件随记录一并清理。 */
    private fun confirmDeletePanelSelection() {
        val selected = panelAdapter?.selectedItems(panelFullList).orEmpty()
        if (selected.isEmpty()) return
        runCatching {
            val themedCtx = ContextThemeWrapper(this, R.style.Theme_ClipDitto)
            val dialog = MaterialAlertDialogBuilder(themedCtx)
                .setTitle("批量删除")
                .setMessage("删除选中的 ${selected.size} 条记录？媒体文件也会一并删除，且不可恢复。")
                .setPositiveButton("删除") { _, _ ->
                    panelAdapter?.clearSelection()
                    scope.launch {
                        repo.delete(selected)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@ClipboardService,
                                "已删除 ${selected.size} 条",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                ?.setTextColor(themedCtx.getColor(R.color.danger))
        }.onFailure {
            Log.e(TAG, "面板批量删除弹窗打开失败", it)
            Toast.makeText(this, "删除弹窗打开失败，请稍后重试", Toast.LENGTH_LONG).show()
        }
    }

    private fun hidePanel(animate: Boolean = true) {
        panelFlowJob?.cancel()
        panelFlowJob = null
        val view = panelView
        val pp = panelParams
        // 先清空引用，动画期间重复调用不会重复移除
        panelView = null
        panelParams = null
        panelAdapter = null
        panelEmptyView = null
        if (view != null) {
            if (animate) {
                // 收起动画只做缩小、不做透明度渐变：overlay 窗口根视图做 alpha 动画
                // 会被提升为硬件合成层，部分 ROM 在动画结束拆层时闪一帧。
                // 轴心对准悬浮球，视觉上"缩回球里"
                val ball = ballView
                val bp = ballParams
                if (ball != null && bp != null && pp != null) {
                    val bw = ball.width.takeIf { it > 0 } ?: view.width
                    view.pivotX = (bp.x + bw / 2f - pp.x).coerceIn(0f, view.width.toFloat())
                    view.pivotY = (bp.y + bw / 2f - pp.y).coerceAtLeast(0f)
                }
                view.animate().cancel()
                view.animate()
                    .scaleX(0.6f)
                    .scaleY(0.6f)
                    .setDuration(150)
                    .withEndAction {
                        // 先隐藏再移除，避免最后一帧没渲染上导致闪一下
                        view.visibility = View.GONE
                        runCatching { wm.removeView(view) }
                    }
                    .start()
            } else {
                runCatching { wm.removeView(view) }
            }
        }
    }

    /** 解锁页解锁成功后调起：展开悬浮面板（延迟一点等解锁页 finish 后再展示） */
    fun showPanelFromUnlock() {
        handler.postDelayed({ showPanel() }, 300)
    }

    /** 外部请求收起面板（如主界面打开时）；服务与界面同进程且都在主线程，直接移除悬浮窗 */
    fun dismissPanel() {
        if (panelView != null) hidePanel()
    }

    // ---------------- 点击记录 -> 粘贴 ----------------

    private fun onItemPicked(item: ClipItem) {
        // 已加锁时禁止粘贴/复制到剪贴板，先解锁（解锁成功后直接展开面板）
        if (com.clipditto.app.util.AppLockManager.isLocked(this)) {
            hidePanel()
            com.clipditto.app.ui.LockScreenActivity.startUnlockForPanel(this)
            return
        }
        when (item.type) {
            ClipType.TEXT -> pasteText(item.text ?: return)
            else -> copyMediaToClipboard(item)
        }
    }

    /** 文字：写入系统剪贴板后，通过无障碍服务直接粘贴到下层输入框的光标处。
     *  面板保持打开、不抢焦点，可连续点选多条记录连续粘贴。
     *  直贴失败时自动降级：收起面板让下层 App 恢复焦点，再重试一次。 */
    private fun pasteText(text: String) {
        ignoreNextChange = true
        clipboard.setPrimaryClip(ClipData.newPlainText("clipditto", text))
        // 若正在搜索（面板持有焦点），先恢复不聚焦，让下层输入框重新获得光标
        makePanelFocusable(false)
        handler.postDelayed({
            val err = PasteAccessibilityService.pasteIntoFocusedInput(text)
            if (err != null && panelView != null) {
                // 降级：面板可能遮挡/影响了窗口树读取，收起面板等焦点回归后重试
                hidePanel()
                handler.postDelayed({
                    val err2 = PasteAccessibilityService.pasteIntoFocusedInput(text)
                    if (err2 != null) {
                        showPasteFailure(err, err2)
                    }
                }, 800)
            } else if (err != null) {
                showPasteFailure(err, null)
            }
        }, 150)
    }

    /** 粘贴失败的提示：微信等被系统保护的应用给出专门引导，其余显示诊断信息 */
    private fun showPasteFailure(err1: String, err2: String?) {
        val target = PasteAccessibilityService.lastForegroundPackage
        if (target == "com.tencent.mm") {
            // MIUI/HyperOS 对微信窗口内容做了无障碍读取保护，自动粘贴无解，降级引导
            Toast.makeText(
                this,
                "微信限制自动粘贴，已复制到剪贴板，请长按输入框选择「粘贴」",
                Toast.LENGTH_LONG
            ).show()
        } else {
            showDebugDialog(
                "自动粘贴失败",
                "已复制到系统剪贴板\n\n失败原因：\n${err2 ?: err1}"
            )
        }
    }

    /** 以服务悬浮窗形式弹窗（Toast 显示不下长文本时使用） */
    private fun showDebugDialog(title: String, message: String) {
        runCatching {
            val dialog = MaterialAlertDialogBuilder(ContextThemeWrapper(this, R.style.Theme_ClipDitto))
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
        }.onFailure {
            Toast.makeText(this, "$title：$message", Toast.LENGTH_LONG).show()
        }
    }

    /** 面板左滑删除确认：删除不可恢复（媒体文件一并删除），需二次确认 */
    private fun showPanelDeleteConfirm(item: ClipItem) {
        runCatching {
            val themedCtx = ContextThemeWrapper(this, R.style.Theme_ClipDitto)
            val dialog = MaterialAlertDialogBuilder(themedCtx)
                .setMessage("删除这条记录？")
                .setPositiveButton("删除") { _, _ ->
                    scope.launch {
                        repo.delete(item)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@ClipboardService, "已删除", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
            // 删除按钮红色强调
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                ?.setTextColor(themedCtx.getColor(R.color.danger))
        }
    }

    /** 面板里长按记录：底部弹出菜单（详情 / 收藏置顶 / 删除） */
    private fun showPanelItemMenu(item: ClipItem) {
        runCatching {
            val themedCtx = ContextThemeWrapper(this, R.style.Theme_ClipDitto)
            val sheet = BottomSheetDialog(themedCtx)
            sheet.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            val view = LayoutInflater.from(themedCtx).inflate(R.layout.sheet_item_menu, null)
            // 顶部显示内容预览，确认操作对象
            view.findViewById<TextView>(R.id.tvSheetPreview).text =
                item.text?.take(60)
                    ?: item.filePath?.let { MediaFiles.displayName(this, it) }
                    ?: ClipType.label(item.type)
            view.findViewById<TextView>(R.id.rowSheetFav).text =
                if (item.favorite) "取消收藏" else "★ 收藏置顶"
            view.findViewById<View>(R.id.rowSheetDetail).setOnClickListener {
                sheet.dismiss()
                showPanelItemDetail(item)
            }
            view.findViewById<View>(R.id.rowSheetFav).setOnClickListener {
                sheet.dismiss()
                scope.launch {
                    repo.toggleFavorite(item)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@ClipboardService,
                            if (item.favorite) "已取消收藏" else "已收藏置顶",
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshPanel()
                    }
                }
            }
            view.findViewById<View>(R.id.rowSheetDelete).setOnClickListener {
                sheet.dismiss()
                // 与左滑删除一致：先弹确认框
                showPanelDeleteConfirm(item)
            }
            sheet.setContentView(view)
            sheet.showExpanded()
        }.onFailure {
            Log.e(TAG, "面板菜单弹窗打开失败", it)
            Toast.makeText(
                this, "菜单弹窗打开失败：${it.javaClass.simpleName}: ${it.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** 面板详情底部弹窗：显示完整内容（悬浮窗形式，长文本内部滚动、可选择复制），
     *  底部固定「粘贴」+ 与列表项一致的动作按钮（打开平台/浏览器）；
     *  下拉、点外部或返回键关闭 */
    private fun showPanelItemDetail(item: ClipItem) {
        runCatching {
            // Service 上下文不带应用主题（Material 组件会 inflate 失败），需显式包裹
            val themedCtx = ContextThemeWrapper(this, R.style.Theme_ClipDitto)
            val view = LayoutInflater.from(themedCtx).inflate(R.layout.dialog_detail, null)
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            val meta = buildString {
                append(ClipType.label(item.type))
                append(" · ${fmt.format(Date(item.timestamp))}")
                item.text?.let { append(" · 共 ${it.length} 字") }
            }
            view.findViewById<TextView>(R.id.detailMeta).text = meta
            // 文字记录显示全文；媒体/文件记录显示文件名 + 真实保存路径 + 大小
            view.findViewById<TextView>(R.id.detailContent).text = buildString {
                append(
                    item.text
                        ?: item.filePath?.let { MediaFiles.displayName(this@ClipboardService, it) }
                        ?: "（无文本内容）"
                )
                item.filePath?.let { p ->
                    append("\n\n路径：${MediaFiles.displayPath(this@ClipboardService, p)}")
                    val size = MediaFiles.length(this@ClipboardService, p)
                    if (size > 0) append("\n大小：${StorageStats.format(size)}")
                }
            }
            // 图片/视频记录：显示媒体预览大图
            DetailPreview.bind(view.findViewById(R.id.ivDetailImage), item)

            val sheet = BottomSheetDialog(themedCtx)
            sheet.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)

            // 动作按钮：与列表项完全一致的识别和跳转逻辑，跳转后收起面板
            ItemActionButtons.bind(
                view.findViewById(R.id.btnDetailOpenUrl),
                view.findViewById(R.id.btnDetailOpenAlt),
                view.findViewById(R.id.btnDetailOpenBrowser),
                item
            ) {
                sheet.dismiss()
                hidePanel()
            }

            // 粘贴 = 点击列表项：文字直贴下层输入框 / 媒体放回系统剪贴板
            // 详情里操作完后关闭所有弹窗（详情弹窗 + 列表面板）
            view.findViewById<Button>(R.id.btnDetailPaste).setOnClickListener {
                sheet.dismiss()
                hidePanel()
                onItemPicked(item)
            }

            sheet.setContentView(view)
            sheet.show()
            // 内容区太高时压缩为屏幕 45% 并内部滚动，保证底部按钮始终可见
            val scroll = view.findViewById<ScrollView>(R.id.detailScroll)
            scroll.post {
                val maxContentH = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                if (scroll.height > maxContentH) {
                    scroll.layoutParams = scroll.layoutParams.apply { height = maxContentH }
                }
            }
        }.onFailure {
            // 悬浮窗弹窗失败原因多样（权限/主题/资源），静默吞掉会无从排查
            Log.e(TAG, "面板详情弹窗打开失败", it)
            Toast.makeText(
                this, "详情弹窗打开失败：${it.javaClass.simpleName}: ${it.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** 图片 / 文件 / 视频：放回系统剪贴板（私有目录走 FileProvider，自定义目录直接用 SAF Uri） */
    private fun copyMediaToClipboard(item: ClipItem) {
        val path = item.filePath ?: return
        if (!MediaFiles.exists(this, path)) {
            Toast.makeText(this, "文件已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = if (MediaFiles.isContentUri(path)) {
            Uri.parse(path)
        } else {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", File(path))
        }
        ignoreNextChange = true
        clipboard.setPrimaryClip(
            ClipData.newUri(contentResolver, item.text ?: MediaFiles.displayName(this, path), uri)
        )
        makePanelFocusable(false)
        Toast.makeText(this, "已复制，请到目标位置粘贴", Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_STOP = "com.clipditto.app.action.STOP"
        const val ACTION_SHOW_BALL = "com.clipditto.app.action.SHOW_BALL"
        const val ACTION_HIDE_BALL = "com.clipditto.app.action.HIDE_BALL"
        const val ACTION_REFRESH_APPEARANCE = "com.clipditto.app.action.REFRESH_APPEARANCE"
        private const val NOTIFY_ID = 1001
        private const val TAG = "ClipDitto"
        private const val KEY_LAST_HANDLED_SIG = "last_handled_sig"

        var instance: ClipboardService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        fun start(context: Context) {
            val intent = Intent(context, ClipboardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ClipboardService::class.java).setAction(ACTION_STOP))
        }

        /**
         * 悬浮球独立开关：只写入设置并通知运行中的服务增删悬浮球，
         * 不影响剪贴板监听；服务未运行时设置在下次启动服务时生效。
         */
        fun setBallVisible(context: Context, visible: Boolean) {
            AppSettings.setBallEnabled(context, visible)
            if (isRunning) {
                val action = if (visible) ACTION_SHOW_BALL else ACTION_HIDE_BALL
                context.startService(
                    Intent(context, ClipboardService::class.java).setAction(action)
                )
            }
        }

        /**
         * 设置页调整悬浮球大小/透明度、弹窗列表透明度后调用，
         * 运行中的服务立即应用；服务未运行时下次显示悬浮窗自动生效。
         */
        fun refreshAppearance(context: Context) {
            if (isRunning) {
                context.startService(
                    Intent(context, ClipboardService::class.java)
                        .setAction(ACTION_REFRESH_APPEARANCE)
                )
            }
        }
    }
}
