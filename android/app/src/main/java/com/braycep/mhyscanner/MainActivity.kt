package com.braycep.mhyscanner

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.braycep.mhyscanner.Ui.addSpace
import com.braycep.mhyscanner.Ui.toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: AccountStore
    private lateinit var api: ApiClient
    private lateinit var rootLayout: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var accountLayout: LinearLayout
    private lateinit var permissionLayout: LinearLayout
    private lateinit var logText: TextView
    private lateinit var liveInput: EditText
    private lateinit var screenButton: android.widget.Button
    private lateinit var liveButton: android.widget.Button
    private lateinit var douyinButton: android.widget.Button
    private lateinit var bilibiliButton: android.widget.Button
    private var platform = "douyin"
    private var pendingExportContent: String? = null
    private var qrPollJob: Job? = null

    private val stateListener: () -> Unit = {
        runOnUiThread { refreshDynamic() }
    }
    private val logListener: (String) -> Unit = {
        runOnUiThread { refreshLogs() }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLogger.log("通知权限结果 granted=$granted")
        refreshPermissions()
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val content = pendingExportContent
        pendingExportContent = null
        if (uri == null || content == null) return@registerForActivityResult
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(content.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("无法打开导出文件")
                }
                AppLogger.log("账号备份导出成功")
                toast("账号已导出，请妥善保管文件和密码")
            } catch (e: Exception) {
                AppLogger.log("导出失败：${e.message}")
                toast("导出失败：${e.message}")
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            try {
                val content = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size > 5 * 1024 * 1024) {
                            throw IllegalArgumentException("导入文件过大")
                        }
                        String(bytes, Charsets.UTF_8)
                    } ?: throw IllegalStateException("无法打开导入文件")
                }
                showImportOptions(content)
            } catch (e: Exception) {
                toast("读取导入文件失败：${e.message}")
                AppLogger.log("读取导入文件失败：${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        store = AccountStore(this)
        api = ApiClient(store)
        buildUi()
        ScannerState.addListener(stateListener)
        AppLogger.addListener(logListener)
        refreshAll()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::rootLayout.isInitialized) refreshAll()
    }

    override fun onDestroy() {
        ScannerState.removeListener(stateListener)
        AppLogger.removeListener(logListener)
        qrPollJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Ui.background)
            isFillViewport = true
        }
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 16), Ui.dp(context, 18), Ui.dp(context, 16), Ui.dp(context, 28))
        }
        scroll.addView(rootLayout)
        setContentView(scroll)

        rootLayout.addView(Ui.textView(this, "MHY 扫码器", 26f, Ui.textColor, true))
        rootLayout.addView(
            Ui.textView(
                this,
                "安卓版 · 悬浮窗识别屏幕 · 抖音/B站直播 · 与 PC 共享登录信息",
                13.5f,
                Ui.muted
            )
        )
        rootLayout.addSpace(this, 14)

        val statusCard = Ui.cardLayout(this)
        statusText = Ui.textView(this, "待机", 15f, Ui.accent, true)
        statusCard.addView(statusText)
        rootLayout.addView(statusCard)
        rootLayout.addSpace(this, 12)

        val accountCard = Ui.cardLayout(this, "账号")
        accountLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accountCard.addView(accountLayout)
        accountCard.addSpace(this, 12)
        val accountButtons = Ui.row(this)
        accountButtons.addView(
            Ui.button(this, "导入 / 导出", primary = true) { showTransferMenu() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        accountButtons.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 10), 1))
        accountButtons.addView(
            Ui.button(this, "添加账号") { showAddAccountMenu() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        accountCard.addView(accountButtons)
        accountCard.addSpace(this, 8)
        accountCard.addView(
            Ui.textView(
                this,
                "社区账号在一处登录后，另一处重新登录可能使旧登录失效。建议只在一端登录，再用加密备份共享到另一端。",
                12.5f,
                Ui.muted
            )
        )
        rootLayout.addView(accountCard)
        rootLayout.addSpace(this, 12)

        val permissionCard = Ui.cardLayout(this, "权限")
        permissionLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        permissionCard.addView(permissionLayout)
        rootLayout.addView(permissionCard)
        rootLayout.addSpace(this, 12)

        val scanCard = Ui.cardLayout(this, "扫码监视")
        screenButton = Ui.button(this, "监视屏幕", primary = true) { toggleScreen() }
        scanCard.addView(screenButton)
        scanCard.addSpace(this, 8)
        scanCard.addView(
            Ui.textView(
                this,
                "启动后切到游戏或直播 App，悬浮窗会显示监视状态；点击悬浮窗可停止。每次启动都需要系统屏幕采集授权。",
                12.5f,
                Ui.muted
            )
        )
        scanCard.addSpace(this, 16)
        val platformRow = Ui.row(this)
        douyinButton = Ui.button(this, "抖音直播", primary = true) {
            platform = "douyin"
            refreshDynamic()
        }
        bilibiliButton = Ui.button(this, "Bilibili 直播") {
            platform = "bilibili"
            refreshDynamic()
        }
        platformRow.addView(
            douyinButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        platformRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 10), 1))
        platformRow.addView(
            bilibiliButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        scanCard.addView(platformRow)
        scanCard.addSpace(this, 10)
        liveInput = Ui.editText(
            this,
            "粘贴抖音分享文本、直播链接或直播间 ID",
            multiline = true
        )
        scanCard.addView(liveInput)
        scanCard.addSpace(this, 10)
        liveButton = Ui.button(this, "监视直播间", primary = true) { toggleLive() }
        scanCard.addView(liveButton)
        scanCard.addSpace(this, 8)
        scanCard.addView(
            Ui.textView(
                this,
                "也可以在抖音/B站里点分享，选择“MHY 扫码器”，会自动解析并开始监视。",
                12.5f,
                Ui.muted
            )
        )
        rootLayout.addView(scanCard)
        rootLayout.addSpace(this, 12)

        rootLayout.addView(buildSettingsCard())
        rootLayout.addSpace(this, 12)

        val logCard = Ui.cardLayout(this, "日志")
        logText = Ui.textView(this, "", 11.5f, Ui.muted).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val logScroll = ScrollView(this).apply {
            background = Ui.rounded(Color.rgb(18, 18, 22), 10, context, Ui.cardStroke)
            setPadding(Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 10))
            addView(logText)
        }
        logCard.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 220))
        )
        rootLayout.addView(logCard)
    }

    private fun buildSettingsCard(): View {
        val card = Ui.cardLayout(this, "选项与安全设置")
        val settings = store.settings
        card.addView(
            Ui.switchRow(
                this,
                "自动确认",
                "识别到二维码后自动确认；关闭则弹窗询问",
                settings.autoLogin
            ) { value ->
                val current = store.settings
                current.autoLogin = value
                store.settings = current
                AppLogger.log("设置自动确认=$value")
            }
        )
        card.addSpace(this, 10)
        card.addView(
            Ui.switchRow(
                this,
                "成功后停止监视",
                "安卓版成功后停止服务，不强制关闭 App",
                settings.autoExit
            ) { value ->
                val current = store.settings
                current.autoExit = value
                store.settings = current
            }
        )
        card.addSpace(this, 10)
        card.addView(
            Ui.switchRow(
                this,
                "v6qbb 接口",
                "允许请求 api.v6qbb.cloud 获取崩坏3 B服 dispatch",
                settings.allowV6qbbDispatch
            ) { value ->
                val current = store.settings
                current.allowV6qbbDispatch = value
                store.settings = current
            }
        )
        card.addSpace(this, 12)
        card.addView(Ui.textView(this, "屏幕识别间隔（毫秒）", 15f, Ui.textColor, true))
        card.addSpace(this, 4)
        card.addView(
            Ui.textView(
                this,
                "两次屏幕识别之间的间隔，越小越快、耗电和发热越高；建议 100~500，范围 50~5000",
                12.5f,
                Ui.muted
            )
        )
        card.addSpace(this, 8)
        val intervalInput = Ui.editText(
            this,
            "例如 220",
            settings.screenScanIntervalMs.toString(),
            numeric = true
        )
        card.addView(intervalInput)
        card.addSpace(this, 8)
        card.addView(Ui.button(this, "保存识别间隔", primary = true) {
            val value = intervalInput.text.toString().trim().toLongOrNull()
            if (value == null || value !in 50..5000) {
                toast("请输入 50~5000 之间的毫秒数")
                return@button
            }
            val current = store.settings
            current.screenScanIntervalMs = value
            store.settings = current
            AppLogger.log("设置屏幕识别间隔=${value}ms")
            toast("屏幕识别间隔已设为 ${value}ms")
        })
        card.addSpace(this, 12)
        card.addView(Ui.button(this, "编辑抖音 Cookie / B服 dispatch") {
            showAdvancedSettings()
        })
        return card
    }

    private fun refreshAll() {
        refreshAccounts()
        refreshPermissions()
        refreshDynamic()
        refreshLogs()
    }

    private fun refreshDynamic() {
        if (!::statusText.isInitialized) return
        statusText.text = ScannerState.status
        statusText.setTextColor(if (ScannerState.scanning) Ui.accent else Ui.muted)
        screenButton.text = if (ScannerState.screenScanning) {
            "屏幕监视中，点击停止"
        } else {
            "监视屏幕"
        }
        liveButton.text = if (ScannerState.liveScanning) {
            "直播监视中，点击停止"
        } else {
            "监视直播间"
        }
        douyinButton.background = Ui.rounded(
            if (platform == "douyin") Ui.accent else Color.rgb(42, 42, 50),
            10,
            this,
            if (platform == "douyin") null else Ui.cardStroke
        )
        douyinButton.setTextColor(
            if (platform == "douyin") Color.rgb(8, 35, 27) else Ui.textColor
        )
        bilibiliButton.background = Ui.rounded(
            if (platform == "bilibili") Ui.accent else Color.rgb(42, 42, 50),
            10,
            this,
            if (platform == "bilibili") null else Ui.cardStroke
        )
        bilibiliButton.setTextColor(
            if (platform == "bilibili") Color.rgb(8, 35, 27) else Ui.textColor
        )
    }

    private fun refreshAccounts() {
        if (!::accountLayout.isInitialized) return
        accountLayout.removeAllViews()
        val accounts = store.accounts
        if (accounts.isEmpty()) {
            accountLayout.addView(
                Ui.textView(
                    this,
                    "还没有账号。推荐先在 PC 端导出加密备份，再在这里导入。",
                    14f,
                    Ui.muted
                )
            )
            return
        }
        accounts.forEachIndexed { index, account ->
            val selected = account.key == store.selectedKey
            val row = Ui.row(this).apply {
                background = Ui.rounded(
                    if (selected) Color.rgb(24, 54, 46) else Color.rgb(22, 22, 28),
                    10,
                    context,
                    if (selected) Ui.accent else Ui.cardStroke
                )
                setPadding(Ui.dp(context, 12), Ui.dp(context, 10), Ui.dp(context, 12), Ui.dp(context, 10))
                isClickable = true
                setOnClickListener {
                    store.selectedKey = account.key
                    AppLogger.log("选中账号 ${account.name}（${account.type}）")
                    refreshAccounts()
                }
                setOnLongClickListener {
                    showAccountMenu(account)
                    true
                }
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(
                Ui.textView(
                    this,
                    "${index + 1}. ${account.name.ifBlank { "未命名账号" }}",
                    15f,
                    Ui.textColor,
                    true
                )
            )
            texts.addView(
                Ui.textView(
                    this,
                    "${account.type} · UID ${account.uid}" +
                        if (account.note.isNotBlank()) " · ${account.note}" else "",
                    12.5f,
                    Ui.muted
                )
            )
            row.addView(
                texts,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (selected) {
                row.addView(Ui.textView(this, "默认", 12f, Ui.accent, true))
            }
            accountLayout.addView(row)
            if (index != accounts.lastIndex) accountLayout.addSpace(this, 8)
        }
        accountLayout.addSpace(this, 8)
        accountLayout.addView(
            Ui.textView(this, "点按设为默认；长按可改备注或删除。识别二维码时仍会按游戏类型自动匹配账号。", 12f, Ui.muted)
        )
    }

    private fun refreshPermissions() {
        if (!::permissionLayout.isInitialized) return
        permissionLayout.removeAllViews()
        val overlayGranted = Settings.canDrawOverlays(this)
        val notificationGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        val batteryGranted = getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)

        addPermissionRow(
            "悬浮窗",
            if (overlayGranted) "已允许，可在其他 App 上显示监视状态" else "未允许，监视时只能通过通知控制",
            overlayGranted,
            "去开启"
        ) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
        permissionLayout.addSpace(this, 10)
        addPermissionRow(
            "通知",
            if (notificationGranted) "已允许" else "未允许，前台服务和扫码结果可能不显示",
            notificationGranted,
            "申请"
        ) {
            if (Build.VERSION.SDK_INT >= 33) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLayout.addSpace(this, 10)
        addPermissionRow(
            "后台运行",
            if (batteryGranted) "已忽略电池优化" else "建议忽略电池优化，避免直播监视被系统杀掉",
            batteryGranted,
            "去设置"
        ) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            }.onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        permissionLayout.addSpace(this, 8)
        permissionLayout.addView(
            Ui.textView(
                this,
                "屏幕采集不设永久权限：每次点“监视屏幕”都会由系统弹窗授权，符合 Android 12+ 的 MediaProjection 规则。",
                12.5f,
                Ui.muted
            )
        )
    }

    private fun addPermissionRow(
        title: String,
        description: String,
        granted: Boolean,
        buttonText: String,
        onClick: () -> Unit
    ) {
        val row = Ui.row(this).apply {
            background = Ui.rounded(Color.rgb(22, 22, 28), 10, context, Ui.cardStroke)
            setPadding(Ui.dp(context, 12), Ui.dp(context, 10), Ui.dp(context, 8), Ui.dp(context, 10))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Ui.textView(this, title, 15f, Ui.textColor, true))
        texts.addView(
            Ui.textView(
                this,
                description,
                12.5f,
                if (granted) Ui.accent else Ui.warning
            )
        )
        row.addView(
            texts,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (!granted) {
            row.addView(Ui.button(this, buttonText) { onClick() })
        } else {
            row.addView(Ui.textView(this, "✓", 18f, Ui.accent, true))
        }
        permissionLayout.addView(row)
    }

    private fun refreshLogs() {
        if (!::logText.isInitialized) return
        logText.text = AppLogger.recentText().ifBlank { "暂无日志" }
    }

    private fun toggleScreen() {
        AppLogger.log("点击${if (ScannerState.screenScanning) "停止" else "开始"}屏幕监视")
        if (ScannerState.screenScanning) {
            ScannerService.stop(this, ScannerService.ACTION_STOP_SCREEN)
            return
        }
        if (store.accounts.isEmpty()) {
            toast("请先导入或添加账号")
            showTransferMenu()
            return
        }
        ensureNotificationPermission()
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("尚未开启悬浮窗")
                .setMessage("没有悬浮窗也能监视，但切到其他 App 后只能通过通知停止。建议先开启。")
                .setPositiveButton("去开启") { _, _ ->
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
                .setNeutralButton("继续监视") { _, _ ->
                    startActivity(Intent(this, CapturePermissionActivity::class.java))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        startActivity(Intent(this, CapturePermissionActivity::class.java))
    }

    private fun toggleLive() {
        AppLogger.log("点击${if (ScannerState.liveScanning) "停止" else "开始"}直播监视")
        if (ScannerState.liveScanning) {
            ScannerService.stop(this, ScannerService.ACTION_STOP_LIVE)
            return
        }
        val input = liveInput.text.toString().trim()
        if (input.isBlank()) {
            toast("请粘贴抖音分享文本、直播链接或直播间 ID")
            return
        }
        if (store.accounts.isEmpty()) {
            toast("请先导入或添加账号")
            showTransferMenu()
            return
        }
        ensureNotificationPermission()
        ScannerService.startLive(this, input, platform)
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun handleIncomingIntent(source: Intent?) {
        if (source == null) return
        val sharedText = when (source.action) {
            Intent.ACTION_SEND -> source.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> source.dataString
            else -> null
        } ?: return
        if (sharedText.isBlank()) return
        source.action = Intent.ACTION_MAIN
        AppLogger.log("收到分享内容：${sharedText.take(160)}")
        liveInput.setText(sharedText)
        platform = if (
            sharedText.contains("bilibili.com") || sharedText.contains("b23.tv")
        ) {
            "bilibili"
        } else {
            "douyin"
        }
        refreshDynamic()
        if (store.accounts.isEmpty()) {
            toast("已收到直播分享，请先导入账号后再开始监视")
            showTransferMenu()
        } else {
            ensureNotificationPermission()
            toast("正在解析直播分享并开始监视")
            ScannerService.startLive(this, sharedText, platform)
        }
    }

    private fun showTransferMenu() {
        AlertDialog.Builder(this)
            .setTitle("跨端导入 / 导出账号")
            .setItems(arrayOf("从 PC / 手机导入", "导出到 PC / 手机")) { _, which ->
                if (which == 0) {
                    importLauncher.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")
                    )
                } else {
                    showExportDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportDialog() {
        if (store.accounts.isEmpty()) {
            toast("没有可导出的账号")
            return
        }
        val layout = dialogLayout()
        layout.addView(
            Ui.textView(
                this,
                "导出文件使用密码加密（AES-256-GCM），可在 PC 版或另一台安卓设备直接导入。",
                13.5f,
                Ui.muted
            )
        )
        layout.addSpace(this, 12)
        val password = Ui.editText(this, "设置导出密码（至少 8 位）", password = true)
        val password2 = Ui.editText(this, "再次输入导出密码", password = true)
        layout.addView(password)
        layout.addSpace(this, 10)
        layout.addView(password2)
        AlertDialog.Builder(this)
            .setTitle("导出加密备份")
            .setView(layout)
            .setPositiveButton("选择保存位置") { _, _ ->
                val first = password.text.toString()
                val second = password2.text.toString()
                if (first.length < 8) {
                    toast("导出密码至少需要 8 个字符")
                    return@setPositiveButton
                }
                if (first != second) {
                    toast("两次输入的导出密码不一致")
                    return@setPositiveButton
                }
                scope.launch {
                    try {
                        pendingExportContent = withContext(Dispatchers.Default) {
                            BackupCrypto.encrypt(store.exportPayload(), first)
                        }
                        val date = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
                        exportLauncher.launch("mhy-scanner-accounts-$date.mhyscanner")
                    } catch (e: Exception) {
                        toast("导出失败：${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showImportOptions(content: String) {
        val layout = dialogLayout()
        layout.addView(
            Ui.textView(
                this,
                "支持 .mhyscanner 加密备份，也支持旧版 PC Config/userinfo.json。DPAPI 加密的 PC 配置需先在 PC 端导出。",
                13.5f,
                Ui.muted
            )
        )
        layout.addSpace(this, 12)
        val password = Ui.editText(this, "备份密码（旧版明文配置可留空）", password = true)
        layout.addView(password)
        layout.addSpace(this, 8)
        val replace = CheckBox(this).apply {
            text = "替换现有账号"
            setTextColor(Ui.textColor)
        }
        val importSettings = CheckBox(this).apply {
            text = "同时导入设置"
            isChecked = true
            setTextColor(Ui.textColor)
        }
        layout.addView(replace)
        layout.addView(importSettings)
        layout.addView(
            Ui.textView(
                this,
                "默认合并：同类型、同 UID 的账号更新令牌，其他账号保留。",
                12.5f,
                Ui.muted
            )
        )
        AlertDialog.Builder(this)
            .setTitle("导入账号")
            .setView(layout)
            .setPositiveButton("开始导入") { _, _ ->
                scope.launch {
                    try {
                        val payload = withContext(Dispatchers.Default) {
                            BackupCrypto.parseImport(content, password.text.toString())
                        }
                        val (added, updated) = store.importPayload(
                            payload,
                            replace.isChecked,
                            importSettings.isChecked
                        )
                        AppLogger.log("导入账号完成 added=$added updated=$updated")
                        toast("导入完成：新增 $added 个，更新 $updated 个")
                        rebuildSettingsAndRefresh()
                    } catch (e: Exception) {
                        AppLogger.log("导入失败：${e.message}")
                        toast("导入失败：${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun rebuildSettingsAndRefresh() {
        // 设置卡片的开关状态在构建时读取；导入设置后重建整个界面最可靠。
        val currentLive = liveInput.text.toString()
        buildUi()
        liveInput.setText(currentLive)
        refreshAll()
    }

    private fun showAddAccountMenu() {
        AlertDialog.Builder(this)
            .setTitle("添加账号")
            .setMessage("注意：在安卓端重新登录社区账号，可能使 PC 端旧登录失效。共享登录信息请优先使用导入。")
            .setItems(
                arrayOf(
                    "米游社扫码登录",
                    "Cookie 登录（官服）",
                    "Bilibili 崩坏3",
                    "鸣潮（库街区短信）"
                )
            ) { _, which ->
                when (which) {
                    0 -> showMihoyoQrLogin()
                    1 -> showCookieLogin()
                    2 -> showBiliLogin()
                    3 -> showKuroLogin()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMihoyoQrLogin() {
        val layout = dialogLayout()
        val image = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(Ui.dp(context, 12), Ui.dp(context, 12), Ui.dp(context, 12), Ui.dp(context, 12))
        }
        val status = Ui.textView(this, "正在生成二维码…", 14f, Ui.muted).apply {
            gravity = Gravity.CENTER
        }
        layout.addView(
            image,
            LinearLayout.LayoutParams(Ui.dp(this, 260), Ui.dp(this, 260)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )
        layout.addSpace(this, 10)
        layout.addView(status)
        val dialog = AlertDialog.Builder(this)
            .setTitle("米游社扫码登录")
            .setView(layout)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener { qrPollJob?.cancel() }
        dialog.show()
        scope.launch {
            try {
                val (ticket, url) = api.createMihoyoQrLogin()
                if (ticket.isBlank() || url.isBlank()) {
                    throw IllegalStateException("创建二维码失败")
                }
                image.setImageBitmap(createQrBitmap(url, 720))
                status.text = "打开米游社 App，扫一扫登录"
                qrPollJob = launch {
                    while (isActive && dialog.isShowing) {
                        delay(1000)
                        val account = runCatching { api.pollMihoyoQrLogin(ticket) }.getOrNull()
                        if (account != null) {
                            store.upsert(account)
                            AppLogger.log("米游社扫码添加账号 ${account.name}")
                            toast("添加成功")
                            dialog.dismiss()
                            refreshAccounts()
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                status.text = "生成二维码失败：${e.message}"
                AppLogger.log("米游社二维码登录失败：${e.message}")
            }
        }
    }

    private fun showCookieLogin() {
        val layout = dialogLayout()
        val input = Ui.editText(
            this,
            "粘贴包含 stoken / mid / stuid 的 Cookie",
            multiline = true
        )
        layout.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Cookie 登录")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                scope.launch {
                    try {
                        val account = api.accountFromCookie(input.text.toString())
                        store.upsert(account)
                        toast("添加成功")
                        refreshAccounts()
                    } catch (e: Exception) {
                        toast("Cookie 登录失败：${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showBiliLogin() {
        val layout = dialogLayout()
        val user = Ui.editText(this, "B站账号")
        val password = Ui.editText(this, "B站密码（RSA 加密传输）", password = true)
        layout.addView(user)
        layout.addSpace(this, 10)
        layout.addView(password)
        AlertDialog.Builder(this)
            .setTitle("Bilibili 崩坏3")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                doBiliLogin(user.text.toString(), password.text.toString(), null)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doBiliLogin(
        user: String,
        password: String,
        geetest: Triple<String, String, String>?
    ) {
        scope.launch {
            try {
                val result = api.biliLogin(user, password, geetest)
                when {
                    result.code == 0 && result.account != null -> {
                        store.upsert(result.account)
                        toast("添加成功")
                        refreshAccounts()
                    }
                    result.code == 200000 -> {
                        val (gtUser, gt, challenge) = api.biliCaptcha()
                        GeetestDialog.showV3(
                            this@MainActivity,
                            gt,
                            challenge,
                            onSuccess = { validate ->
                                doBiliLogin(
                                    user,
                                    password,
                                    Triple(
                                        gtUser,
                                        validate.optString("geetest_challenge"),
                                        validate.optString("geetest_validate")
                                    )
                                )
                            },
                            onError = { toast(it) }
                        )
                    }
                    else -> toast(result.message.ifBlank { "B服登录失败 code=${result.code}" })
                }
            } catch (e: Exception) {
                toast("B服登录失败：${e.message}")
                AppLogger.log("B服登录失败：${e.message}")
            }
        }
    }

    private fun showKuroLogin() {
        val layout = dialogLayout()
        val phone = Ui.editText(this, "库街区手机号", numeric = true)
        val code = Ui.editText(this, "收到的验证码", numeric = true)
        layout.addView(phone)
        layout.addSpace(this, 10)
        layout.addView(
            Ui.button(this, "发送验证码") {
                val number = phone.text.toString().trim()
                if (number.length != 11) {
                    toast("请输入 11 位手机号")
                    return@button
                }
                GeetestDialog.showV4(
                    this,
                    "3f7e2d848ce0cb7e7d019d621e556ce2",
                    onSuccess = { validate ->
                        scope.launch {
                            try {
                                api.kuroSendSms(number, validate.toString())
                                toast("验证码已发送")
                            } catch (e: Exception) {
                                toast("发送失败：${e.message}")
                            }
                        }
                    },
                    onError = { toast(it) }
                )
            }
        )
        layout.addSpace(this, 10)
        layout.addView(code)
        AlertDialog.Builder(this)
            .setTitle("鸣潮（库街区）")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                scope.launch {
                    try {
                        val account = api.kuroLogin(
                            phone.text.toString().trim(),
                            code.text.toString().trim()
                        )
                        store.upsert(account)
                        toast("添加成功")
                        refreshAccounts()
                    } catch (e: Exception) {
                        toast("鸣潮登录失败：${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAccountMenu(account: Account) {
        AlertDialog.Builder(this)
            .setTitle("${account.name}（${account.type}）")
            .setItems(arrayOf("设为默认", "修改备注", "删除账号")) { _, which ->
                when (which) {
                    0 -> {
                        store.selectedKey = account.key
                        refreshAccounts()
                    }
                    1 -> showEditNote(account)
                    2 -> {
                        AlertDialog.Builder(this)
                            .setTitle("删除账号")
                            .setMessage("确定删除 ${account.name} 吗？")
                            .setPositiveButton("删除") { _, _ ->
                                store.delete(account)
                                AppLogger.log("删除账号 ${account.name}（${account.type}）")
                                refreshAccounts()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditNote(account: Account) {
        val layout = dialogLayout()
        val input = Ui.editText(this, "备注", account.note)
        layout.addView(input)
        AlertDialog.Builder(this)
            .setTitle("修改备注")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val accounts = store.accounts.map {
                    if (it.key == account.key) it.copy(note = input.text.toString()) else it
                }
                store.accounts = accounts
                refreshAccounts()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAdvancedSettings() {
        val settings = store.settings
        val layout = dialogLayout()
        layout.addView(Ui.textView(this, "抖音 Cookie（可选）", 14f, Ui.textColor, true))
        layout.addSpace(this, 6)
        val cookie = Ui.editText(
            this,
            "抖音监视被风控时填写 live.douyin.com Cookie",
            settings.douyinCookie,
            password = true,
            multiline = true
        )
        layout.addView(cookie)
        layout.addSpace(this, 14)
        layout.addView(Ui.textView(this, "B服 dispatch（可选）", 14f, Ui.textColor, true))
        layout.addSpace(this, 6)
        val dispatch = Ui.editText(
            this,
            "自备 dispatch；填写后不会请求 v6qbb",
            settings.bh3Dispatch,
            multiline = true
        )
        layout.addView(dispatch)
        AlertDialog.Builder(this)
            .setTitle("高级设置")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("保存") { _, _ ->
                val current = store.settings
                current.douyinCookie = cookie.text.toString().trim()
                current.bh3Dispatch = dispatch.text.toString().trim()
                store.settings = current
                toast("设置已保存")
                AppLogger.log("高级设置已保存")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun dialogLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Ui.dp(context, 20), Ui.dp(context, 12), Ui.dp(context, 20), Ui.dp(context, 4))
    }

    private fun createQrBitmap(content: String, size: Int): Bitmap {
        val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (y in 0 until size) {
            for (x in 0 until size) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bitmap
    }
}
