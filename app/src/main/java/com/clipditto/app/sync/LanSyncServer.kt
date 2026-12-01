package com.clipditto.app.sync

import android.content.Context
import android.util.Log
import com.clipditto.app.data.ClipItem
import com.clipditto.app.data.ClipRepository
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** 批量清单里的一个待收文件 */
data class BatchFile(val name: String, val size: Long)

/**
 * 文件共享（POST /fs/send）接收处理器：由 share 包的 FileShareManager 注册/注销。
 * 定义在 sync 包以避免 sync → share 的反向依赖；文件共享本身免配对、免 token。
 */
interface FsReceiveHandler {
    /** 文件共享「允许接收文件」开关是否开启 */
    fun isEnabled(): Boolean

    /** 等待用户确认是否接收（自动接收时直接返回 true），可阻塞最多 30 秒 */
    fun awaitAccept(
        fileName: String, fileSize: Long, mime: String?,
        fromDeviceId: String?, fromDeviceName: String
    ): Boolean

    /**
     * 批量清单确认：返回用户勾选的文件序号列表（空列表 = 全部拒绝）；
     * null = 等待超时。可阻塞最多 120 秒
     */
    fun awaitBatchAccept(
        batchId: String, files: List<BatchFile>,
        fromDeviceId: String?, fromDeviceName: String
    ): List<Int>?

    /** 批量清单命中：该文件在已勾选批次内则消耗一条并返回 true（免确认） */
    fun consumeBatchAccept(batchId: String, fileName: String, fileSize: Long): Boolean

    /** 接收确认后落盘并写传送记录，返回保存路径；失败返回 null */
    fun persist(
        fileName: String, mime: String?,
        fromDeviceId: String?, fromDeviceName: String,
        tmpFile: File
    ): String?

    /** 接收进度回调（HTTP 服务线程，不得阻塞）；默认空实现，界面不需要时不管 */
    fun onReceiveProgress(p: RecvProgress) {}

    /** 对端在确认期间取消/断开：撤销对应单文件待确认请求（含界面行）；默认空实现 */
    fun cancelPending(fileName: String, fromDeviceId: String?) {}

    /** 对端在批量清单确认期间取消/断开：撤销对应批次（含界面行）；默认空实现 */
    fun cancelPendingBatch(batchId: String) {}
}

/**
 * 本机局域网 HTTP 服务，向其他设备提供剪贴板内容。
 *
 * 接口：
 * - GET /info           设备信息（无需配对码）
 * - GET /clips?since=[&until=][&limit=][&order=]  拉取记录（需配对码 + 共享开关开启）；
 *   带 order 参数（asc/desc）时是分页语义：since/until/limit/排序全部生效；
 *   不带 order 而带 limit 时是旧版"最近 N 条"语义：纯按时间倒序取最新 N 条，不走水位
 *   （保留该旧语义仅为兼容 4.15 及更早的安卓客户端）
 * - GET /file?id=       拉取媒体文件（需配对码 + 共享开关开启）
 * - POST /fs/send       文件共享接收（免配对免 token，由 [FsReceiveHandler] 处理）
 * - POST /recv          PC 端（copy-pc）文件发送接口（同样走文件共享流程）
 * - POST /batch         批量文件清单：先交文件名/大小列表给对方逐个勾选，
 *   之后带 X-Batch-Id 的文件传输免确认（旧版无此端点，发送方回退逐文件发送）
 *
 * 配对码通过 X-Token 请求头传递；请求方在 X-Device-Id 里带自己的 deviceId，
 * 服务端据此过滤掉"本来就来自该设备"的记录，避免内容在两台设备间循环复制。
 */
class LanSyncServer(
    private val context: Context,
    private val settings: LanSettings,
    private val repo: ClipRepository,
    /** 对方通过鉴权后回调，用于自动反向配对（一方手动配对，双方生效） */
    private val onAutoPair: (LanDevice) -> Unit = {},
    /**
     * 配对确认回调：返回 null 表示当前无人可确认（设备页不在前台），
     * true/false 表示用户同意/拒绝。可能在 HTTP 线程上阻塞等待用户操作。
     */
    private val pairApproval: (LanDevice) -> Boolean? = { null },
    /** 收到对方的解除配对通知时回调（参数为对方 deviceId） */
    private val onUnpaired: (String) -> Unit = {},
    /** 收到对方"已把你移出黑名单"通知时回调（参数为对方 deviceId） */
    private val onUnblocked: (String) -> Unit = {},
    /** 收到"你已被对方拉黑"通知（通过回连验证后）回调 */
    private val onBlockedBy: (String) -> Unit = {}
) {
    private val gson = Gson()
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    /** 文件共享接收处理器（FileShareManager 注册/注销；null = 未启用） */
    @Volatile
    var fsHandler: FsReceiveHandler? = null

    /** /fs/send 临时文件序号，避免同毫秒重名 */
    private val fsTmpSeq = AtomicInteger(0)

    val port: Int get() = serverSocket?.localPort ?: 0
    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        val socket = try {
            ServerSocket(settings.serverPort)
        } catch (e: Exception) {
            Log.w(TAG, "端口 ${settings.serverPort} 被占用，改用系统分配端口")
            ServerSocket(0)  // 端口被占用时让系统分配
        }
        serverSocket = socket
        running = true
        pool.execute { acceptLoop(socket) }
        Log.d(TAG, "局域网服务已启动，端口 ${socket.localPort}")
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (running) Log.w(TAG, "accept 失败: ${e.message}")
                break
            }
            pool.execute { runCatching { handle(client) }.onFailure {
                Log.w(TAG, "处理请求失败: ${it.message}")
            } }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = 10_000
        client.use { c ->
            val input = BufferedInputStream(c.getInputStream())
            val output = c.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2 || (parts[0] != "GET" && parts[0] != "POST")) {
                respond(output, 405, "text/plain", "Method Not Allowed")
                return
            }
            val method = parts[0]
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] =
                        line.substring(idx + 1).trim()
                }
            }

            val path = parts[1].substringBefore('?')
            val query = parseQuery(parts[1].substringAfter('?', ""))
            val clientIp = c.inetAddress?.hostAddress ?: ""

            // 文件传输可能很大，body 读取期间放宽单次读超时（确认等待在读完 body 之后）
            if (method == "POST" && (path == "/fs/send" || path == "/recv")) {
                c.soTimeout = 60_000
            }

            when {
                method == "POST" && path == "/fs/send" -> handleFsSend(c, input, output, headers)
                method == "POST" && path == "/recv" ->
                    handleFsRecv(c, input, output, headers, query)
                method == "POST" && path == "/batch" -> handleFsBatch(c, input, output, headers)
                method == "POST" -> respond(output, 404, "text/plain", "Not Found")
                else -> when (path) {
                    "/info" -> handleInfo(output, headers)
                    "/pair" -> handlePair(output, headers, clientIp)
                    "/unpair" -> handleUnpair(output, headers)
                    "/unblocked" -> handleUnblocked(output, headers)
                    "/blocked" -> handleBlockedNotice(output, headers, clientIp)
                    "/clips" -> handleClips(output, headers, query, clientIp)
                    "/file" -> handleFile(output, headers, query, clientIp)
                    else -> respond(output, 404, "text/plain", "Not Found")
                }
            }
        }
    }

    // ---------------- 路由处理 ----------------

    private fun handleInfo(output: OutputStream, headers: Map<String, String>) {
        // 黑名单设备连 /info 都拿不到：对方扫描时无法确认本机存在。
        // 响应里带上本机信息，让对方知道"是被拉黑了"，从而在其本地隐藏本机。
        val requester = headers["x-device-id"]
        if (requester != null && requester in settings.getBlockedDevices()) {
            val json = JsonObject().apply {
                addProperty("error", "blocked")
                addProperty("deviceId", settings.deviceId)
                addProperty("name", settings.deviceName)
                addProperty("model", settings.deviceModel)
            }
            respond(output, 403, "application/json", gson.toJson(json))
            return
        }
        val json = JsonObject().apply {
            addProperty("deviceId", settings.deviceId)
            addProperty("name", settings.deviceName)
            addProperty("model", settings.deviceModel)
            addProperty("sharing", settings.sharing)
            // 文件共享接收是否开启（手动输 IP 发送前的探测用）
            addProperty("fs", if (fsHandler?.isEnabled() == true) 1 else 0)
            // 支持互传文件的 X-Enc 流解密：PC 发送方只对声明该能力的对端加密
            addProperty("xenc", 1)
            addProperty("version", PROTOCOL_VERSION)
        }
        respond(output, 200, "application/json", gson.toJson(json))
    }

    /**
     * 文件共享接收：免配对、免 token，不经过 authorize/配对检查。
     * 流程：读请求头 → body 流式落 cacheDir 临时文件 → 等待接收确认
     * （自动接收直接通过，否则前台弹窗/后台通知，最多 30 秒）→
     * 接收则落盘入库回 200，拒绝/超时回 409，未开启接收回 403。
     */
    private fun handleFsSend(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        // 文件共享接收常驻；handler 为 null 只是 FileShareManager 尚未初始化的兜底
        val handler = fsHandler
        if (handler == null) {
            respond(output, 403, "application/json", """{"error":"not_receiving"}""")
            return
        }
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength == null || contentLength < 0) {
            respond(output, 411, "application/json", """{"error":"length_required"}""")
            return
        }
        val fileName = headers["x-file-name"]?.let { urlDecode(it) } ?: "接收文件"
        val fromName = headers["x-device-name"]?.let { urlDecode(it) } ?: "未知设备"
        val fromId = headers["x-device-id"]
        val mime = headers["x-mime"]?.let { urlDecode(it) }
        // PC 端对已配对设备用 X-Enc 流加密；声明加密但 nonce 非法时拒绝，避免密文落盘
        val (encOn, encNonce) = encHeadersOf(headers)
        if (encOn && encNonce == null) {
            respond(output, 400, "application/json", """{"error":"bad_enc_nonce"}""")
            return
        }
        val decNonce = if (encOn) encNonce else null

        // 先把 body 完整落到临时文件，再询问用户是否接收（拒绝时不留垃圾）
        val tmp = File(
            context.cacheDir,
            "fs_recv_${System.currentTimeMillis()}_${fsTmpSeq.incrementAndGet()}.tmp"
        )
        val emit = progressEmitter(handler, fileName, fromName, contentLength)
        var received = 0L
        try {
            emit(0, RecvState.RECEIVING)
            tmp.outputStream().use { out ->
                copyExactly(input, out, contentLength, decNonce) { n ->
                    received = n
                    emit(n, RecvState.RECEIVING)
                }
            }
            // 批量清单已勾选（X-Batch-Id 命中）则免确认，否则逐文件确认
            val batchId = headers["x-batch-id"]
            val accept = if (batchId != null &&
                handler.consumeBatchAccept(batchId, fileName, tmp.length())
            ) {
                true
            } else {
                // 等待确认期间监视对端：对方取消发送（断开连接）即撤销待确认，不再干等倒计时
                val (peerGone, answer) = awaitWithPeerWatch(client, input, {
                    runCatching {
                        handler.awaitAccept(fileName, tmp.length(), mime, fromId, fromName)
                    }.getOrDefault(false)
                }) {
                    handler.cancelPending(fileName, fromId)
                }
                if (peerGone) {
                    Log.d(TAG, "对方在确认期间取消发送：$fileName 来自 $fromName")
                    emit(contentLength, RecvState.ABORTED)
                    return
                }
                answer == true
            }
            if (!accept) {
                Log.d(TAG, "文件共享接收被拒/超时：$fileName 来自 $fromName")
                emit(contentLength, RecvState.REJECTED)
                respond(output, 409, "application/json", """{"error":"rejected"}""")
                return
            }
            val saved = handler.persist(fileName, mime, fromId, fromName, tmp)
            if (saved == null) {
                Log.w(TAG, "文件共享落盘失败：$fileName")
                emit(contentLength, RecvState.FAILED)
                respond(output, 500, "application/json", """{"error":"store_failed"}""")
            } else {
                Log.d(TAG, "文件共享已接收：$fileName -> $saved")
                emit(contentLength, RecvState.DONE)
                respond(output, 200, "application/json", """{"ok":1}""")
            }
        } catch (e: EOFException) {
            Log.w(TAG, "文件未传完连接就断了：$fileName")
            emit(received, RecvState.ABORTED)
        } catch (e: IOException) {
            // 对方取消发送/网络中断：按中断处理（连接已死，无法再回错误响应）
            Log.w(TAG, "文件传输中断：$fileName（${e.message}）")
            emit(received, RecvState.ABORTED)
        } finally {
            tmp.delete()
        }
    }

    /**
     * PC 端（copy-pc）文件发送接口：POST /recv?name=<URL编码>&size=<字节数>。
     * 免配对免 token，复用文件共享的确认/落盘流程（FsReceiveHandler）；
     * 响应格式与 PC 端保持一致。size 参数仅供参考，以 Content-Length 为准。
     */
    private fun handleFsRecv(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>
    ) {
        // handler 为 null 只是 FileShareManager 尚未初始化的兜底
        val handler = fsHandler
        if (handler == null) {
            respond(output, 500, "application/json", """{"error":"handler_not_ready"}""")
            return
        }
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength == null || contentLength < 0) {
            respond(output, 400, "application/json", """{"error":"bad_request"}""")
            return
        }
        val fileName = query["name"]?.takeIf { it.isNotBlank() } ?: "接收文件"
        val fromName = headers["x-device-name"]?.let { urlDecode(it) } ?: "未知设备"
        val fromId = headers["x-device-id"]
        // PC 端对已配对设备用 X-Enc 流加密；声明加密但 nonce 非法时拒绝，避免密文落盘
        val (encOn, encNonce) = encHeadersOf(headers)
        if (encOn && encNonce == null) {
            respond(output, 400, "application/json", """{"error":"bad_enc_nonce"}""")
            return
        }
        val decNonce = if (encOn) encNonce else null

        // 先把 body 完整落到临时文件，再询问用户是否接收（拒绝时不留垃圾）
        val tmp = File(
            context.cacheDir,
            "fs_recv_${System.currentTimeMillis()}_${fsTmpSeq.incrementAndGet()}.tmp"
        )
        val emit = progressEmitter(handler, fileName, fromName, contentLength)
        var received = 0L
        try {
            emit(0, RecvState.RECEIVING)
            tmp.outputStream().use { out ->
                copyExactly(input, out, contentLength, decNonce) { n ->
                    received = n
                    emit(n, RecvState.RECEIVING)
                }
            }
            // PC 协议无 mime 字段，按 null 处理；批量清单已勾选（X-Batch-Id 命中）则免确认
            val start = System.currentTimeMillis()
            val batchId = headers["x-batch-id"]
            val accept = if (batchId != null &&
                handler.consumeBatchAccept(batchId, fileName, tmp.length())
            ) {
                true
            } else {
                // 等待确认期间监视对端：对方取消发送（断开连接）即撤销待确认，不再干等倒计时
                val (peerGone, answer) = awaitWithPeerWatch(client, input, {
                    runCatching {
                        handler.awaitAccept(fileName, tmp.length(), null, fromId, fromName)
                    }.getOrDefault(false)
                }) {
                    handler.cancelPending(fileName, fromId)
                }
                if (peerGone) {
                    Log.d(TAG, "对方在确认期间取消发送：$fileName 来自 $fromName")
                    emit(contentLength, RecvState.ABORTED)
                    return
                }
                answer == true
            }
            if (!accept) {
                // 区分用户主动拒绝与 30 秒确认超时（响应对齐 PC 协议格式）
                val timeout = System.currentTimeMillis() - start >= 25_000
                Log.d(TAG, "PC 文件接收被拒/超时：$fileName 来自 $fromName")
                emit(contentLength, RecvState.REJECTED)
                respond(
                    output, if (timeout) 409 else 403, "application/json",
                    if (timeout) """{"error":"confirm_timeout"}"""
                    else """{"error":"rejected"}"""
                )
                return
            }
            val saved = handler.persist(fileName, null, fromId, fromName, tmp)
            if (saved == null) {
                Log.w(TAG, "PC 文件落盘失败：$fileName")
                emit(contentLength, RecvState.FAILED)
                respond(output, 500, "application/json", """{"error":"store_failed"}""")
            } else {
                Log.d(TAG, "PC 文件已接收：$fileName -> $saved")
                emit(contentLength, RecvState.DONE)
                respond(
                    output, 200, "application/json",
                    """{"result":"ok","savedAs":${gson.toJson(fileName)}}"""
                )
            }
        } catch (e: EOFException) {
            Log.w(TAG, "文件未传完连接就断了：$fileName")
            emit(received, RecvState.ABORTED)
        } catch (e: IOException) {
            // 对方取消发送/网络中断：按中断处理（连接已死，无法再回错误响应）
            Log.w(TAG, "文件传输中断：$fileName（${e.message}）")
            emit(received, RecvState.ABORTED)
        } finally {
            tmp.delete()
        }
    }

    /**
     * 批量文件清单：POST /batch，body 为 JSON（batchId + files 名称/大小列表）。
     * 用户在待接收列表逐个勾选后响应 200，返回勾选的文件序号数组；全部拒绝为空数组；
     * 120 秒未操作返回 409。旧版无此端点（404），发送方回退逐文件发送。
     */
    private fun handleFsBatch(
        client: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        val handler = fsHandler
        if (handler == null) {
            respond(output, 403, "application/json", """{"error":"not_receiving"}""")
            return
        }
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength == null || contentLength < 0) {
            respond(output, 411, "application/json", """{"error":"length_required"}""")
            return
        }
        // 清单上限 1MB（数百个文件足够），防超大请求体耗尽内存
        if (contentLength > 1_000_000) {
            respond(output, 413, "application/json", """{"error":"manifest_too_large"}""")
            return
        }
        val buf = java.io.ByteArrayOutputStream()
        try {
            copyExactly(input, buf, contentLength)
        } catch (e: EOFException) {
            Log.w(TAG, "批量清单未传完连接就断了")
            return
        }
        val json = runCatching {
            gson.fromJson(String(buf.toByteArray(), StandardCharsets.UTF_8), JsonObject::class.java)
        }.getOrNull()
        val batchId = json?.get("batchId")?.asString ?: ""
        val filesArr = json?.getAsJsonArray("files")
        if (batchId.isEmpty() || filesArr == null || filesArr.size() == 0) {
            respond(output, 400, "application/json", """{"error":"bad_manifest"}""")
            return
        }
        // 单批最多 500 个文件；文件名与 /fs/send 的 X-File-Name 同口径（原文），按名称+大小匹配消耗
        val files = filesArr.take(500).map {
            val o = it.asJsonObject
            BatchFile(o.get("name")?.asString ?: "文件", o.get("size")?.asLong ?: 0L)
        }
        val fromName = headers["x-device-name"]?.let { urlDecode(it) } ?: "未知设备"
        val fromId = headers["x-device-id"]
        // 等待勾选期间监视对端：对方取消发送（断开连接）即撤销批次，不再干等倒计时
        val (peerGone, accepted) = awaitWithPeerWatch(client, input, {
            runCatching {
                handler.awaitBatchAccept(batchId, files, fromId, fromName)
            }.getOrNull()
        }) {
            handler.cancelPendingBatch(batchId)
        }
        if (peerGone) {
            Log.d(TAG, "对方在批量确认期间取消发送：${files.size} 个文件来自 $fromName")
            return
        }
        if (accepted == null) {
            Log.d(TAG, "批量清单确认超时：${files.size} 个文件来自 $fromName")
            respond(output, 409, "application/json", """{"error":"confirm_timeout"}""")
            return
        }
        val arr = JsonArray()
        accepted.forEach { arr.add(it) }
        val resp = JsonObject().apply {
            addProperty("ok", 1)
            add("accepted", arr)
        }
        Log.d(TAG, "批量清单已确认：接收 ${accepted.size}/${files.size} 个文件，来自 $fromName")
        respond(output, 200, "application/json", gson.toJson(resp))
    }

    /** 解析 X-Enc 头：first = 是否声明加密；second = nonce（仅声明且合法时非空） */
    private fun encHeadersOf(headers: Map<String, String>): Pair<Boolean, Long?> =
        (headers["x-enc"] == "1") to headers["x-enc-nonce"]?.toULongOrNull(16)?.toLong()

    /**
     * 在等待用户确认期间监视对端连接：确认阶段对端不会再发数据、只在等响应，
     * 读返回 -1 或抛异常即为对端取消/断开——回调 [onPeerGone] 撤销待确认并立即返回
     * （first = true），界面不用干等倒计时；读超时说明对端还在等，继续监视。
     * [await] 在守护线程里执行（确认等待可能长达 30/120 秒）。
     */
    private fun <T> awaitWithPeerWatch(
        client: Socket,
        input: BufferedInputStream,
        await: () -> T,
        onPeerGone: () -> Unit
    ): Pair<Boolean, T?> {
        val done = CountDownLatch(1)
        val ref = AtomicReference<T?>()
        thread(isDaemon = true) {
            ref.set(await())
            done.countDown()
        }
        while (done.count > 0) {
            try {
                client.soTimeout = 300
                val b = input.read()
                if (b == -1) break  // 对端关闭连接
                // 意外数据（协议上不会有）直接丢弃，继续监视
            } catch (e: SocketTimeoutException) {
                // 对端仍在等响应：继续监视（300ms 一轮，用户答复后下一轮即退出）
            } catch (e: IOException) {
                break  // 对端断开
            }
        }
        return if (done.count > 0) {
            // 对端已断开：撤销待确认（等待锁随之释放，await 线程很快退出）
            runCatching { onPeerGone() }
            done.await(2, TimeUnit.SECONDS)
            true to null
        } else {
            false to ref.get()
        }
    }

    /**
     * 精确读取 len 字节到输出流；对端提前断开抛 EOFException。
     * [decNonce] 非空时按 X-Enc（PC 互传 XOR 流加密）边读边解密，密钥 = 本机配对码；
     * carry 缓冲不足 8 字节的尾部，保证每轮解密都从 8 字节对齐的全局偏移开始。
     * [onBytes] 每轮写完回调累计已写字节数（进度上报用）。
     */
    private fun copyExactly(
        input: InputStream, out: OutputStream, len: Long, decNonce: Long? = null,
        onBytes: ((Long) -> Unit)? = null
    ) {
        val buf = ByteArray(64 * 1024)
        var remaining = len
        var carry = ByteArray(0)
        var chunkBase = 0L
        var writtenTotal = 0L
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("连接中断，文件未传完")
            remaining -= n
            if (decNonce == null) {
                out.write(buf, 0, n)
                writtenTotal += n
            } else {
                val data = carry + buf.copyOf(n)
                // 未到末尾只处理 8 对齐部分，余下留给下一轮；末尾一块可以不足 8 字节
                val process = if (remaining == 0L) data.size else data.size and -8
                if (process > 0) {
                    XorTransferCipher.cryptAt(
                        settings.pairingToken, decNonce, chunkBase, data, 0, process
                    )
                    out.write(data, 0, process)
                    chunkBase += (process / 8).toLong()
                    writtenTotal += process
                }
                carry = data.copyOfRange(process, data.size)
            }
            onBytes?.invoke(writtenTotal)
        }
        out.flush()
    }

    /**
     * 接收进度上报（HTTP 服务线程）：RECEIVING 帧按 100ms 节流（最后一帧必发），
     * 终态帧（DONE/FAILED/ABORTED/REJECTED）必发；回调异常只记日志不影响传输。
     */
    private fun progressEmitter(
        handler: FsReceiveHandler, fileName: String, fromName: String, total: Long
    ): (Long, Int) -> Unit {
        val sessionId = "fs_${System.currentTimeMillis()}_${fsTmpSeq.incrementAndGet()}"
        var lastEmit = 0L
        return { received, state ->
            val now = System.nanoTime()
            if (state != RecvState.RECEIVING || received >= total ||
                now - lastEmit >= 100_000_000L
            ) {
                lastEmit = now
                runCatching {
                    handler.onReceiveProgress(
                        RecvProgress(sessionId, fileName, fromName, received, total, state)
                    )
                }.onFailure { Log.w(TAG, "接收进度回调异常: ${it.message}") }
            }
        }
    }

    private fun handleClips(
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        clientIp: String
    ) {
        if (!authorize(output, headers)) return
        if (rejectIfBlocked(output, headers)) return
        if (rejectIfUnpaired(output, headers)) return
        maybeAutoPair(headers, clientIp)
        val since = query["since"]?.toLongOrNull() ?: 0L
        val until = query["until"]?.toLongOrNull() ?: Long.MAX_VALUE
        val limit = query["limit"]?.toIntOrNull() ?: 0
        // includeMine=1：请求方手动圈范围同步时，明确允许回传"本来来自它"的记录
        // （它可能已删除本机副本想恢复；去重由请求方按内容兜底，不会重复入库）
        val includeMine = query["includeMine"] == "1"
        // order 参数是"分页语义"的开关：带 order（PC 客户端、新版安卓客户端）时
        // since/until/order/limit 全部生效；不带 order 而带 limit 的是旧版安卓客户端的
        // "最近 N 条"，保持旧语义（忽略水位，纯时间倒序取最新 N 条）兼容。
        // 若不分这一层，PC 客户端翻页拉取（每页都带 limit=500）会被当成"最近 N 条"，
        // since 被忽略导致每页都返回相同的最新 500 条，PC 端翻页死循环
        val hasOrder = query.containsKey("order")
        val orderDesc = query["order"] == "desc"
        val requesterId = headers["x-device-id"] ?: ""
        val items = if (limit > 0 && !hasOrder) {
            // 旧版安卓客户端"最近 N 条"：不走水位（since/until 全部忽略），SQL 纯按时间倒序
            // LIMIT 取最新 N 条，环回防护在 SQL 里完成；线上输出统一转回升序
            val sql = if (includeMine)
                "SELECT * FROM clips ORDER BY timestamp DESC LIMIT $limit"
            else
                "SELECT * FROM clips WHERE remoteDeviceId IS NULL OR remoteDeviceId != '$requesterId' ORDER BY timestamp DESC LIMIT $limit"
            Log.d(TAG, "/clips 执行 SQL（最近N条旧语义，无水位）: $sql")
            runBlocking { repo.getRecent(limit, if (includeMine) null else requesterId) }
                .sortedBy { it.timestamp }
        } else {
            // 分页语义：水位 + 方向 + 页大小全部生效（环回防护在代码里过滤后再分页截取）
            Log.d(
                TAG, "/clips 执行 SQL（分页语义）: " +
                    "SELECT * FROM clips WHERE timestamp > $since " +
                    "ORDER BY timestamp ${if (orderDesc) "DESC" else "ASC"}" +
                    (if (limit > 0) " LIMIT $limit" else "") +
                    "（代码过滤: timestamp <= $until" +
                    (if (includeMine) "" else " 且排除来自 $requesterId 的记录") + "）"
            )
            runBlocking { repo.getSince(since) }
                // 环回防护：默认不回传"本来就来自请求方"的记录（防止内容绕圈放大）
                .filter { includeMine || it.remoteDeviceId == null || it.remoteDeviceId != requesterId }
                .filter { it.timestamp <= until }
                .let { l -> if (orderDesc) l.sortedByDescending { it.timestamp } else l }
                .let { l -> if (limit > 0) l.take(limit) else l }
        }
        Log.d(
            TAG, "/clips since=$since until=$until limit=$limit order=${query["order"]} → " +
                "返回 ${items.size} 条，时间范围 ${items.firstOrNull()?.timestamp}~${items.lastOrNull()?.timestamp}"
        )
        val list = items.map { it.toWire() }
        // 请求带 X-Pub-Key（对方开了加密传输）时加密响应
        val enc = encryptionFor(headers)
        if (enc != null) {
            val payload = SyncCrypto.encrypt(
                enc.second, gson.toJson(list).toByteArray(StandardCharsets.UTF_8)
            )
            respondEncrypted(output, payload, enc.first.publicB64)
        } else {
            respond(output, 200, "application/json", gson.toJson(list))
        }
    }

    private fun handleFile(
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
        clientIp: String
    ) {
        if (!authorize(output, headers)) return
        if (rejectIfBlocked(output, headers)) return
        if (rejectIfUnpaired(output, headers)) return
        maybeAutoPair(headers, clientIp)
        val id = query["id"]?.toLongOrNull()
        val item = id?.let { runBlocking { repo.getById(it) } }
        val path = item?.filePath
        if (path == null || !repo.mediaExists(path)) {
            respond(output, 404, "text/plain", "File Not Found")
            return
        }
        // 请求带 X-Pub-Key（对方开了加密传输）时加密响应
        val enc = encryptionFor(headers)
        if (enc != null) {
            // GCM 密文长度 = 12(IV) + 明文 + 16(认证标签)，可预先算出 Content-Length
            val total = 12 + repo.mediaLength(path) + 16
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "${SyncCrypto.HEADER_ENCRYPTED}: 1\r\n" +
                "${SyncCrypto.HEADER_PUB_KEY}: ${enc.first.publicB64}\r\n" +
                "Content-Length: $total\r\n" +
                "Connection: close\r\n\r\n"
            output.write(head.toByteArray(StandardCharsets.UTF_8))
            repo.openMedia(path)?.use { SyncCrypto.encryptStream(enc.second, it, output) }
            output.flush()
        } else {
            respondMedia(output, path)
        }
    }

    /**
     * 请求方要求加密时（带 X-Pub-Key 头）生成临时密钥对并导出共享密钥；
     * 没带或密钥格式异常返回 null → 明文响应（兼容旧版本）。
     * 注意请求头键在 handle() 里已统一转小写。
     */
    private fun encryptionFor(
        headers: Map<String, String>
    ): Pair<SyncCrypto.Ephemeral, javax.crypto.SecretKey>? {
        val peerPub = headers[SyncCrypto.HEADER_PUB_KEY.lowercase()] ?: return null
        return runCatching {
            val eph = SyncCrypto.generate()
            eph to SyncCrypto.deriveKey(eph, peerPub)
        }.onFailure { Log.w(TAG, "加密密钥交换失败，回退明文: ${it.message}") }
            .getOrNull()
    }

    /**
     * 配对请求：校验配对码后，根据「自动同意配对」设置决定直接通过
     * 还是弹窗等用户手动确认。通过后自动反向配对。
     */
    private fun handlePair(output: OutputStream, headers: Map<String, String>, clientIp: String) {
        if (!authorize(output, headers)) return
        val requester = buildRequester(headers, clientIp) ?: run {
            respond(output, 400, "application/json", """{"error":"bad_request"}""")
            return
        }
        val blocked = requester.deviceId in settings.getBlockedDevices()
        when {
            // 被显式拉黑的设备必须手动同意（即使开了自动同意），防止绕过确认悄悄重连
            blocked -> when (pairApproval(requester)) {
                true -> {
                    settings.unblockDevice(requester.deviceId)
                    onAutoPair(requester)
                    respond(output, 200, "application/json", """{"result":"ok"}""")
                }
                false -> respond(output, 409, "application/json", """{"error":"rejected"}""")
                null -> respond(output, 409, "application/json", """{"error":"need_confirm"}""")
            }
            settings.autoAcceptPair -> {
                onAutoPair(requester)
                respond(output, 200, "application/json", """{"result":"ok"}""")
            }
            else -> when (pairApproval(requester)) {
                true -> {
                    onAutoPair(requester)
                    respond(output, 200, "application/json", """{"result":"ok"}""")
                }
                false -> respond(output, 409, "application/json", """{"error":"rejected"}""")
                null -> respond(output, 409, "application/json", """{"error":"need_confirm"}""")
            }
        }
    }

    /** 被本机拉黑的设备：拒绝其内容请求并明确告知（对方收到后自动解除本地配对） */
    private fun rejectIfBlocked(output: OutputStream, headers: Map<String, String>): Boolean {
        val deviceId = headers["x-device-id"] ?: return false
        if (deviceId !in settings.getBlockedDevices()) return false
        Log.d(TAG, "已拉黑设备请求被拒: $deviceId")
        respond(output, 403, "application/json", """{"error":"unpaired"}""")
        return true
    }

    /**
     * 未配对设备（含已取消配对但仍持有旧配对码的）不允许拉取内容：
     * 明确返回 unpaired，对方客户端收到后会自动解除本地配对状态。
     * 必须在 maybeAutoPair 之前检查，否则请求方会被自动重新登记为已配对。
     */
    private fun rejectIfUnpaired(output: OutputStream, headers: Map<String, String>): Boolean {
        val deviceId = headers["x-device-id"]
        if (deviceId != null && deviceId in settings.getPairedDevices()) return false
        Log.d(TAG, "未配对设备内容请求被拒: $deviceId")
        respond(output, 403, "application/json", """{"error":"unpaired"}""")
        return true
    }

    /**
     * 对方主动通知"已取消配对"：只校验配对码（共享开关不影响解除配对），
     * 通过则立即在本地解除与该设备的配对。取消配对 ≠ 拉黑，不记 blockedBy。
     */
    private fun handleUnpair(output: OutputStream, headers: Map<String, String>) {
        val token = headers["x-token"]
        if (token != settings.pairingToken) {
            respond(output, 401, "application/json", """{"error":"bad_token"}""")
            return
        }
        val deviceId = headers["x-device-id"]
        if (deviceId.isNullOrBlank() || deviceId == settings.deviceId) {
            respond(output, 400, "application/json", """{"error":"bad_request"}""")
            return
        }
        Log.d(TAG, "收到对方解除配对通知: $deviceId")
        onUnpaired(deviceId)
        respond(output, 200, "application/json", """{"result":"ok"}""")
    }

    /** 对方通知"已把你移出黑名单"：清除 blockedBy 记录，恢复可见/可操作 */
    private fun handleUnblocked(output: OutputStream, headers: Map<String, String>) {
        val token = headers["x-token"]
        if (token != settings.pairingToken) {
            respond(output, 401, "application/json", """{"error":"bad_token"}""")
            return
        }
        val deviceId = headers["x-device-id"]
        if (deviceId.isNullOrBlank() || deviceId == settings.deviceId) {
            respond(output, 400, "application/json", """{"error":"bad_request"}""")
            return
        }
        Log.d(TAG, "收到对方移出黑名单通知: $deviceId")
        onUnblocked(deviceId)
        respond(output, 200, "application/json", """{"result":"ok"}""")
    }

    /**
     * 对方（可能未配对）通知"你已被我拉黑"。无需配对码，但为防止伪造，
     * 回连对方 /info 验证确实被拒（403 blocked）后才生效。
     */
    private fun handleBlockedNotice(
        output: OutputStream,
        headers: Map<String, String>,
        clientIp: String
    ) {
        val deviceId = headers["x-device-id"]
        val port = headers["x-my-port"]?.toIntOrNull() ?: 0
        if (deviceId.isNullOrBlank() || deviceId == settings.deviceId || port <= 0) {
            respond(output, 400, "application/json", """{"error":"bad_request"}""")
            return
        }
        val verified = try {
            // 对方 /info 返回 200：说明对方没拉黑本机，此通知是伪造的
            LanSyncClient(settings).fetchInfo(clientIp, port, timeoutMs = 2_000)
            false
        } catch (e: BlockedByException) {
            true   // 403 blocked：确认属实
        } catch (e: Exception) {
            false  // 连不上对方，无法验证，保守忽略
        }
        if (verified) {
            Log.d(TAG, "确认被 $deviceId 拉黑（已回连验证）")
            onBlockedBy(deviceId)
        }
        respond(output, 200, "application/json", """{"result":"ok","verified":$verified}""")
    }

    /** 从请求头构造请求方设备信息；缺少必要字段返回 null */
    private fun buildRequester(headers: Map<String, String>, clientIp: String): LanDevice? {
        val deviceId = headers["x-device-id"] ?: return null
        if (deviceId == settings.deviceId) return null
        val theirToken = headers["x-my-token"] ?: return null
        val name = headers["x-device-name"]
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: "未知设备"
        val model = headers["x-device-model"]
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
        val port = headers["x-my-port"]?.toIntOrNull() ?: 0
        return LanDevice(
            deviceId = deviceId,
            name = name,
            model = model,
            host = clientIp,
            port = port,
            sharing = true,
            paired = true,
            token = theirToken,
            online = true
        )
    }

    /**
     * 自动反向配对：对方带着有效配对码请求时，会附上它自己的配对码和监听端口，
     * 这里把它存为已配对设备，本机无需再手动输入对方配对码。
     */
    private fun maybeAutoPair(headers: Map<String, String>, clientIp: String) {
        val requester = buildRequester(headers, clientIp) ?: return
        if (requester.deviceId in settings.getBlockedDevices()) return  // 已拉黑，不自动恢复
        val existing = settings.getPairedDevices()[requester.deviceId]
        // 已配对且配对码/名称/端口都没变：无需更新
        if (existing != null && existing.token == requester.token &&
            existing.name == requester.name && existing.port == requester.port
        ) return
        Log.d(TAG, "自动反向配对/更新: ${requester.name}(${requester.deviceId})")
        onAutoPair(requester)
    }

    /** 校验共享开关 + 配对码；失败时已写出错误响应并返回 false */
    private fun authorize(output: OutputStream, headers: Map<String, String>): Boolean {
        if (!settings.sharing) {
            Log.w(TAG, "鉴权失败：共享未开启")
            respond(output, 403, "application/json", """{"error":"sharing_off"}""")
            return false
        }
        val token = headers["x-token"]
        if (token != settings.pairingToken) {
            Log.w(TAG, "鉴权失败：token 头=${token != null} 长度=${token?.length}（期望 6）")
            respond(output, 401, "application/json", """{"error":"bad_token"}""")
            return false
        }
        return true
    }

    // ---------------- 响应写出 ----------------

    private fun respond(output: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $code ${reason(code)}\r\n" +
            "Content-Type: $contentType; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    /** 加密响应：固定 200 + octet-stream，带 X-Encrypted / X-Pub-Key 头 */
    private fun respondEncrypted(output: OutputStream, body: ByteArray, pubB64: String) {
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "${SyncCrypto.HEADER_ENCRYPTED}: 1\r\n" +
            "${SyncCrypto.HEADER_PUB_KEY}: $pubB64\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(StandardCharsets.UTF_8))
        output.write(body)
        output.flush()
    }

    /** 媒体响应：filePath 可能是本地路径或 content:// 文档 URI，统一走 repo 访问 */
    private fun respondMedia(output: OutputStream, path: String) {
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: ${repo.mediaLength(path)}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(StandardCharsets.UTF_8))
        repo.openMedia(path)?.use { it.copyTo(output) }
        output.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 405 -> "Method Not Allowed"
        409 -> "Conflict"; 411 -> "Length Required"
        500 -> "Internal Server Error"; else -> "Error"
    }

    // ---------------- 工具 ----------------

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val ch = input.read()
            if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) {
                return if (prev == '\r'.code) sb.substring(0, sb.length - 1) else sb.toString()
            }
            sb.append(ch.toChar())
            prev = ch
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        return q.split("&").mapNotNull {
            val idx = it.indexOf('=')
            if (idx <= 0) null
            else urlDecode(it.substring(0, idx)) to urlDecode(it.substring(idx + 1))
        }.toMap()
    }

    private fun urlDecode(s: String): String =
        URLDecoder.decode(s, StandardCharsets.UTF_8.name())

    /** 记录 → 传输格式。媒体记录带文件名/大小，内容走 /file 单独下载 */
    private fun ClipItem.toWire(): JsonObject {
        val o = JsonObject()
        o.addProperty("id", id)
        o.addProperty("type", type)
        o.addProperty("text", text)
        o.addProperty("mimeType", mimeType)
        o.addProperty("sourceApp", sourceApp)
        o.addProperty("timestamp", timestamp)
        o.addProperty("remoteDeviceId", remoteDeviceId ?: settings.deviceId)
        o.addProperty("remoteId", remoteId ?: id)
        filePath?.let { p ->
            if (repo.mediaExists(p)) {
                o.addProperty("fileName", repo.mediaName(p))
                o.addProperty("fileSize", repo.mediaLength(p))
            }
        }
        return o
    }

    companion object {
        private const val TAG = "LanSyncServer"
        const val PROTOCOL_VERSION = 1
    }
}
