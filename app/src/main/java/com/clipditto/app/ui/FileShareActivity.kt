package com.clipditto.app.ui

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.FileProvider
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.clipditto.app.util.checkAppLock
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.clipditto.app.R
import com.clipditto.app.util.EdgeToEdge
import com.clipditto.app.data.ClipDatabase
import com.clipditto.app.data.TransferRecord
import com.clipditto.app.share.FileShareClient
import com.clipditto.app.share.FileShareManager
import com.clipditto.app.share.FsDevice
import com.clipditto.app.share.PendingBatch
import com.clipditto.app.share.PendingTransfer
import com.clipditto.app.sync.LanSettings
import com.clipditto.app.sync.LanSyncManager
import com.clipditto.app.sync.RecvProgress
import com.clipditto.app.sync.RecvState
import com.clipditto.app.util.FuzzySearch
import com.clipditto.app.util.MediaFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 「文件共享」页：
 * 顶部本机信息行（名称 + IP:端口）与「自动接收」开关、存储位置说明，
 * 待接收列表（多个文件/设备同时发来时逐个或批量答复，30 秒未处理自动拒绝），
 * 中部在线设备列表（点击设备 → 选文件发送；或「输入 IP 发送」/「刷新」），
 * 底部接收记录（单击看详情/打开文件，长按进入多选批量删除）。
 */
class FileShareActivity : AppCompatActivity() {

    private lateinit var deviceAdapter: FsDeviceAdapter
    private lateinit var recordAdapter: RecordAdapter
    private lateinit var client: FileShareClient

    /** 文件选择完成后要发送到的目标（host, port）；点设备或输 IP 时先记下 */
    private var pendingTarget: Pair<String, Int>? = null

    /** 主线程 Handler：待接收列表倒计时刷新用 */
    private val uiHandler = Handler(Looper.getMainLooper())

    /** 待接收项：请求 + 自动拒绝截止时刻（与服务端 30 秒确认超时一致）+ 倒计时视图 */
    private data class PendingUi(
        val transfer: PendingTransfer,
        val deadline: Long,
        var cdView: TextView? = null
    )

    /** 待接收列表内容（按到达顺序展示） */
    private val pendingUis = LinkedHashMap<String, PendingUi>()

    /** 待接收的批量清单：请求 + 勾选截止时刻（与服务端 120 秒一致）+ 倒计时视图 */
    private data class PendingBatchUi(
        val batch: PendingBatch,
        val deadline: Long,
        var cdView: TextView? = null
    )

    /** 待接收的批量清单（按到达顺序展示，排在单文件之前） */
    private val pendingBatches = LinkedHashMap<String, PendingBatchUi>()

    /** 接收中行：进度数据 + 视图引用（进度帧就地更新，避免全量重建闪烁） */
    private data class RecvRow(
        var p: RecvProgress,
        var bar: ProgressBar? = null,
        var statusView: TextView? = null
    )

    /** 接收中列表内容（按到达顺序展示；终态行保留到本次传输汇总弹窗后统一清除） */
    private val recvRows = LinkedHashMap<String, RecvRow>()

    /** 本次传输突发的结果计数（全部结束弹汇总后清零） */
    private var recvDone = 0
    private var recvFailed = 0
    private var recvAborted = 0

    /** 传输突发结束判定：最后一个终态帧 800ms 后没有新传输，视为「本次全部传输完成」 */
    private val recvFinishCheck = Runnable { maybeShowRecvSummary() }

    // 接收记录多选状态
    private var records: List<TransferRecord> = emptyList()
    private var selectionMode = false
    private val selected = mutableSetOf<Long>()
    private lateinit var backCallback: OnBackPressedCallback

    /** 接收记录搜索词（只过滤显示，不改数据库） */
    private var recQuery = ""

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val target = pendingTarget
            pendingTarget = null
            if (uris.isNullOrEmpty() || target == null) return@registerForActivityResult
            sendFiles(uris, target.first, target.second)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 按窗口效果选主题：窗口创建即是对应背景/模糊，避免进入时闪变
        setTheme(com.clipditto.app.util.WindowEffect.themeRes(this))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_file_share)
        // 全局窗口效果（默认/亚克力/半透明），设置页切换后 onResume 会重新应用
        com.clipditto.app.util.WindowEffect.apply(this)
        // 沉浸式：Toolbar 背景延伸到状态栏，底部避开手势导航条
        EdgeToEdge.apply(this, findViewById(R.id.toolbar))

        FileShareManager.init(this)
        client = FileShareClient(LanSyncManager.settings())

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

        bindSwitches()

        deviceAdapter = FsDeviceAdapter { d ->
            pendingTarget = d.host to d.port
            pickFiles.launch(arrayOf("*/*"))
        }
        findViewById<RecyclerView>(R.id.recyclerDevices).apply {
            layoutManager = LinearLayoutManager(this@FileShareActivity)
            adapter = deviceAdapter
        }

        recordAdapter = RecordAdapter(
            onClick = { r -> onRecordClick(r) },
            onLongClick = { r -> enterSelectionMode(r) }
        )
        findViewById<RecyclerView>(R.id.recyclerRecords).apply {
            layoutManager = LinearLayoutManager(this@FileShareActivity)
            adapter = recordAdapter
        }
        bindRecordsBottomBar()

        // 接收记录搜索：实时过滤显示；搜索词变化时清空勾选，避免误删不可见条目
        findViewById<EditText>(R.id.etRecSearch).addTextChangedListener { text ->
            recQuery = text?.toString() ?: ""
            if (selected.isNotEmpty()) selected.clear()
            refreshRecordList()
        }

        // 多选模式下按返回键 = 退出多选，而不是关闭页面
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = exitSelectionMode()
        }
        onBackPressedDispatcher.addCallback(this, backCallback)

        findViewById<Button>(R.id.btnSendIp).setOnClickListener { showIpDialog() }

        // 待接收列表的批量答复
        findViewById<Button>(R.id.btnAcceptAll).setOnClickListener {
            pendingBatches.values.toList().forEach {
                respondPendingBatch(it.batch.id, it.batch.files.indices.toList())
            }
            pendingUis.keys.toList().forEach { respondPending(it, true) }
        }
        findViewById<Button>(R.id.btnRejectAll).setOnClickListener {
            pendingBatches.keys.toList().forEach { respondPendingBatch(it, emptyList()) }
            pendingUis.keys.toList().forEach { respondPending(it, false) }
        }

        findViewById<Button>(R.id.btnRefresh).setOnClickListener {
            // 主动询问在线设备立即回应；beacon 监听 socket 异常时顺便触发重建
            FileShareManager.discovery.queryNow()
            FileShareManager.discovery.kickListener()
            Toast.makeText(this, "正在刷新设备列表…", Toast.LENGTH_SHORT).show()
        }

        // 在线设备列表
        lifecycleScope.launch {
            FileShareManager.discovery.devices.collectLatest { list ->
                deviceAdapter.submit(list)
                findViewById<TextView>(R.id.tvDevicesEmpty).visibility =
                    if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }
        // 接收记录列表
        lifecycleScope.launch {
            ClipDatabase.get(this@FileShareActivity).transferDao().observeAll()
                .collectLatest { list ->
                    records = list
                    // 清掉已消失记录的勾选状态
                    selected.retainAll(list.map { it.id }.toSet())
                    refreshRecordList()
                }
        }
        // 页面可见期间每 5 秒主动询问一次，加快设备出现速度
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    FileShareManager.discovery.queryNow()
                    delay(5_000)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 已加锁时跳解锁页并结束本页
        if (checkAppLock()) return
        // 从设置页返回时，窗口效果可能已变更，重新应用
        com.clipditto.app.util.WindowEffect.apply(this)
        // 注册前台确认入口：本页可见时来文件进入待接收列表，不走通知
        FileShareManager.confirmUiHandler = { p -> addPending(p) }
        FileShareManager.batchUiHandler = { p -> addPendingBatch(p) }
        // 接收进度入口：本页可见时接收中面板逐帧刷新
        FileShareManager.progressUiHandler = { p -> onRecvProgress(p) }
        // 对方取消发送入口：移除对应待接收行并提示
        FileShareManager.cancelUiHandler = { id -> onCancelPending(id) }
        // 补投在后台期间到达、只发了通知的请求（点通知进页面 / 手动打开页面都能看到）
        FileShareManager.replayPendingToUi()
        FileShareManager.discovery.queryNow()
        refreshUi()
        refreshMyInfo()
    }

    override fun onPause() {
        super.onPause()
        FileShareManager.confirmUiHandler = null
        FileShareManager.batchUiHandler = null
        FileShareManager.progressUiHandler = null
        FileShareManager.cancelUiHandler = null
    }

    override fun onDestroy() {
        // 移除待接收列表的倒计时任务与接收汇总任务，防止 Activity 销毁后回调泄漏
        uiHandler.removeCallbacks(pendingTicker)
        uiHandler.removeCallbacks(recvFinishCheck)
        super.onDestroy()
    }

    // ---------------- 开关 ----------------

    private fun bindSwitches() {
        // 接收能力常驻，只剩「自动接收」一个开关，始终可点
        findViewById<SwitchCompat>(R.id.swFsAutoReceive).setOnCheckedChangeListener { _, on ->
            FileShareManager.settings.autoReceive = on
        }
    }

    private fun refreshUi() {
        val s = FileShareManager.settings
        findViewById<SwitchCompat>(R.id.swFsAutoReceive).isChecked = s.autoReceive
        // 存储位置与局域网同步共用同一份设置，这里只读展示
        val dir = LanSyncManager.settings().syncDirUri
        findViewById<TextView>(R.id.tvFsSavePath).text =
            if (dir == null) "存储位置（与局域网同步共用）：系统 Download/ClipDitto"
            else "存储位置（与局域网同步共用）：${displayDirName(dir)}"
    }

    /** 把 SAF 树 URI 转为可读目录名，如 "primary:Download/clip" → "Download/clip" */
    private fun displayDirName(treeUri: String): String =
        runCatching {
            Uri.decode(Uri.parse(treeUri).lastPathSegment ?: treeUri).substringAfter(':')
        }.getOrDefault(treeUri)

    /** 顶部本机信息行：名称 + 局域网 IP:端口（供对方手动输入） */
    private fun refreshMyInfo() {
        val name = LanSyncManager.settings().deviceName
        val ip = FileShareManager.localIp()
        val port = LanSyncManager.serverPort
        findViewById<TextView>(R.id.tvMyInfo).text =
            if (ip == null) "本机：$name · 未连接局域网"
            else "本机：$name · $ip:$port"
    }

    // ---------------- 待接收列表（前台手动确认） ----------------

    /** 每秒刷新待接收倒计时并移除已超时项（服务端已按超时拒收，无需再答复） */
    private val pendingTicker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            var removed = false
            val it = pendingUis.entries.iterator()
            while (it.hasNext()) {
                val ui = it.next().value
                val left = (ui.deadline - now) / 1000
                if (left <= 0) {
                    it.remove()
                    removed = true
                } else {
                    ui.cdView?.text = "${left}s"
                }
            }
            val bit = pendingBatches.entries.iterator()
            while (bit.hasNext()) {
                val ui = bit.next().value
                val left = (ui.deadline - now) / 1000
                if (left <= 0) {
                    bit.remove()
                    removed = true
                } else {
                    ui.cdView?.text = "${left}s"
                }
            }
            if (removed) renderPending()
            if (pendingUis.isNotEmpty() || pendingBatches.isNotEmpty()) {
                uiHandler.postDelayed(this, 1_000)
            }
        }
    }

    /**
     * 前台收到接收请求：加入待接收列表（在 HTTP 服务线程上被调用，转到主线程）。
     * 多个文件/设备同时发来时全部列出，可逐个或批量答复；
     * 用户点击后通过 resolvePending 解出服务线程的等待锁。
     */
    private fun addPending(p: PendingTransfer) {
        runOnUiThread {
            if (isFinishing || isDestroyed) {
                FileShareManager.resolvePending(p.id, false)
                return@runOnUiThread
            }
            pendingUis[p.id] = PendingUi(
                p, p.createdAt + FileShareManager.CONFIRM_TIMEOUT_SEC * 1000
            )
            renderPending()
            uiHandler.removeCallbacks(pendingTicker)
            uiHandler.postDelayed(pendingTicker, 1_000)
        }
    }

    /** 答复一个待接收请求：从列表移除并解出服务端等待锁 */
    private fun respondPending(id: String, accept: Boolean) {
        pendingUis.remove(id)
        renderPending()
        FileShareManager.resolvePending(id, accept)
    }

    /** 「本批都接收」：接收该请求并临时免确认同一设备的后续文件 */
    private fun respondPendingTrust(id: String) {
        pendingUis.remove(id)
        renderPending()
        FileShareManager.resolvePendingAndTrust(id)
    }

    /**
     * 前台收到批量清单：加入待接收列表（在 HTTP 服务线程上被调用，转到主线程）。
     * 用户逐个勾选后通过 resolvePendingBatch 解出服务线程的等待锁。
     */
    private fun addPendingBatch(p: PendingBatch) {
        runOnUiThread {
            if (isFinishing || isDestroyed) {
                FileShareManager.resolvePendingBatch(p.id, emptyList())
                return@runOnUiThread
            }
            pendingBatches[p.id] = PendingBatchUi(
                p, p.createdAt + FileShareManager.BATCH_CONFIRM_TIMEOUT_SEC * 1000
            )
            renderPending()
            uiHandler.removeCallbacks(pendingTicker)
            uiHandler.postDelayed(pendingTicker, 1_000)
        }
    }

    /** 答复批量清单：提交勾选的文件序号（空列表 = 全部拒绝） */
    private fun respondPendingBatch(id: String, accepted: List<Int>) {
        pendingBatches.remove(id)
        renderPending()
        FileShareManager.resolvePendingBatch(id, accepted)
    }

    /** 对方在确认期间取消发送（服务线程回调，转主线程）：移除对应待接收行并提示 */
    private fun onCancelPending(id: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val removedSingle = pendingUis.remove(id) != null
            val removedBatch = pendingBatches.remove(id) != null
            if (removedSingle || removedBatch) {
                renderPending()
                Toast.makeText(this, "对方已取消发送", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 重建待接收列表（数据量小，全量重建即可；倒计时由 ticker 每秒更新） */
    private fun renderPending() {
        val panel = findViewById<View>(R.id.pendingPanel)
        val list = findViewById<LinearLayout>(R.id.pendingList)
        // 计数 = 批量清单里的文件数 + 单文件请求数
        val total = pendingBatches.values.sumOf { it.batch.files.size } + pendingUis.size
        findViewById<TextView>(R.id.tvPendingTitle).text = "待接收（$total）"
        panel.visibility = if (total == 0) View.GONE else View.VISIBLE
        list.removeAllViews()
        val now = System.currentTimeMillis()
        // 批量清单排在前：整组文件逐个勾选
        for (ui in pendingBatches.values) {
            list.addView(buildBatchItem(list, ui, now))
        }
        for (ui in pendingUis.values) {
            val p = ui.transfer
            val item = layoutInflater.inflate(R.layout.item_fs_pending, list, false)
            item.findViewById<TextView>(R.id.tvPendingFileName).text = p.fileName
            item.findViewById<TextView>(R.id.tvPendingFrom).text =
                "来自「${p.fromDeviceName}」 · ${FileShareManager.formatSize(p.fileSize)}"
            val cd = item.findViewById<TextView>(R.id.tvPendingCd)
            cd.text = "${((ui.deadline - now) / 1000).coerceAtLeast(0)}s"
            ui.cdView = cd
            item.findViewById<View>(R.id.btnPendingTrust)
                .setOnClickListener { respondPendingTrust(p.id) }
            item.findViewById<View>(R.id.btnPendingAccept)
                .setOnClickListener { respondPending(p.id, true) }
            item.findViewById<View>(R.id.btnPendingReject)
                .setOnClickListener { respondPending(p.id, false) }
            list.addView(item)
        }
    }

    /**
     * 构建一条批量清单项：文件名/大小逐个列出，CheckBox 默认全选，
     * 「接收所选」提交勾选序号，「全部拒绝」整批拒收。
     */
    private fun buildBatchItem(parent: ViewGroup, ui: PendingBatchUi, now: Long): View {
        val b = ui.batch
        val item = layoutInflater.inflate(R.layout.item_fs_pending_batch, parent, false)
        item.findViewById<TextView>(R.id.tvBatchTitle).text = "批量文件（${b.files.size} 个）"
        val totalSize = b.files.sumOf { it.size }
        item.findViewById<TextView>(R.id.tvBatchFrom).text =
            "来自「${b.fromDeviceName}」 · 共 ${FileShareManager.formatSize(totalSize)}"
        val cd = item.findViewById<TextView>(R.id.tvBatchCd)
        cd.text = "${((ui.deadline - now) / 1000).coerceAtLeast(0)}s"
        ui.cdView = cd

        val fileList = item.findViewById<LinearLayout>(R.id.batchFileList)
        val boxes = b.files.mapIndexed { i, f ->
            CheckBox(this).apply {
                text = "${f.name}（${FileShareManager.formatSize(f.size)}）"
                textSize = 13f
                isChecked = true
                setOnLongClickListener {
                    Toast.makeText(this@FileShareActivity, f.name, Toast.LENGTH_SHORT).show()
                    true
                }
                fileList.addView(this)
            }
        }
        item.findViewById<View>(R.id.btnBatchAccept).setOnClickListener {
            val accepted = boxes.mapIndexedNotNull { i, cb -> if (cb.isChecked) i else null }
            respondPendingBatch(b.id, accepted)
        }
        item.findViewById<View>(R.id.btnBatchReject).setOnClickListener {
            respondPendingBatch(b.id, emptyList())
        }
        return item
    }

    // ---------------- 接收中面板（每文件一条进度） ----------------

    /** 接收进度帧入口（HTTP 服务线程回调，转到主线程） */
    private fun onRecvProgress(p: RecvProgress) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            // 本帧属于一次新传输，取消挂起的「本次结束」判定
            uiHandler.removeCallbacks(recvFinishCheck)
            when (p.state) {
                RecvState.RECEIVING -> upsertRecvRow(p)
                RecvState.DONE -> {
                    recvDone++
                    finishRecvRow(p, "已完成", R.color.badge_image)
                }
                RecvState.FAILED -> {
                    recvFailed++
                    finishRecvRow(p, "保存失败", R.color.badge_video)
                }
                RecvState.ABORTED -> {
                    recvAborted++
                    finishRecvRow(p, "已中断（对方取消或网络断开）", R.color.badge_video)
                }
                RecvState.REJECTED -> {
                    // 本机主动拒收：静默移除，不计入结果
                    recvRows.remove(p.sessionId)
                    renderRecvPanel()
                }
            }
            // 终态帧后延迟 800ms 判定本次传输是否全部结束（同批连续文件之间不算结束）
            if (p.state != RecvState.RECEIVING) {
                uiHandler.postDelayed(recvFinishCheck, 800)
            }
        }
    }

    /** 新增接收中行或就地刷新进度（只有增删行才全量重建） */
    private fun upsertRecvRow(p: RecvProgress) {
        val existing = recvRows[p.sessionId]
        if (existing == null) {
            recvRows[p.sessionId] = RecvRow(p)
            renderRecvPanel()
            return
        }
        existing.p = p
        val pct = if (p.total > 0) (p.received * 100 / p.total).toInt() else 0
        existing.bar?.progress = pct
        existing.statusView?.text =
            "${FileShareManager.formatSize(p.received)} / ${FileShareManager.formatSize(p.total)}（$pct%）"
    }

    /** 终态帧：行还在就就地标记结果；行不在（页面中途打开）补建后再标记 */
    private fun finishRecvRow(p: RecvProgress, status: String, colorRes: Int) {
        val row = recvRows[p.sessionId]
        if (row == null) {
            recvRows[p.sessionId] = RecvRow(p)
            renderRecvPanel()
            recvRows[p.sessionId]?.let { markRecvRow(it, status, colorRes) }
        } else {
            row.p = p
            markRecvRow(row, status, colorRes)
        }
    }

    private fun markRecvRow(row: RecvRow, status: String, colorRes: Int) {
        row.bar?.progress = 100
        row.statusView?.apply {
            text = status
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileShareActivity, colorRes))
        }
    }

    /** 重建接收中面板（数据量小；进度帧不走这里，由 upsertRecvRow 就地刷新） */
    private fun renderRecvPanel() {
        val panel = findViewById<View>(R.id.recvPanel)
        val list = findViewById<LinearLayout>(R.id.recvList)
        panel.visibility = if (recvRows.isEmpty()) View.GONE else View.VISIBLE
        val receiving = recvRows.values.count { it.p.state == RecvState.RECEIVING }
        findViewById<TextView>(R.id.tvRecvTitle).text =
            if (receiving > 0) "文件接收（接收中 $receiving / 共 ${recvRows.size}）"
            else "文件接收（${recvRows.size}）"
        list.removeAllViews()
        for (row in recvRows.values) {
            val p = row.p
            val item = layoutInflater.inflate(R.layout.item_fs_receiving, list, false)
            item.findViewById<TextView>(R.id.tvRecvFileName).text = p.fileName
            item.findViewById<TextView>(R.id.tvRecvFrom).text =
                "来自「${p.fromDeviceName}」 · ${FileShareManager.formatSize(p.total)}"
            val bar = item.findViewById<ProgressBar>(R.id.barReceiving)
            val statusView = item.findViewById<TextView>(R.id.tvRecvStatus)
            val pct = if (p.total > 0) (p.received * 100 / p.total).toInt() else 0
            bar.progress = pct
            row.bar = bar
            row.statusView = statusView
            when (p.state) {
                RecvState.RECEIVING -> statusView.text =
                    "${FileShareManager.formatSize(p.received)} / ${FileShareManager.formatSize(p.total)}（$pct%）"
                RecvState.DONE -> markRecvRow(row, "已完成", R.color.badge_image)
                RecvState.FAILED -> markRecvRow(row, "保存失败", R.color.badge_video)
                RecvState.ABORTED -> markRecvRow(row, "已中断（对方取消或网络断开）", R.color.badge_video)
            }
            list.addView(item)
        }
    }

    /** 突发结束判定：没有接收中的行且本次有结果，则弹汇总窗并清空面板 */
    private fun maybeShowRecvSummary() {
        if (recvRows.values.any { it.p.state == RecvState.RECEIVING }) return
        val total = recvDone + recvFailed + recvAborted
        if (total == 0) return
        showRecvResult(recvDone, recvFailed, recvAborted)
        recvDone = 0
        recvFailed = 0
        recvAborted = 0
        recvRows.clear()
        renderRecvPanel()
    }

    /** 接收汇总弹窗：结果计数 + 按钮读秒 10 秒后自动关闭 */
    private fun showRecvResult(done: Int, failed: Int, aborted: Int) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_fs_result, null)
        val allOk = failed == 0 && aborted == 0
        view.findViewById<TextView>(R.id.tvFsResultIcon).apply {
            text = if (allOk) "✓" else "!"
            backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(
                    this@FileShareActivity,
                    if (allOk) R.color.badge_image else R.color.badge_video
                )
            )
        }
        view.findViewById<TextView>(R.id.tvFsResultTitle).text =
            if (allOk) "接收完成" else "接收完成（有异常）"
        view.findViewById<TextView>(R.id.tvFsResultMsg).text = buildString {
            append("成功 $done 个")
            if (failed > 0) append("，保存失败 $failed 个")
            if (aborted > 0) append("，中断 $aborted 个（对方取消或网络断开）")
        }
        val dialog = MaterialAlertDialogBuilder(this).setView(view).create()
        val btn = view.findViewById<Button>(R.id.btnFsResultOk)
        btn.setOnClickListener { dialog.dismiss() }
        dialog.show()
        // 读秒自动关闭；弹窗销毁（含页面退出）时协程随 lifecycleScope 取消
        lifecycleScope.launch {
            for (s in 10 downTo 1) {
                if (!dialog.isShowing) return@launch
                btn.text = "知道了（$s）"
                delay(1000)
            }
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    // ---------------- 发送 ----------------

    /** 手动输入 IP 发送：接受 "ip" 或 "ip:port"，默认端口 8765（与局域网同步共用） */
    private fun showIpDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "对方 IP，如 192.168.1.23 或 192.168.1.23:8765"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("输入 IP 发送")
            .setMessage("输入对方设备的局域网 IP（可带端口，默认 ${LanSettings.DEFAULT_PORT}），然后选择要发送的文件")
            .setView(input)
            .setPositiveButton("选择文件") { _, _ ->
                val target = parseHostPort(input.text.toString().trim())
                if (target == null) {
                    Toast.makeText(this, "IP 格式不正确", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                pendingTarget = target
                pickFiles.launch(arrayOf("*/*"))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 解析 "ip" / "ip:port"；IPv6 裸地址（含多个冒号）按不带端口处理 */
    private fun parseHostPort(s: String): Pair<String, Int>? {
        if (s.isBlank()) return null
        val idx = s.lastIndexOf(':')
        if (idx > 0 && s.indexOf(':') == idx) {
            // 恰好一个冒号：按 host:port 解析
            val host = s.substring(0, idx)
            val port = s.substring(idx + 1).toIntOrNull()
            if (host.isNotBlank() && port != null && port in 1..65535) return host to port
            return null
        }
        return s to LanSettings.DEFAULT_PORT
    }

    /** 待发送文件的元数据；读不到大小时先拷贝到缓存拿到准确大小 */
    private data class SendMeta(
        val name: String,
        val mime: String?,
        val size: Long,
        val tmpFile: File?
    )

    private fun resolveMeta(uri: Uri): SendMeta? = runCatching {
        var name: String? = null
        var size = -1L
        contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        val mime = contentResolver.getType(uri)
        if (size >= 0) return SendMeta(name ?: "文件", mime, size, null)
        // 读不到大小：先拷到缓存（发送需要固定 Content-Length）
        val tmp = File(cacheDir, "fs_send_${System.currentTimeMillis()}.tmp")
        contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        } ?: return null
        SendMeta(name ?: "文件", mime, tmp.length(), tmp)
    }.getOrNull()

    /**
     * 发送所选文件：先解析全部元数据并展示完整文件列表，再向对方提交批量清单——
     * 对方在待接收列表逐个勾选，只发送勾选的文件（带清单 id 免二次确认）；
     * 旧版对端无 /batch 端点时自动回退为逐文件发送、逐个确认。
     * 期间显示进度弹窗（可取消），结束后弹出汇总结果。
     */
    private fun sendFiles(uris: List<Uri>, host: String, port: Int) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_fs_send, null)
        val progressBar = view.findViewById<ProgressBar>(R.id.progressSend).apply {
            // 进度条表示当前文件的字节进度；tvSendCount 单独表示已完成文件数
            max = 100
            progress = 0
        }
        val tvFile = view.findViewById<TextView>(R.id.tvSendFile)
        val tvCount = view.findViewById<TextView>(R.id.tvSendCount)
        val tvProgress = view.findViewById<TextView>(R.id.tvSendProgress)
        val btnCancel = view.findViewById<Button>(R.id.btnSendCancel)
        val scroll = view.findViewById<ScrollView>(R.id.sendFileScroll)
        val fileList = view.findViewById<LinearLayout>(R.id.sendFileList)
        view.findViewById<TextView>(R.id.tvSendTarget).text = "发送到 $host:$port"
        tvCount.text = "0/${uris.size}"

        val okColor = androidx.core.content.ContextCompat.getColor(this, R.color.badge_image)
        val errColor = androidx.core.content.ContextCompat.getColor(this, R.color.badge_video)
        val hintColor = androidx.core.content.ContextCompat.getColor(this, R.color.text_hint)
        val accentColor = androidx.core.content.ContextCompat.getColor(this, R.color.accent_link)

        // 文件列表行：状态图标（○ 等待 / ⟳ 发送中 / ✓ 成功 / ✗ 失败 / — 未发送）+ 文件名
        data class Row(val icon: TextView, val name: TextView)

        val padV = (4 * resources.displayMetrics.density).toInt()
        val rows = uris.map { uri ->
            val icon = TextView(this).apply {
                text = "○"
                textSize = 13f
                setTextColor(hintColor)
                minWidth = (22 * resources.displayMetrics.density).toInt()
            }
            val name = TextView(this).apply {
                text = uri.lastPathSegment ?: "文件"
                textSize = 13f
                setTextColor(androidx.core.content.ContextCompat.getColor(
                    this@FileShareActivity, R.color.text_primary))
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, padV, 0, padV)
                addView(icon)
                addView(name)
            }
            fileList.addView(row)
            Row(icon, name)
        }
        // 文件多时限制列表高度，内部滚动
        scroll.post {
            val maxH = (220 * resources.displayMetrics.density).toInt()
            if (scroll.height > maxH) {
                scroll.layoutParams.height = maxH
                scroll.requestLayout()
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(view)
            .setCancelable(false)
            .create()
        dialog.show()

        client.resetCancel()
        btnCancel.setOnClickListener {
            // 断开当前连接并跳过剩余文件；已传完的文件不受影响
            client.cancel()
            btnCancel.isEnabled = false
            btnCancel.text = "正在取消…"
        }

        lifecycleScope.launch {
            var ok = 0
            var cancelled = false
            val failures = mutableListOf<String>()
            var done = 0
            fun bump() {
                done++
                tvCount.text = "$done/${uris.size}"
            }

            // 1) 解析所有文件元数据；读不到的直接标记失败
            val metas = arrayOfNulls<SendMeta>(uris.size)
            for ((i, uri) in uris.withIndex()) {
                val meta = withContext(Dispatchers.IO) { resolveMeta(uri) }
                if (meta == null) {
                    failures.add("（第 ${i + 1} 个文件无法读取信息）")
                    rows[i].icon.text = "✗"
                    rows[i].icon.setTextColor(errColor)
                    bump()
                } else {
                    metas[i] = meta
                    rows[i].name.text = meta.name
                }
            }

            val readyIdx = metas.indices.filter { metas[it] != null }
            if (readyIdx.isEmpty()) {
                dialog.dismiss()
                showSendResult(ok, failures, cancelled)
                return@launch
            }

            // 2) 提交批量清单：对方在待接收列表逐个勾选后返回接受的文件序号
            var batchId: String? = null
            var sendIdx = readyIdx
            tvFile.text = "等待对方勾选接收…"
            val id = UUID.randomUUID().toString()
            val plan = withContext(Dispatchers.IO) {
                client.proposeBatch(
                    host, port, id,
                    readyIdx.map { metas[it]!!.name to metas[it]!!.size }
                )
            }
            when (plan) {
                is FileShareClient.BatchPlan.Accepted -> {
                    val accepted = plan.indices.toSet()
                    // 清单序号对应 readyIdx 的顺序
                    sendIdx = readyIdx.filterIndexed { pos, _ -> pos in accepted }
                    readyIdx.forEachIndexed { pos, i ->
                        if (pos !in accepted) {
                            rows[i].icon.text = "—"
                            rows[i].icon.setTextColor(hintColor)
                            failures.add("${metas[i]!!.name}：对方未接收")
                            metas[i]?.tmpFile?.delete()
                            bump()
                        }
                    }
                    if (sendIdx.isEmpty()) {
                        dialog.dismiss()
                        showSendResult(ok, failures, cancelled)
                        return@launch
                    }
                    batchId = id
                }
                FileShareClient.BatchPlan.Unsupported -> {
                    // 旧版对端（无 /batch 路由）：回退逐文件发送，对方逐个确认
                    batchId = null
                    sendIdx = readyIdx
                }
                is FileShareClient.BatchPlan.Failed -> {
                    readyIdx.forEach { i ->
                        rows[i].icon.text = "✗"
                        rows[i].icon.setTextColor(errColor)
                        metas[i]?.tmpFile?.delete()
                        bump()
                    }
                    dialog.dismiss()
                    if (plan.error.message?.contains("已取消") == true) {
                        showSendResult(ok, failures, true)
                    } else {
                        failures.add(plan.error.message ?: "批量请求失败")
                        showSendResult(ok, failures, false)
                    }
                    return@launch
                }
            }

            // 3) 逐个发送（批量勾选的带 batchId 免确认；回退模式不带，对方逐个确认）
            for (i in sendIdx) {
                val meta = metas[i]!!
                tvFile.text = meta.name
                tvProgress.text = "0 B / ${FileShareManager.formatSize(meta.size)}（0%）"
                progressBar.progress = 0
                rows[i].icon.text = "⟳"
                rows[i].icon.setTextColor(accentColor)
                val err = withContext(Dispatchers.IO) {
                    runCatching {
                        client.send(
                            host, port, meta.name, meta.mime, meta.size, batchId,
                            onProgress = { sent, total ->
                                runOnUiThread {
                                    if (isFinishing || isDestroyed || !dialog.isShowing) {
                                        return@runOnUiThread
                                    }
                                    val safeSent = sent.coerceIn(0L, total)
                                    val pct = if (total > 0) {
                                        (safeSent.toDouble() * 100 / total).toInt()
                                    } else {
                                        0
                                    }
                                    progressBar.progress = pct
                                    tvProgress.text =
                                        "${FileShareManager.formatSize(safeSent)} / " +
                                        "${FileShareManager.formatSize(total)}（$pct%）"
                                }
                            }
                        ) {
                            meta.tmpFile?.inputStream()
                                ?: contentResolver.openInputStream(uris[i])
                        }
                    }.exceptionOrNull()?.message
                }
                meta.tmpFile?.delete()
                when {
                    err == null -> {
                        ok++
                        rows[i].icon.text = "✓"
                        rows[i].icon.setTextColor(okColor)
                    }
                    err.contains("已取消") -> {
                        cancelled = true
                        rows[i].icon.text = "✗"
                        rows[i].icon.setTextColor(errColor)
                        bump()
                        // 剩余未发送的标记跳过
                        sendIdx.drop(sendIdx.indexOf(i) + 1).forEach { j ->
                            rows[j].icon.text = "—"
                            rows[j].icon.setTextColor(hintColor)
                            metas[j]?.tmpFile?.delete()
                            bump()
                        }
                        break
                    }
                    else -> {
                        failures.add("${meta.name}：$err")
                        rows[i].icon.text = "✗"
                        rows[i].icon.setTextColor(errColor)
                    }
                }
                bump()
            }
            dialog.dismiss()
            showSendResult(ok, failures, cancelled)
        }
    }

    /** 发送结果弹窗：状态图标 + 汇总信息，按钮读秒 5 秒后自动关闭 */
    private fun showSendResult(ok: Int, failures: List<String>, cancelled: Boolean = false) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_fs_result, null)
        // 全部成功绿 ✓，有失败或取消橙 !
        val allOk = failures.isEmpty() && !cancelled
        // 全部成功绿 ✓，有失败橙 !
        view.findViewById<TextView>(R.id.tvFsResultIcon).apply {
            text = if (allOk) "✓" else "!"
            backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(
                    this@FileShareActivity,
                    if (allOk) R.color.badge_image else R.color.badge_video
                )
            )
        }
        view.findViewById<TextView>(R.id.tvFsResultTitle).text =
            when {
                cancelled -> "已取消发送"
                allOk -> "发送完成"
                else -> "部分发送失败"
            }
        view.findViewById<TextView>(R.id.tvFsResultMsg).text = buildString {
            append("成功 $ok 个")
            if (cancelled) append("，其余已取消")
            if (failures.isNotEmpty()) {
                append("，失败 ${failures.size} 个\n")
                append(failures.joinToString("\n"))
            }
        }

        val dialog = MaterialAlertDialogBuilder(this).setView(view).create()
        val btn = view.findViewById<Button>(R.id.btnFsResultOk)
        btn.setOnClickListener { dialog.dismiss() }
        dialog.show()
        // 读秒自动关闭；弹窗销毁（含页面退出）时协程随 lifecycleScope 取消
        lifecycleScope.launch {
            for (s in 5 downTo 1) {
                if (!dialog.isShowing) return@launch
                btn.text = "知道了（$s）"
                delay(1000)
            }
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    // ---------------- 接收记录 ----------------

    // ---------- 列表与多选 ----------

    private fun refreshRecordList() {
        // 搜索只影响显示：按文件名/来源设备模糊匹配（忽略大小写 + 子序列）
        val filtered = if (recQuery.isBlank()) records else records.filter {
            FuzzySearch.matches(recQuery, it.fileName) ||
                FuzzySearch.matches(recQuery, it.fromDeviceName)
        }
        recordAdapter.submit(filtered, selected.toSet(), selectionMode)
        val tvEmpty = findViewById<TextView>(R.id.tvRecordsEmpty)
        tvEmpty.text =
            if (records.isEmpty()) "暂无接收记录" else "没有匹配「$recQuery」的记录"
        tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        val bar = findViewById<LinearLayout>(R.id.recordsBottomBar)
        bar.visibility = if (selectionMode) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tvRecSelection).text = "已选 ${selected.size} 条"
        backCallback.isEnabled = selectionMode
    }

    /** 单击：多选模式下切换勾选，否则打开详情 */
    private fun onRecordClick(r: TransferRecord) {
        if (selectionMode) {
            if (!selected.remove(r.id)) selected.add(r.id)
            refreshRecordList()
        } else {
            showRecordDetail(r)
        }
    }

    /** 长按进入多选模式并选中该条 */
    private fun enterSelectionMode(r: TransferRecord) {
        if (selectionMode) return
        selectionMode = true
        selected.add(r.id)
        refreshRecordList()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selected.clear()
        refreshRecordList()
    }

    private fun bindRecordsBottomBar() {
        findViewById<Button>(R.id.btnRecDelete).setOnClickListener {
            val targets = records.filter { it.id in selected }
            if (targets.isEmpty()) {
                Toast.makeText(this, "请先勾选要删除的记录", Toast.LENGTH_SHORT).show()
            } else {
                confirmDeleteRecords(targets)
            }
        }
        findViewById<Button>(R.id.btnRecCancel).setOnClickListener { exitSelectionMode() }
    }

    // ---------- 详情与打开文件 ----------

    /** 详情对话框：文件名/大小/来源/时间/保存位置，按钮 打开文件 / 删除 / 关闭 */
    private fun showRecordDetail(r: TransferRecord) {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val msg = buildString {
            append("文件名：${r.fileName}\n")
            append("大小：${FileShareManager.formatSize(r.fileSize)}\n")
            append("来源：${r.fromDeviceName ?: "未知设备"}\n")
            append("接收时间：${fmt.format(Date(r.timestamp))}\n")
            append("保存位置：${displayPath(r.savedPath)}")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("文件详情")
            .setMessage(msg)
            .setPositiveButton("打开文件") { _, _ -> openRecordFile(r) }
            .setNegativeButton("删除") { _, _ -> confirmDeleteRecords(listOf(r)) }
            .setNeutralButton("关闭", null)
            .show()
    }

    /**
     * 保存位置的可读展示（content:// 只是句柄，文件本体只有一个）：
     * - MediaStore 下载 URI（默认目录落盘）：查 RELATIVE_PATH + DISPLAY_NAME
     *   拼成真实路径，如 "Download/ClipDitto/xxx.jpg"；查不到则原样显示
     * - SAF 目录树文档 URI：documentId（"primary:Download/clip/xx"）转 "Download/clip/xx"
     * - 本地路径（API 26-28 私有目录回退）：原样显示
     */
    private fun displayPath(path: String): String {
        if (!MediaFiles.isContentUri(path)) return path
        val uri = Uri.parse(path)
        if (uri.authority?.startsWith("media") == true) {
            return runCatching {
                contentResolver.query(
                    uri,
                    arrayOf(
                        android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME
                    ),
                    null, null, null
                )?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val dir = c.getString(0)
                    val name = c.getString(1)
                    if (dir.isNullOrBlank() || name.isNullOrBlank()) null
                    else dir + name  // RELATIVE_PATH 末尾自带 "/"
                }
            }.getOrNull() ?: path
        }
        return runCatching {
            val seg = Uri.decode(uri.lastPathSegment ?: path)
            if (seg.contains(':')) seg.substringAfter(':') else path
        }.getOrDefault(path)
    }

    /**
     * 用系统应用打开接收的文件：content:// 直接用；本地路径（API 26-28 私有目录回退）
     * 经 FileProvider 授权暴露。文件已不存在或没有可打开的应用时给出提示。
     */
    private fun openRecordFile(r: TransferRecord) {
        if (!MediaFiles.exists(this, r.savedPath)) {
            Toast.makeText(this, "文件不存在或已被手动移走", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = runCatching {
            if (MediaFiles.isContentUri(r.savedPath)) Uri.parse(r.savedPath)
            else FileProvider.getUriForFile(this, "$packageName.fileprovider", File(r.savedPath))
        }.getOrNull()
        if (uri == null) {
            Toast.makeText(this, "无法打开该文件", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, r.mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "没有可以打开此文件的应用", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- 删除（单条/批量共用） ----------

    /** 删除确认：可选是否同时删除已接收的文件（单条与批量共用同一流程） */
    private fun confirmDeleteRecords(targets: List<TransferRecord>) {
        if (targets.isEmpty()) return
        val title = if (targets.size == 1) "删除该记录？" else "删除选中的 ${targets.size} 条记录？"
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage("是否同时删除已接收的文件？")
            .setPositiveButton("删除记录和文件") { _, _ -> deleteRecords(targets, deleteFile = true) }
            .setNegativeButton("仅删除记录") { _, _ -> deleteRecords(targets, deleteFile = false) }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun deleteRecords(targets: List<TransferRecord>, deleteFile: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            var fileFailures = 0
            if (deleteFile) {
                // content:// 和本地路径统一走 MediaFiles 删除
                targets.forEach {
                    if (!MediaFiles.delete(applicationContext, it.savedPath)) fileFailures++
                }
            }
            ClipDatabase.get(applicationContext).transferDao()
                .deleteByIds(targets.map { it.id })
            launch(Dispatchers.Main) {
                exitSelectionMode()
                Toast.makeText(
                    this@FileShareActivity,
                    if (deleteFile && fileFailures > 0)
                        "已删除 ${targets.size} 条记录，$fileFailures 个文件删除失败（可能已被手动移走）"
                    else "已删除 ${targets.size} 条记录",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}

/** 在线设备列表：头像 + 名称/型号 + 在线状态与地址 */
private class FsDeviceAdapter(
    private val onClick: (FsDevice) -> Unit
) : RecyclerView.Adapter<FsDeviceAdapter.VH>() {

    private var items: List<FsDevice> = emptyList()

    fun submit(list: List<FsDevice>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val avatar: TextView = v.findViewById(R.id.tvFsAvatar)
        val name: TextView = v.findViewById(R.id.tvFsName)
        val host: TextView = v.findViewById(R.id.tvFsHost)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_fs_device, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val d = items[position]
        holder.avatar.text = d.name.firstOrNull()?.toString() ?: "?"
        holder.name.text =
            if (d.model.isNullOrBlank()) d.name else "${d.name}（${d.model}）"
        holder.host.text = "在线 · ${d.host}:${d.port}" + (if (d.legacy) " · PC" else "")
        holder.itemView.setOnClickListener { onClick(d) }
    }

    override fun getItemCount(): Int = items.size
}

/** 接收记录列表：文件名 + 大小/时间/来源设备；多选模式下显示 CheckBox */
private class RecordAdapter(
    private val onClick: (TransferRecord) -> Unit,
    private val onLongClick: (TransferRecord) -> Unit
) : RecyclerView.Adapter<RecordAdapter.VH>() {

    private var items: List<TransferRecord> = emptyList()
    private var selected: Set<Long> = emptySet()
    private var selectionMode = false

    fun submit(list: List<TransferRecord>, selected: Set<Long>, selectionMode: Boolean) {
        items = list
        this.selected = selected
        this.selectionMode = selectionMode
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val icon: TextView = v.findViewById(R.id.tvRecIcon)
        val name: TextView = v.findViewById(R.id.tvRecName)
        val meta: TextView = v.findViewById(R.id.tvRecMeta)
        val check: CheckBox = v.findViewById(R.id.checkRec)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_transfer_record, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val r = items[position]
        holder.icon.text = r.fileName.firstOrNull()?.toString() ?: "件"
        holder.name.text = r.fileName
        holder.meta.text = "${FileShareManager.formatSize(r.fileSize)} · " +
            "${fmt.format(Date(r.timestamp))} · 来自 ${r.fromDeviceName ?: "未知设备"}"
        val isSelected = r.id in selected
        holder.itemView.setBackgroundResource(
            if (isSelected) R.drawable.bg_item_selected else R.drawable.bg_item
        )
        holder.check.visibility = if (selectionMode) View.VISIBLE else View.GONE
        // 勾选状态只作展示，切换统一走 item 点击，避免两套入口状态不一致
        holder.check.isChecked = isSelected
        holder.itemView.setOnClickListener { onClick(r) }
        holder.itemView.setOnLongClickListener {
            onLongClick(r)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    companion object {
        private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    }
}
