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
    private val handlingQr = AtomicBoolean(false)
    @Volatile private var lastTicket = ""
    @Volatile private var lastTicketAt = 0L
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
    private var liveDecoder: FlvLiveDecoder? = null
    private var overlayView: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var overlayOverrideText: String? = null
    @Volatile private var overlayOverrideColor: Int? = null

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        store = AccountStore(this)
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
                    startScreen(resultCode, data)
                } else {
                    notifyUser("屏幕采集授权失败", "未获得 MediaProjection 授权")
                    updateState(status = "屏幕采集授权失败")
                    stopIfIdle()
                }
            }
            ACTION_START_LIVE -> {
                val input = intent.getStringExtra(EXTRA_LIVE_INPUT).orEmpty()
                val platform = intent.getStringExtra(EXTRA_PLATFORM)
                startLive(input, platform)
            }
            ACTION_STOP_SCREEN -> {
                stopScreen("已停止屏幕监视")
                stopIfIdle()
            }
            ACTION_STOP_LIVE -> {
                stopLive("已停止直播监视")
                stopIfIdle()
            }
            ACTION_STOP_ALL -> {
                stopScreen("已停止全部监视")
                stopLive("已停止全部监视")
                stopSelf()
            }
            else -> {
                ensureForeground()
                updateState(status = "监视服务已启动")
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopScreenInternal()
        stopLiveInternal()
        removeOverlay()
        releaseWakeLock()
        ScannerState.update(screen = false, live = false, newStatus = "待机", newLiveLabel = "")
        scope.cancel()
        decodeExecutor.shutdownNow()
        AppLogger.log("ScannerService 销毁")
        super.onDestroy()
    }

    private fun startScreen(resultCode: Int, data: Intent) {
        overlayOverrideText = null
        overlayOverrideColor = null
        if (ScannerState.screenScanning) {
            updateState(status = "屏幕监视已在运行")
            return
        }
        clearDedup()
        screenFramesReceived = 0
        screenFramesDecoded = 0
        lastScreenStatsAt = 0
        screenDecoding.set(false)
        // Android 14+ 要求先以 mediaProjection 类型进入前台，再获取 projection。
        ScannerState.update(screen = true, newStatus = "正在启动屏幕监视…")
        ensureForeground()
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mediaProjection = manager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("无法创建 MediaProjection")
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    AppLogger.log("MediaProjection 已停止")
                    stopScreen("屏幕采集已停止")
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
            updateState(screen = true, status = "正在监视屏幕，等待游戏二维码出现…")
            ensureForeground()
            AppLogger.log("屏幕监视启动 ${width}x$height dpi=$density")
        } catch (e: Exception) {
            AppLogger.log("启动屏幕监视失败：${e.message}")
            stopScreenInternal()
            updateState(screen = false, status = "启动屏幕监视失败：${e.message}")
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
                    updateState(status = "正在监视屏幕，已接收 $screenFramesReceived 帧…")
                    scope.launch { maybeResizeCapture() }
                }
                // 解码忙时直接丢弃旧帧，避免 ImageReader 的 3 个缓冲区被队列占满后不再送新帧。
                val intervalMs = store.settings.screenScanIntervalMs.coerceIn(50, 5000)
                if (now - lastScreenDecodeAt < intervalMs || handlingQr.get() ||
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
                            handleQr(qr, "屏幕")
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

    private fun startLive(input: String, platform: String?) {
        overlayOverrideText = null
        overlayOverrideColor = null
        if (input.isBlank()) {
            notifyUser("直播监视失败", "直播链接为空")
            return
        }
        clearDedup()
        stopLiveInternal()
        ScannerState.update(
            live = true,
            newStatus = "正在解析直播分享链接…",
            newLiveLabel = input.take(80)
        )
        ensureForeground()
        acquireWakeLock()
        showOverlay()
        scope.launch {
            try {
                val target = api.resolveLive(input, platform)
                if (!ScannerState.liveScanning) return@launch
                val label = "${if (target.platform == "bilibili") "B站" else "抖音"}直播间 ${target.roomId}"
                updateState(live = true, status = "正在连接$label…", liveLabel = label)
                ensureForeground()
                val decoder = FlvLiveDecoder(
                    urls = target.urls,
                    platform = target.platform,
                    onQr = { qr -> handleQr(qr, "直播") },
                    onStatus = { message ->
                        scope.launch {
                            if (ScannerState.liveScanning) {
                                updateState(live = true, status = message)
                                ensureForeground()
                            }
                        }
                    },
                    onEnded = { error ->
                        scope.launch {
                            if (ScannerState.liveScanning && !handlingQr.get()) {
                                val message = error?.let { "直播流已中断：$it" }
                                    ?: "直播流已结束或直播间未开播"
                                AppLogger.log(message)
                                stopLive(message)
                                notifyUser("直播监视已停止", message)
                                stopIfIdle()
                            }
                        }
                    }
                )
                liveDecoder = decoder
                decoder.start()
            } catch (e: Exception) {
                AppLogger.log("启动直播监视失败：${e.message}")
                stopLive("直播解析失败：${e.message}")
                notifyUser("直播解析失败", e.message.orEmpty())
                stopIfIdle()
            }
        }
    }

    private fun handleQr(qr: GameQr, source: String) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (qr.ticket == lastTicket && now - lastTicketAt < 30_000) return
            lastTicket = qr.ticket
            lastTicketAt = now
        }
        if (!handlingQr.compareAndSet(false, true)) return
        AppLogger.log("$source 二维码识别成功 game=${qr.gameName} ticket=${qr.ticket}")
        // 与 PC 一致：任一监视命中后停止两边，避免重复确认。
        stopScreenInternal()
        stopLiveInternal()
        ScannerState.update(
            screen = false,
            live = false,
            newStatus = "识别到${qr.gameName}二维码，正在处理…",
            newLiveLabel = ""
        )
        releaseWakeLock()
        showOverlay()
        setOverlayResult("◌ 识别成功，确认中…", Ui.warning)
        ensureForeground()

        // 先占用二维码，再做账号匹配/手动确认：确认再慢，ticket 也已经是我们的。
        scope.launch {
            val (occupied, occupyError) = runCatching { api.occupyQr(qr) }
                .getOrElse { false to "二维码占用异常：${it.message}" }
            if (occupyError.isNotBlank()) {
                updateState(status = occupyError)
                setOverlayResult("✕ 占用失败", Ui.danger)
                notifyUser("二维码占用失败", occupyError)
                handlingQr.set(false)
                finishWithOverlayDelay()
                return@launch
            }
            if (occupied) {
                setOverlayResult("◌ 已占用，确认中…", Ui.warning)
            }
            val account = QrParser.accountForGame(
                store.accounts,
                store.selectedKey,
                qr.gameId
            )
            if (account == null) {
                handlingQr.set(false)
                val message = "识别到${qr.gameName}二维码，但没有对应账号，请先导入或添加"
                updateState(status = message)
                setOverlayResult("✕ 没有对应账号", Ui.danger)
                notifyUser("没有对应账号", message, openMain = true)
                finishWithOverlayDelay()
                return@launch
            }
            AppLogger.log("自动匹配账号 ${account.name}（${account.type}）登录${qr.gameName}")
            if (!store.settings.autoLogin) {
                handlingQr.set(false)
                updateState(status = "等待确认登录${qr.gameName}")
                setOverlayResult("⚠ 等待确认登录", Ui.warning)
                openConfirm(account, qr, smsMode = false)
                finishWithOverlayDelay()
                return@launch
            }
            try {
                val result = api.confirm(account, qr, autoLogin = true)
                when {
                    result.success -> {
                        val message = "${qr.gameName}扫码成功"
                        updateState(status = message)
                        setOverlayResult("✓ 扫码成功", Ui.accent)
                        vibrate()
                        toast(message)
                        notifyUser(message, "账号：${account.name}")
                    }
                    result.needSms -> {
                        runCatching { api.kuroSendScanSms(account) }
                        updateState(status = "鸣潮需要短信验证码")
                        setOverlayResult("⚠ 需要短信验证码", Ui.warning)
                        notifyUser("鸣潮需要短信验证码", "验证码已发送，点击输入")
                        openConfirm(account, qr, smsMode = true)
                    }
                    else -> {
                        val message = "${qr.gameName}扫码确认失败：${result.message}"
                        updateState(status = message)
                        setOverlayResult("✕ 扫码失败", Ui.danger)
                        notifyUser("扫码确认失败", message)
                    }
                }
            } catch (e: Exception) {
                val message = "扫码确认异常：${e.message}"
                AppLogger.log(message)
                updateState(status = message)
                setOverlayResult("✕ 扫码失败", Ui.danger)
                notifyUser("扫码确认异常", e.message.orEmpty())
            } finally {
                handlingQr.set(false)
                finishWithOverlayDelay()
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

    private fun finishWithOverlayDelay() {
        // 监视已经停止；保留结果胶囊 3 秒再关闭服务和悬浮窗。
        scope.launch {
            delay(3000)
            overlayOverrideText = null
            overlayOverrideColor = null
            removeOverlay()
            releaseWakeLock()
            stopSelf()
        }
    }

    private fun openConfirm(account: Account, qr: GameQr, smsMode: Boolean) {
        val intent = Intent(this, ConfirmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ConfirmActivity.EXTRA_ACCOUNT_KEY, account.key)
            putExtra(ConfirmActivity.EXTRA_GAME_ID, qr.gameId)
            putExtra(ConfirmActivity.EXTRA_GAME_NAME, qr.gameName)
            putExtra(ConfirmActivity.EXTRA_TICKET, qr.ticket)
            putExtra(ConfirmActivity.EXTRA_RAW_TEXT, qr.rawText)
            putExtra(ConfirmActivity.EXTRA_SMS_MODE, smsMode)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                AppLogger.log("打开确认页失败：${it.message}")
                notifyUser("等待确认登录", "点击通知打开确认页", confirmIntent = intent)
            }
    }

    private fun stopScreen(status: String) {
        stopScreenInternal()
        updateState(screen = false, status = status)
        if (!ScannerState.liveScanning) {
            removeOverlay()
            releaseWakeLock()
        } else {
            updateOverlay()
            ensureForeground()
        }
        AppLogger.log(status)
    }

    private fun stopLive(status: String) {
        stopLiveInternal()
        updateState(live = false, status = status, liveLabel = "")
        if (!ScannerState.screenScanning) {
            removeOverlay()
            releaseWakeLock()
        } else {
            updateOverlay()
            ensureForeground()
        }
        AppLogger.log(status)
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

    private fun stopLiveInternal() {
        runCatching { liveDecoder?.stop() }
        liveDecoder = null
    }

    private fun stopIfIdle() {
        if (!ScannerState.scanning && !handlingQr.get()) {
            removeOverlay()
            releaseWakeLock()
            stopSelf()
        }
    }

    private fun clearDedup() {
        synchronized(this) {
            lastTicket = ""
            lastTicketAt = 0
        }
    }

    private fun updateState(
        screen: Boolean = ScannerState.screenScanning,
        live: Boolean = ScannerState.liveScanning,
        status: String = ScannerState.status,
        liveLabel: String = ScannerState.liveLabel
    ) {
        ScannerState.update(screen, live, status, liveLabel)
        updateOverlay()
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
            ScannerState.screenScanning && ScannerState.liveScanning -> "屏幕 + 直播监视中"
            ScannerState.screenScanning -> "屏幕监视中"
            ScannerState.liveScanning -> "直播监视中"
            else -> "MHY 扫码器"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(title)
            .setContentText(ScannerState.status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(ScannerState.status))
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
            stopScreen("已通过悬浮窗停止全部监视")
            stopLive("已通过悬浮窗停止全部监视")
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
        ScannerState.screenScanning && ScannerState.liveScanning -> "● 屏幕+直播"
        ScannerState.screenScanning -> "● 屏幕监视"
        ScannerState.liveScanning -> "● 直播监视"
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
        private const val CHANNEL_ID = "scanner_service"
        private const val RESULT_CHANNEL_ID = "scanner_result"
        private const val NOTIFICATION_ID = 1001

        fun startLive(context: Context, input: String, platform: String? = null) {
            val intent = Intent(context, ScannerService::class.java).apply {
                action = ACTION_START_LIVE
                putExtra(EXTRA_LIVE_INPUT, input)
                putExtra(EXTRA_PLATFORM, platform)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context, action: String) {
            val intent = Intent(context, ScannerService::class.java).setAction(action)
            runCatching { context.startService(intent) }
        }
    }
}
