package com.braycep.mhyscanner

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScannerService : Service() {
    private lateinit var store: AccountStore
    private lateinit var api: ApiClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val screenHandling = AtomicBoolean(false)
    @Volatile private var screenAccountKey = ""
    private val lastTickets = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    private val handlingFlows = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private class LiveFlow(
        val rowNo: Int,
        val accountKey: String,
        @Volatile var decoder: FlvLiveDecoder? = null,
        @Volatile var job: kotlinx.coroutines.Job? = null
    )
    private val liveFlows = java.util.concurrent.ConcurrentHashMap<String, LiveFlow>()
    @Volatile private var lastScreenDecodeAt = 0L
    private val screenDecoding = AtomicBoolean(false)
    @Volatile private var screenFramesReceived = 0L
    @Volatile private var screenFramesDecoded = 0L
    @Volatile private var lastScreenStatsAt = 0L

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var screenReader: ImageReader? = null
    private var screenThread: HandlerThread? = null
    private var screenHandler: Handler? = null
    @Volatile private var captureWidth = 0
    @Volatile private var captureHeight = 0
    @Volatile private var captureDensity = 0
    private var overlayView: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var overlayOverrideText: String? = null
    @Volatile private var overlayOverrideColor: Int? = null

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        store = AccountStore(this)
        AppLogger.enabled = store.settings.logEnabled
        api = ApiClient(store)
        createNotificationChannel()
        AppLogger.log("ScannerService 创建")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SCREEN -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (resultCode == Activity.RESULT_OK && data != null) {
                    startScreen(
                        resultCode, data,
                        intent.getStringExtra(EXTRA_ACCOUNT_KEY).orEmpty()
                    )
                } else {
                    ScannerState.setFlow(ScannerState.SCREEN, status = "启动失败", running = false)
                    ScannerState.notify("屏幕扫码开启失败：未获得屏幕采集授权", "error")
                    notifyUser("屏幕采集授权失败", "未获得 MediaProjection 授权")
                    stopIfIdle()
                }
            }
            ACTION_START_LIVE -> {
                startLive(
                    rowId = intent.getStringExtra(EXTRA_ROW_ID).orEmpty(),
                    rowNo = intent.getIntExtra(EXTRA_ROW_NO, 0),
                    accountKey = intent.getStringExtra(EXTRA_ACCOUNT_KEY).orEmpty(),
                    input = intent.getStringExtra(EXTRA_LIVE_INPUT).orEmpty(),
                    platform = intent.getStringExtra(EXTRA_PLATFORM)
                )
            }
            ACTION_STOP_SCREEN -> {
                stopScreen(notifyDetail = true)
                stopIfIdle()
            }
            ACTION_STOP_LIVE -> {
                val rowId = intent.getStringExtra(EXTRA_ROW_ID).orEmpty()
                if (rowId.isBlank()) stopAllLive() else stopLive(rowId, notifyDetail = true)
                stopIfIdle()
            }
            ACTION_STOP_ALL -> {
                stopScreen(notifyDetail = false)
                stopAllLive()
                ScannerState.notify("已停止全部监视", "info")
                stopSelf()
            }
            else -> ensureForeground()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopScreenInternal()
        liveFlows.values.forEach { runCatching { it.decoder?.stop() }; it.job?.cancel() }
        liveFlows.clear()
        removeOverlay()
        releaseWakeLock()
        ScannerState.setFlow(ScannerState.SCREEN, running = false)
        scope.cancel()
        decodeExecutor.shutdownNow()
        AppLogger.log("ScannerService 销毁")
        super.onDestroy()
    }

    private fun startScreen(resultCode: Int, data: Intent, accountKey: String) {
        overlayOverrideText = null
        overlayOverrideColor = null
        if (ScannerState.screenScanning) {
            AppLogger.log("屏幕 已在监控中，忽略重复开启")
            return
        }
        screenAccountKey = accountKey
        clearDedup(ScannerState.SCREEN)
        screenFramesReceived = 0
        screenFramesDecoded = 0
        lastScreenStatsAt = 0
        screenDecoding.set(false)
        // Android 14+ 要求先以 mediaProjection 类型进入前台，再获取 projection。
        ScannerState.setFlow(ScannerState.SCREEN, status = "监控中", running = true)
        ensureForeground()
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mediaProjection = manager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("无法创建 MediaProjection")
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    AppLogger.log("MediaProjection 已停止")
                    stopScreen(notifyDetail = true)
                    stopIfIdle()
                }
            }, Handler(mainLooper))

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            val width = metrics.widthPixels.coerceAtLeast(320)
            val height = metrics.heightPixels.coerceAtLeast(320)
            val density = metrics.densityDpi.coerceAtLeast(120)
            val thread = HandlerThread("screen-image-reader").apply { start() }
            screenThread = thread
            screenHandler = Handler(thread.looper)
            captureWidth = width
            captureHeight = height
            captureDensity = density
            val reader = createScreenReader(width, height)
            screenReader = reader
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "MHYScannerCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                screenHandler
            )
            acquireWakeLock()
            showOverlay()
            ScannerState.setFlow(ScannerState.SCREEN, status = "监控中", running = true)
            ensureForeground()
            AppLogger.log("屏幕 开始监控 ${width}x$height dpi=$density")
            ScannerState.notify("开始屏幕扫码", "info")
        } catch (e: Exception) {
            AppLogger.log("屏幕 启动失败：${e.message}")
            stopScreenInternal()
            ScannerState.setFlow(ScannerState.SCREEN, status = "启动失败", running = false)
            ScannerState.notify("屏幕扫码开启失败：${e.message}", "error")
            notifyUser("启动屏幕监视失败", e.message.orEmpty())
            stopIfIdle()
        }
    }

    private fun createScreenReader(width: Int, height: Int): ImageReader {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ available ->
                val image = runCatching { available.acquireLatestImage() }.getOrNull()
                    ?: return@setOnImageAvailableListener
                screenFramesReceived++
                val now = System.currentTimeMillis()
                if (now - lastScreenStatsAt >= 5000) {
                    lastScreenStatsAt = now
                    AppLogger.log(
                        "屏幕监视帧统计 received=$screenFramesReceived decoded=$screenFramesDecoded " +
                            "size=${image.width}x${image.height}"
                    )
                    scope.launch { maybeResizeCapture() }
                }
                // 解码忙时直接丢弃旧帧，避免 ImageReader 的 3 个缓冲区被队列占满后不再送新帧。
                val intervalMs = store.settings.screenScanIntervalMs.coerceIn(10, 5000)
                if (now - lastScreenDecodeAt < intervalMs || screenHandling.get() ||
                    !screenDecoding.compareAndSet(false, true)
                ) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                lastScreenDecodeAt = now
                decodeExecutor.execute {
                    try {
                        screenFramesDecoded++
                        QrDecoder.decodeRgbaImage(image)?.let { qr ->
                            handleQr(qr, ScannerState.SCREEN, screenAccountKey, 0)
                        }
                    } catch (e: Exception) {
                        AppLogger.log("屏幕帧识别异常：${e.message}")
                    } finally {
                        image.close()
                        screenDecoding.set(false)
                    }
                }
        }, screenHandler)
        return reader
    }

    private fun maybeResizeCapture() {
        val display = virtualDisplay ?: return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(320)
        val height = metrics.heightPixels.coerceAtLeast(320)
        if (width == captureWidth && height == captureHeight) return
        AppLogger.log("屏幕方向/尺寸变化 ${captureWidth}x$captureHeight -> ${width}x$height，重建采集")
        val oldReader = screenReader
        val newReader = createScreenReader(width, height)
        screenReader = newReader
        captureWidth = width
        captureHeight = height
        runCatching {
            display.resize(width, height, captureDensity)
            display.setSurface(newReader.surface)
        }.onFailure {
            AppLogger.log("重建屏幕采集失败：${it.message}")
        }
        runCatching { oldReader?.close() }
    }

    private fun startLive(
        rowId: String,
        rowNo: Int,
        accountKey: String,
        input: String,
        platform: String?
    ) {
        if (rowId.isBlank()) return
        overlayOverrideText = null
        overlayOverrideColor = null
        if (input.isBlank() || LiveLink.detectPlatform(input) == null) {
            ScannerState.setFlow(rowId, status = "地址错误", running = false, rowNo = rowNo)
            ScannerState.notify("第${rowNo}行开启失败：地址无法识别，请粘贴抖音/B站直播间地址", "error")
            AppLogger.log("直播行$rowNo 地址无法识别，拦截开启")
            return
        }
        if (store.accounts.none { it.key == accountKey }) {
            ScannerState.setFlow(rowId, status = "未选账号", running = false, rowNo = rowNo)
            ScannerState.notify("第${rowNo}行开启失败：未选择账号", "error")
            AppLogger.log("直播行$rowNo 未选账号，拦截开启")
            return
        }
        if (liveFlows.containsKey(rowId)) {
            AppLogger.log("直播行$rowNo 已在监控中，忽略重复开启")
            return
        }
        clearDedup(rowId)
        val flow = LiveFlow(rowNo, accountKey)
        liveFlows[rowId] = flow
        ScannerState.setFlow(rowId, status = "监控中", running = true, rowNo = rowNo)
        ensureForeground()
        acquireWakeLock()
        showOverlay()
        updateOverlay()
        AppLogger.log("直播行$rowNo 开始监控 platform=${platform ?: LiveLink.detectPlatform(input)}")
        ScannerState.notify("开始直播监控（第${rowNo}行）", "info")
        flow.job = scope.launch {
            try {
                val target = api.resolveLive(input, platform)
                if (!liveFlows.containsKey(rowId)) return@launch
                AppLogger.log(
                    "直播行$rowNo 解析成功 ${if (target.platform == "bilibili") "B站" else "抖音"}" +
                        "直播间 ${target.roomId}"
                )
                val decoder = FlvLiveDecoder(
                    urls = target.urls,
                    platform = target.platform,
                    onQr = { qr -> handleQr(qr, rowId, accountKey, rowNo) },
                    onStatus = { message ->
                        AppLogger.log("直播行$rowNo $message")
                    },
                    onEnded = { error ->
                        scope.launch {
                            if (liveFlows.containsKey(rowId) && rowId !in handlingFlows) {
                                val detail = error?.let { "直播流已中断：$it" }
                                    ?: "直播流已结束或直播间未开播"
                                AppLogger.log("直播行$rowNo $detail")
                                stopLiveFlow(rowId, status = "拉流中断")
                                ScannerState.notify("第${rowNo}行直播监控失败：$detail", "error")
                                notifyUser("直播监视已停止", "第${rowNo}行：$detail")
                                stopIfIdle()
                            }
                        }
                    }
                )
                flow.decoder = decoder
                decoder.start()
            } catch (e: Exception) {
                if (liveFlows.containsKey(rowId)) {
                    AppLogger.log("直播行$rowNo 启动失败：${e.message}")
                    stopLiveFlow(rowId, status = "启动失败")
                    ScannerState.notify("第${rowNo}行直播监控失败：${e.message}", "error")
                    notifyUser("直播解析失败", "第${rowNo}行：${e.message.orEmpty()}")
                    stopIfIdle()
                }
            }
        }
    }

    private fun flowLabel(flowId: String, rowNo: Int): String =
        if (flowId == ScannerState.SCREEN) "屏幕扫码" else "第${rowNo}行"

    private fun logPrefix(flowId: String, rowNo: Int): String =
        if (flowId == ScannerState.SCREEN) "屏幕" else "直播行$rowNo"

    private fun failFlow(flowId: String, rowNo: Int, status: String, detail: String) {
        ScannerState.setFlow(flowId, status = status, running = false, rowNo = rowNo)
        ScannerState.notify("${flowLabel(flowId, rowNo)}扫码失败：$detail", "error")
        AppLogger.log("${logPrefix(flowId, rowNo)} 失败：$detail")
        setOverlayResult("✕ 扫码失败", Ui.danger)
        notifyUser("扫码失败", "${flowLabel(flowId, rowNo)}：$detail")
    }

    private fun handleQr(qr: GameQr, flowId: String, accountKey: String, rowNo: Int) {
        val now = System.currentTimeMillis()
        val last = lastTickets[flowId]
        if (last != null && last.first == qr.ticket && now - last.second < 30_000) return
        lastTickets[flowId] = qr.ticket to now
        if (!handlingFlows.add(flowId)) return
        if (flowId == ScannerState.SCREEN) screenHandling.set(true)
        val label = flowLabel(flowId, rowNo)
        val prefix = logPrefix(flowId, rowNo)
        AppLogger.log("$prefix 二维码识别成功 game=${qr.gameName} ticket=${qr.ticket}")
        // 只停自己这条流程，其他流程继续监控
        if (flowId == ScannerState.SCREEN) {
            stopScreenInternal()
            ScannerState.setFlow(flowId, status = "确认中", running = false)
        } else {
            liveFlows.remove(flowId)?.let {
                runCatching { it.decoder?.stop() }
                it.job?.cancel()
            }
            ScannerState.setFlow(flowId, status = "确认中", running = false, rowNo = rowNo)
        }
        showOverlay()
        setOverlayResult("◌ 识别成功，确认中…", Ui.warning)
        ensureForeground()

        // 先占用二维码，再做账号匹配/手动确认：确认再慢，ticket 也已经是我们的。
        scope.launch {
            try {
                val (occupied, occupyError) = runCatching { api.occupyQr(qr) }
                    .getOrElse { false to "二维码占用异常：${it.message}" }
                if (occupyError.isNotBlank()) {
                    failFlow(flowId, rowNo, "扫码失败",
                        occupyError.replace(Regex("^二维码占用失败：?"), ""))
                    return@launch
                }
                if (occupied) {
                    AppLogger.log("$prefix 二维码占用成功")
                    setOverlayResult("◌ 已占用，确认中…", Ui.warning)
                }
                val accounts = store.accounts
                val account: Account?
                if (flowId == ScannerState.SCREEN && accountKey.isBlank()) {
                    val defaultKey = store.settings.defaultAccounts[qr.gameName]
                    account = accounts.firstOrNull { it.key == defaultKey }
                    if (account == null) {
                        failFlow(flowId, rowNo, "未设默认", "未设置${qr.gameName}默认账号")
                        return@launch
                    }
                } else {
                    account = accounts.firstOrNull { it.key == accountKey }
                    if (account == null) {
                        failFlow(flowId, rowNo, "未选账号", "未选择账号")
                        return@launch
                    }
                }
                if (!Games.compatible(account, qr.gameId)) {
                    failFlow(flowId, rowNo, "扫码失败",
                        "类型不一致（扫到${qr.gameName}，账号为${account.type}）")
                    return@launch
                }
                AppLogger.log("$prefix 使用账号 ${account.name}（${account.type}）登录${qr.gameName}")
                if (!store.settings.autoLogin) {
                    ScannerState.setFlow(flowId, status = "确认中", running = false, rowNo = rowNo)
                    setOverlayResult("⚠ 等待确认登录", Ui.warning)
                    ScannerState.notify("${label}识别到${qr.gameName}二维码，等待确认", "warning")
                    openConfirm(account, qr, smsMode = false, flowId, rowNo)
                    return@launch
                }
                val result = api.confirm(account, qr, autoLogin = true)
                when {
                    result.success -> {
                        ScannerState.setFlow(flowId, status = "登录成功", running = false, rowNo = rowNo)
                        AppLogger.log("$prefix 登录成功 game=${qr.gameName} account=${account.name}")
                        setOverlayResult("✓ 登录成功", Ui.accent)
                        vibrate()
                        ScannerState.notify("登录成功（$label）：${qr.gameName} ${account.name}", "success")
                        toast("登录成功（$label）：${qr.gameName} ${account.name}")
                        notifyUser("登录成功", "$label：${qr.gameName} ${account.name}")
                    }
                    result.needSms -> {
                        runCatching { api.kuroSendScanSms(account) }
                        ScannerState.setFlow(flowId, status = "需验证码", running = false, rowNo = rowNo)
                        AppLogger.log("$prefix 需要短信验证码，已发送")
                        setOverlayResult("⚠ 需要短信验证码", Ui.warning)
                        ScannerState.notify("${label}需要短信验证码，已发送", "warning")
                        notifyUser("鸣潮需要短信验证码", "$label：验证码已发送，点击输入")
                        openConfirm(account, qr, smsMode = true, flowId, rowNo)
                    }
                    else -> failFlow(flowId, rowNo, "扫码失败", result.message)
                }
            } catch (e: Exception) {
                failFlow(flowId, rowNo, "扫码失败", e.message.orEmpty())
            } finally {
                handlingFlows.remove(flowId)
                if (flowId == ScannerState.SCREEN) screenHandling.set(false)
                finishFlow()
            }
        }
    }

    /** 一条流程结束：还有其他流程在跑就保留服务/悬浮窗，否则保留结果胶囊 3 秒后关闭 */
    private fun finishFlow() {
        if (ScannerState.scanning) {
            updateOverlay()
            ensureForeground()
            return
        }
        scope.launch {
            delay(3000)
            if (!ScannerState.scanning && handlingFlows.isEmpty()) {
                overlayOverrideText = null
                overlayOverrideColor = null
                removeOverlay()
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun setOverlayResult(text: String, color: Int) {
        overlayOverrideText = text
        overlayOverrideColor = color
        showOverlay()
        updateOverlay()
        AppLogger.log("悬浮胶囊状态：$text")
    }

    private fun openConfirm(
        account: Account, qr: GameQr, smsMode: Boolean, flowId: String, rowNo: Int
    ) {
        val intent = Intent(this, ConfirmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ConfirmActivity.EXTRA_ACCOUNT_KEY, account.key)
            putExtra(ConfirmActivity.EXTRA_GAME_ID, qr.gameId)
            putExtra(ConfirmActivity.EXTRA_GAME_NAME, qr.gameName)
            putExtra(ConfirmActivity.EXTRA_TICKET, qr.ticket)
            putExtra(ConfirmActivity.EXTRA_RAW_TEXT, qr.rawText)
            putExtra(ConfirmActivity.EXTRA_SMS_MODE, smsMode)
            putExtra(ConfirmActivity.EXTRA_FLOW_ID, flowId)
            putExtra(ConfirmActivity.EXTRA_ROW_NO, rowNo)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                AppLogger.log("${logPrefix(flowId, rowNo)} 打开确认页失败：${it.message}")
                notifyUser("等待确认登录", "点击通知打开确认页", confirmIntent = intent)
            }
    }

    private fun stopScreen(notifyDetail: Boolean) {
        val wasRunning = ScannerState.screenScanning
        stopScreenInternal()
        ScannerState.setFlow(ScannerState.SCREEN, status = "未开始", running = false)
        AppLogger.log("屏幕 停止监控")
        if (notifyDetail && wasRunning) ScannerState.notify("停止屏幕扫码", "info")
        afterStop()
    }

    private fun stopLive(rowId: String, notifyDetail: Boolean) {
        val flow = liveFlows[rowId]
        stopLiveFlow(rowId, status = "未开始")
        if (flow != null) {
            AppLogger.log("直播行${flow.rowNo} 停止监控")
            if (notifyDetail) {
                ScannerState.notify("停止直播监控（第${flow.rowNo}行）", "info")
            }
        }
        afterStop()
    }

    private fun stopAllLive() {
        liveFlows.keys.toList().forEach { stopLiveFlow(it, status = "未开始") }
        AppLogger.log("直播 停止全部行")
        afterStop()
    }

    private fun stopLiveFlow(rowId: String, status: String) {
        val flow = liveFlows.remove(rowId)
        runCatching { flow?.decoder?.stop() }
        flow?.job?.cancel()
        ScannerState.setFlow(
            rowId, status = status, running = false,
            rowNo = flow?.rowNo ?: ScannerState.flow(rowId).rowNo
        )
    }

    private fun afterStop() {
        if (!ScannerState.scanning) {
            removeOverlay()
            releaseWakeLock()
        } else {
            updateOverlay()
            ensureForeground()
        }
    }

    private fun stopScreenInternal() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { screenReader?.close() }
        screenReader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { screenThread?.quitSafely() }
        screenThread = null
    }

    private fun stopIfIdle() {
        if (!ScannerState.scanning && handlingFlows.isEmpty()) {
            removeOverlay()
            releaseWakeLock()
            stopSelf()
        }
    }

    private fun clearDedup(flowId: String) {
        lastTickets.remove(flowId)
    }

    private fun ensureForeground() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var type = 0
                if (ScannerState.screenScanning) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                if (ScannerState.liveScanning) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                }
                if (type == 0) {
                    type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                }
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            AppLogger.log("进入前台服务失败：${e.message}")
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScannerService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = when {
            ScannerState.screenScanning && ScannerState.liveScanning ->
                "屏幕 + 直播${ScannerState.runningLiveCount}行监视中"
            ScannerState.screenScanning -> "屏幕监视中"
            ScannerState.liveScanning -> "直播${ScannerState.runningLiveCount}行监视中"
            else -> "MHY 扫码器"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(title)
            .setContentText(
                listOf(ScannerState.status, ScannerState.liveLabel)
                    .filter { it.isNotBlank() }.joinToString(" · ")
            )
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    listOf(ScannerState.status, ScannerState.liveLabel)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                )
            )
            .setContentIntent(openIntent)
            .setOngoing(ScannerState.scanning)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止监视", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "扫码监视",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "屏幕与直播二维码监视状态"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                RESULT_CHANNEL_ID,
                "扫码结果",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "二维码识别与登录确认结果"
            }
        )
    }

    private fun notifyUser(
        title: String,
        message: String,
        openMain: Boolean = false,
        confirmIntent: Intent? = null
    ) {
        val intent = confirmIntent ?: Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            (System.currentTimeMillis() % 100000).toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify((System.currentTimeMillis() % 100000).toInt() + 1000, notification)
        }
        if (openMain) AppLogger.log("已通知用户打开主界面：$title")
    }

    private fun showOverlay() {
        if (overlayView != null || !Settings.canDrawOverlays(this)) return
        val view = TextView(this).apply {
            text = overlayText()
            textSize = 13f
            setTextColor(Ui.textColor)
            gravity = Gravity.CENTER
            background = Ui.rounded(Ui.accentDark, 28, this@ScannerService, Ui.accent)
            setPadding(Ui.dp(context, 14), Ui.dp(context, 10), Ui.dp(context, 14), Ui.dp(context, 10))
            elevation = Ui.dp(context, 8).toFloat()
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Ui.dp(this@ScannerService, 16)
            y = Ui.dp(this@ScannerService, 120)
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > Ui.dp(this, 8)) {
                        moved = true
                    }
                    params.x = startX + dx
                    params.y = startY + dy
                    runCatching { windowManager.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        startActivity(
                            Intent(this, OverlayMenuActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                            }
                        )
                    }
                    true
                }
                else -> false
            }
        }
        view.setOnLongClickListener {
            AppLogger.log("通过悬浮窗长按停止全部监视")
            stopScreen(notifyDetail = false)
            stopAllLive()
            ScannerState.notify("已停止全部监视", "info")
            stopSelf()
            true
        }
        runCatching {
            windowManager.addView(view, params)
            overlayView = view
            overlayParams = params
            updateOverlay()
            AppLogger.log("悬浮窗已显示")
        }.onFailure {
            AppLogger.log("显示悬浮窗失败：${it.message}")
        }
    }

    private fun overlayText(): String = overlayOverrideText ?: when {
        ScannerState.screenScanning && ScannerState.liveScanning ->
            "● 屏幕+直播${ScannerState.runningLiveCount}行"
        ScannerState.screenScanning -> "● 屏幕监视"
        ScannerState.liveScanning -> "● 直播${ScannerState.runningLiveCount}行"
        else -> "MHY 扫码器"
    }

    private fun updateOverlay() {
        overlayView?.post {
            val view = overlayView ?: return@post
            view.text = overlayText()
            val color = overlayOverrideColor ?: Ui.accent
            view.setTextColor(color)
            view.background = Ui.rounded(
                when (color) {
                    Ui.accent -> Ui.accentDark
                    Ui.warning -> android.graphics.Color.rgb(80, 58, 16)
                    Ui.danger -> android.graphics.Color.rgb(80, 28, 32)
                    else -> Ui.accentDark
                },
                28,
                this,
                color
            )
        }
    }

    private fun removeOverlay() {
        overlayView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        overlayView = null
        overlayParams = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "MHYScanner:Scanning"
        ).apply {
            setReferenceCounted(false)
            acquire(2 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun vibrate() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            }
            vibrator.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun toast(message: String) {
        scope.launch(Dispatchers.Main) {
            Toast.makeText(this@ScannerService, message, Toast.LENGTH_LONG).show()
        }
    }

    private val windowManager: WindowManager
        get() = getSystemService(WindowManager::class.java)

    companion object {
        const val ACTION_START_SCREEN = "com.braycep.mhyscanner.START_SCREEN"
        const val ACTION_START_LIVE = "com.braycep.mhyscanner.START_LIVE"
        const val ACTION_STOP_SCREEN = "com.braycep.mhyscanner.STOP_SCREEN"
        const val ACTION_STOP_LIVE = "com.braycep.mhyscanner.STOP_LIVE"
        const val ACTION_STOP_ALL = "com.braycep.mhyscanner.STOP_ALL"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_LIVE_INPUT = "live_input"
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_ROW_ID = "row_id"
        const val EXTRA_ROW_NO = "row_no"
        const val EXTRA_ACCOUNT_KEY = "account_key"
        private const val CHANNEL_ID = "scanner_service"
        private const val RESULT_CHANNEL_ID = "scanner_result"
        private const val NOTIFICATION_ID = 1001

        fun startLive(
            context: Context,
            rowId: String,
            rowNo: Int,
            accountKey: String,
            input: String,
            platform: String? = null
        ) {
            val intent = Intent(context, ScannerService::class.java).apply {
                action = ACTION_START_LIVE
                putExtra(EXTRA_ROW_ID, rowId)
                putExtra(EXTRA_ROW_NO, rowNo)
                putExtra(EXTRA_ACCOUNT_KEY, accountKey)
                putExtra(EXTRA_LIVE_INPUT, input)
                putExtra(EXTRA_PLATFORM, platform)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopLive(context: Context, rowId: String) {
            val intent = Intent(context, ScannerService::class.java).apply {
                action = ACTION_STOP_LIVE
                putExtra(EXTRA_ROW_ID, rowId)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context, action: String) {
            val intent = Intent(context, ScannerService::class.java).setAction(action)
            runCatching { context.startService(intent) }
        }
    }
}
