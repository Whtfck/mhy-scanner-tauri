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
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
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
    private enum class Page { MAIN, ACCT, GENERAL, DOUYIN, BILI, LOG }

    private data class RowUi(val id: String, var url: String, var accountKey: String)

    private class RowViews(
        val status: TextView,
        val button: Button,
        val platform: TextView,
        val type: TextView,
        val accountButton: Button
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: AccountStore
    private lateinit var api: ApiClient
    private var page = Page.MAIN
    private var settingsExpanded = true
    private lateinit var pageLayout: LinearLayout
    private lateinit var drawerLayout: LinearLayout
    private lateinit var scrim: View
    private lateinit var noticeLayout: LinearLayout
    private var logText: TextView? = null
    private var permissionLayout: LinearLayout? = null
    private var screenStatusView: TextView? = null
    private var screenButton: Button? = null
    private var screenAccountButton: Button? = null
    private val rows = mutableListOf<RowUi>()
    private var rowSeq = 0
    private var deleteMode = false
    private val checkedRows = mutableSetOf<String>()
    private val rowViews = mutableMapOf<String, RowViews>()
    private var pendingExportContent: String? = null
    private var qrPollJob: Job? = null

    private val stateListener: () -> Unit = { runOnUiThread { refreshDynamic() } }
    private val logListener: (String) -> Unit = { runOnUiThread { refreshLogs() } }
    private val noticeListener: (ScannerState.Notice) -> Unit = { notice ->
        runOnUiThread { showNotice(notice.text, notice.type) }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLogger.log("通知权限结果 granted=$granted")
        if (page == Page.GENERAL) renderPage()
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
                showNotice("账号已导出，请妥善保管文件和密码", "success")
            } catch (e: Exception) {
                AppLogger.log("导出失败：${e.message}")
                showNotice("导出失败：${e.message}", "error")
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
                showNotice("读取导入文件失败：${e.message}", "error")
                AppLogger.log("读取导入文件失败：${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        store = AccountStore(this)
        AppLogger.enabled = store.settings.logEnabled
        api = ApiClient(store)
        loadRows()
        buildUi()
        ScannerState.addListener(stateListener)
        ScannerState.addNoticeListener(noticeListener)
        AppLogger.addListener(logListener)
        renderPage()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (::pageLayout.isInitialized) refreshDynamic()
    }

    override fun onDestroy() {
        ScannerState.removeListener(stateListener)
        ScannerState.removeNoticeListener(noticeListener)
        AppLogger.removeListener(logListener)
        qrPollJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- 基础 ----------
    private fun loadRows() {
        rows.clear()
        val saved = store.settings.liveRows
        if (saved.isEmpty()) {
            rows += RowUi("row-${++rowSeq}", "", "")
        } else {
            saved.forEach { rows += RowUi("row-${++rowSeq}", it.url, it.accountKey) }
        }
    }

    private fun persistRows() {
        val settings = store.settings
        settings.liveRows = rows.map { LiveRowCfg(it.url, it.accountKey) }.toMutableList()
        store.settings = settings
    }

    private fun updateSettings(block: (AppSettings) -> Unit) {
        val settings = store.settings
        block(settings)
        store.settings = settings
    }

    private fun accountByKey(key: String): Account? =
        store.accounts.firstOrNull { it.key == key }

    private fun accountLabel(account: Account?): String =
        if (account == null) "不选" else "${account.type} · ${account.name.ifBlank { account.uid }}"

    private fun ellipsize(view: TextView) {
        view.isSingleLine = true
        view.ellipsize = TextUtils.TruncateAt.END
    }

    private fun statusColor(status: String): Int = when (status) {
        "监控中", "确认中", "需验证码" -> Ui.warning
        "登录成功" -> Ui.accent
        "未开始" -> Ui.muted
        else -> Ui.danger
    }

    /** 顶部中间通知：3 秒消失，多条堆叠，上条消失下条上移 */
    private fun showNotice(text: String, type: String = "info") {
        if (!::noticeLayout.isInitialized) {
            toast(text)
            return
        }
        AppLogger.log("通知: $text")
        val color = when (type) {
            "success" -> Ui.accent
            "error" -> Ui.danger
            "warning" -> Ui.warning
            else -> Ui.textColor
        }
        val view = Ui.textView(this, text, 13.5f, Ui.textColor).apply {
            background = Ui.rounded(Color.rgb(34, 34, 42), 10, context, color)
            setPadding(Ui.dp(context, 14), Ui.dp(context, 9), Ui.dp(context, 14), Ui.dp(context, 9))
            gravity = Gravity.CENTER
            elevation = Ui.dp(context, 6).toFloat()
            setOnLongClickListener {
                toast(text)
                true
            }
        }
        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = Ui.dp(this@MainActivity, 8)
            leftMargin = Ui.dp(this@MainActivity, 24)
            rightMargin = Ui.dp(this@MainActivity, 24)
        }
        noticeLayout.addView(view, params)
        view.postDelayed({
            noticeLayout.removeView(view)
        }, 3000)
    }

    // ---------- 框架：顶栏 + 抽屉 + 页面 ----------
    private fun buildUi() {
        val frame = FrameLayout(this).apply { setBackgroundColor(Ui.background) }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 16), Ui.dp(context, 14), Ui.dp(context, 16), Ui.dp(context, 28))
        }
        root.addView(buildTopBar())
        root.addSpace(this, 12)
        pageLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(pageLayout)
        scroll.addView(root)
        frame.addView(scroll)

        scrim = View(this).apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { setDrawer(false) }
        }
        frame.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        drawerLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(24, 24, 30))
            setPadding(Ui.dp(context, 12), Ui.dp(context, 56), Ui.dp(context, 12), Ui.dp(context, 12))
            visibility = View.GONE
            elevation = Ui.dp(context, 12).toFloat()
        }
        frame.addView(drawerLayout, FrameLayout.LayoutParams(
            Ui.dp(this, 210), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START
        ))
        noticeLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, Ui.dp(context, 12), 0, 0)
        }
        frame.addView(noticeLayout, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP
        ))
        setContentView(frame)
    }

    private fun buildTopBar(): View {
        val bar = Ui.row(this)
        bar.addView(Ui.button(this, "☰") {
            AppLogger.log("点击菜单")
            setDrawer(drawerLayout.visibility != View.VISIBLE)
        })
        bar.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        bar.addView(Ui.button(this, "⌂") {
            AppLogger.log("点击Home")
            go(Page.MAIN)
        })
        val title = Ui.textView(this, "MHY 扫码器", 17f, Ui.textColor, true)
        bar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = Ui.dp(this@MainActivity, 12)
        })
        bar.addView(Ui.button(this, "日志") {
            AppLogger.log("点击日志")
            go(if (page == Page.LOG) Page.MAIN else Page.LOG)
        })
        return bar
    }

    private fun setDrawer(open: Boolean) {
        if (open) buildDrawer()
        drawerLayout.visibility = if (open) View.VISIBLE else View.GONE
        scrim.visibility = if (open) View.VISIBLE else View.GONE
    }

    private fun buildDrawer() {
        drawerLayout.removeAllViews()
        fun item(label: String, target: Page?, indent: Boolean = false, onClick: (() -> Unit)? = null) {
            val view = Ui.textView(this, label, 15f, Ui.textColor, page == target).apply {
                setPadding(
                    Ui.dp(context, if (indent) 28 else 12), Ui.dp(context, 12),
                    Ui.dp(context, 12), Ui.dp(context, 12)
                )
                if (page == target) {
                    background = Ui.rounded(Color.rgb(36, 36, 44), 8, context)
                }
                isClickable = true
                setOnClickListener {
                    if (onClick != null) onClick() else if (target != null) go(target)
                }
            }
            drawerLayout.addView(view)
        }
        item("主界面", Page.MAIN)
        item("账号管理", Page.ACCT)
        item("设置 ${if (settingsExpanded) "▾" else "▸"}", null) {
            settingsExpanded = !settingsExpanded
            buildDrawer()
        }
        if (settingsExpanded) {
            item("通用", Page.GENERAL, indent = true)
            item("抖音", Page.DOUYIN, indent = true)
            item("B站", Page.BILI, indent = true)
        }
    }

    private fun go(target: Page) {
        page = target
        setDrawer(false)
        AppLogger.log("切换页面 $target")
        renderPage()
    }

    private fun renderPage() {
        pageLayout.removeAllViews()
        rowViews.clear()
        logText = null
        permissionLayout = null
        screenStatusView = null
        screenButton = null
        screenAccountButton = null
        when (page) {
            Page.MAIN -> renderMain()
            Page.ACCT -> renderAccounts()
            Page.GENERAL -> renderGeneral()
            Page.DOUYIN -> renderDouyin()
            Page.BILI -> renderBili()
            Page.LOG -> renderLog()
        }
        refreshDynamic()
    }

    private fun refreshDynamic() {
        screenStatusView?.let {
            val status = ScannerState.statusOf(ScannerState.SCREEN)
            it.text = status
            it.setTextColor(statusColor(status))
        }
        screenButton?.text =
            if (ScannerState.screenScanning) "停止屏幕扫码" else "开启屏幕扫码"
        rows.forEach { row ->
            val views = rowViews[row.id] ?: return@forEach
            val status = ScannerState.statusOf(row.id)
            views.status.text = status
            views.status.setTextColor(statusColor(status))
            views.button.text = if (ScannerState.isRunning(row.id)) "停止" else "开启"
        }
    }

    // ---------- 主界面 ----------
    private fun renderMain() {
        val screenCard = Ui.cardLayout(this, "屏幕扫码")
        val screenRow = Ui.row(this)
        val screenKey = store.settings.screenAccountKey
        screenAccountButton = Ui.button(
            this,
            if (screenKey.isBlank()) "不选（按游戏用默认账号）" else accountLabel(accountByKey(screenKey))
        ) {
            AppLogger.log("点击屏幕扫码账号选择")
            showAccountPicker("选择账号", allowNone = true, current = store.settings.screenAccountKey) { key ->
                updateSettings { it.screenAccountKey = key }
                AppLogger.log("屏幕扫码账号=${key.ifBlank { "不选" }}")
                renderPage()
            }
        }
        ellipsize(screenAccountButton!!)
        screenRow.addView(
            screenAccountButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        screenRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        screenButton = Ui.button(this, "开启屏幕扫码", primary = true) { toggleScreen() }
        screenRow.addView(screenButton)
        screenCard.addView(screenRow)
        screenCard.addSpace(this, 8)
        val statusRow = Ui.row(this)
        statusRow.addView(Ui.textView(this, "状态：", 13f, Ui.muted))
        screenStatusView = Ui.textView(this, ScannerState.statusOf(ScannerState.SCREEN), 14f, Ui.muted, true)
        statusRow.addView(screenStatusView)
        screenCard.addView(statusRow)
        pageLayout.addView(screenCard)
        pageLayout.addSpace(this, 12)

        val liveCard = Ui.cardLayout(this)
        val titleRow = Ui.row(this)
        titleRow.addView(
            Ui.textView(this, "直播识别", 17f, Ui.textColor, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (deleteMode) {
            titleRow.addView(Ui.button(this, "取消") {
                AppLogger.log("点击取消删行")
                deleteMode = false
                checkedRows.clear()
                renderPage()
            })
            titleRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        }
        titleRow.addView(
            Ui.button(this, if (deleteMode) "删所选" else "删行", dangerButton = deleteMode) {
                clickDeleteRows()
            }
        )
        liveCard.addView(titleRow)
        liveCard.addSpace(this, 10)
        rows.forEachIndexed { index, row ->
            liveCard.addView(buildLiveRow(row, index + 1))
            if (index != rows.lastIndex) liveCard.addSpace(this, 10)
        }
        liveCard.addSpace(this, 12)
        liveCard.addView(Ui.button(this, "+ 添加直播行") {
            rows += RowUi("row-${++rowSeq}", "", "")
            AppLogger.log("添加直播行，共${rows.size}行")
            persistRows()
            renderPage()
        })
        pageLayout.addView(liveCard)
    }

    private fun buildLiveRow(row: RowUi, rowNo: Int): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(Color.rgb(22, 22, 28), 10, context, Ui.cardStroke)
            setPadding(Ui.dp(context, 12), Ui.dp(context, 10), Ui.dp(context, 12), Ui.dp(context, 10))
        }
        val header = Ui.row(this)
        if (deleteMode) {
            val check = CheckBox(this).apply {
                isChecked = checkedRows.contains(row.id)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) checkedRows += row.id else checkedRows -= row.id
                    AppLogger.log("直播行$rowNo ${if (checked) "勾选" else "取消勾选"}删除")
                }
            }
            header.addView(check)
        }
        val platformView = Ui.textView(this, LiveLink.platformLabel(row.url), 13f, Ui.muted)
        val typeView = Ui.textView(
            this, accountByKey(row.accountKey)?.type ?: "—", 13f, Ui.muted
        )
        val headText = Ui.textView(this, "第${rowNo}行", 15f, Ui.textColor, true)
        header.addView(headText)
        header.addView(Ui.textView(this, " · ", 13f, Ui.muted))
        header.addView(platformView)
        header.addView(Ui.textView(this, " · ", 13f, Ui.muted))
        header.addView(typeView)
        val statusView = Ui.textView(
            this, ScannerState.statusOf(row.id), 14f,
            statusColor(ScannerState.statusOf(row.id)), true
        )
        header.addView(statusView, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { leftMargin = Ui.dp(this@MainActivity, 10) })
        val toggle = Ui.button(
            this,
            if (ScannerState.isRunning(row.id)) "停止" else "开启",
            primary = !ScannerState.isRunning(row.id)
        ) { toggleRow(row, rowNo) }
        header.addView(toggle)
        card.addView(header)
        card.addSpace(this, 8)

        val urlInput = Ui.editText(this, "粘贴直播间地址", row.url).apply {
            isEnabled = !ScannerState.isRunning(row.id)
            setOnLongClickListener {
                if (text.isNotBlank()) toast(text.toString())
                true
            }
            doAfterTextChanged { editable ->
                row.url = editable?.toString().orEmpty()
                platformView.text = LiveLink.platformLabel(row.url)
                if (!ScannerState.isRunning(row.id)) {
                    when {
                        row.url.isNotBlank() && LiveLink.detectPlatform(row.url) == null ->
                            ScannerState.setFlow(row.id, status = "地址错误", running = false, rowNo = rowNo)
                        ScannerState.statusOf(row.id) == "地址错误" ->
                            ScannerState.setFlow(row.id, status = "未开始", running = false, rowNo = rowNo)
                    }
                }
                persistRows()
            }
        }
        card.addView(urlInput)
        card.addSpace(this, 8)
        val accountButton = Ui.button(this, accountLabel(accountByKey(row.accountKey))) {
            AppLogger.log("点击直播行${rowNo}账号选择")
            showAccountPicker("选择账号", allowNone = true, current = row.accountKey) { key ->
                row.accountKey = key
                typeView.text = accountByKey(key)?.type ?: "—"
                AppLogger.log("直播行$rowNo 账号=${accountLabel(accountByKey(key))}")
                persistRows()
                renderPage()
            }
        }
        ellipsize(accountButton)
        accountButton.isEnabled = !ScannerState.isRunning(row.id)
        card.addView(accountButton)
        rowViews[row.id] = RowViews(statusView, toggle, platformView, typeView, accountButton)
        return card
    }

    private fun clickDeleteRows() {
        if (!deleteMode) {
            deleteMode = true
            checkedRows.clear()
            AppLogger.log("点击删行，进入选择模式")
            renderPage()
            return
        }
        val toDelete = rows.filter { checkedRows.contains(it.id) }
        if (toDelete.isEmpty()) {
            showNotice("请先勾选要删除的行", "warning")
            return
        }
        val listing = toDelete.joinToString("\n") { row ->
            "第${rows.indexOf(row) + 1}行：${row.url.ifBlank { "（空地址）" }}"
        }
        AlertDialog.Builder(this)
            .setTitle("确认删除")
            .setMessage("将删除以下 ${toDelete.size} 行：\n$listing")
            .setPositiveButton("确认删除") { _, _ ->
                toDelete.forEach { row ->
                    if (ScannerState.isRunning(row.id)) ScannerService.stopLive(this, row.id)
                    ScannerState.removeFlow(row.id)
                }
                rows.removeAll(toDelete.toSet())
                if (rows.isEmpty()) rows += RowUi("row-${++rowSeq}", "", "")
                checkedRows.clear()
                deleteMode = false
                AppLogger.log("删除直播行 ${toDelete.size} 行")
                showNotice("已删除 ${toDelete.size} 行", "success")
                persistRows()
                renderPage()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleScreen() {
        if (ScannerState.screenScanning) {
            AppLogger.log("点击停止屏幕扫码")
            ScannerService.stop(this, ScannerService.ACTION_STOP_SCREEN)
            return
        }
        AppLogger.log("点击开启屏幕扫码")
        val screenKey = store.settings.screenAccountKey
        if (screenKey.isBlank() && store.settings.defaultAccounts.isEmpty()) {
            ScannerState.setFlow(ScannerState.SCREEN, status = "未设默认", running = false)
            showNotice("开启失败：未选账号且未设置默认账号，请先在账号管理设置", "error")
            AppLogger.log("屏幕 未选账号且无默认账号，拦截开启")
            return
        }
        if (screenKey.isNotBlank() && accountByKey(screenKey) == null) {
            ScannerState.setFlow(ScannerState.SCREEN, status = "未选账号", running = false)
            showNotice("开启失败：所选账号不存在", "error")
            return
        }
        ensureNotificationPermission()
        val intent = Intent(this, CapturePermissionActivity::class.java).apply {
            putExtra(ScannerService.EXTRA_ACCOUNT_KEY, screenKey)
        }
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
                .setNeutralButton("继续监视") { _, _ -> startActivity(intent) }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        startActivity(intent)
    }

    private fun toggleRow(row: RowUi, rowNo: Int) {
        if (ScannerState.isRunning(row.id)) {
            AppLogger.log("点击停止直播行$rowNo")
            ScannerService.stopLive(this, row.id)
            return
        }
        AppLogger.log("点击开启直播行$rowNo")
        val platform = LiveLink.detectPlatform(row.url)
        if (platform == null) {
            ScannerState.setFlow(row.id, status = "地址错误", running = false, rowNo = rowNo)
            showNotice("第${rowNo}行开启失败：地址无法识别，请粘贴抖音/B站直播间地址", "error")
            AppLogger.log("直播行$rowNo 地址无法识别，拦截开启")
            return
        }
        if (accountByKey(row.accountKey) == null) {
            ScannerState.setFlow(row.id, status = "未选账号", running = false, rowNo = rowNo)
            showNotice("第${rowNo}行开启失败：未选择账号", "error")
            AppLogger.log("直播行$rowNo 未选账号，拦截开启")
            return
        }
        ensureNotificationPermission()
        ScannerService.startLive(this, row.id, rowNo, row.accountKey, row.url, platform)
    }

    private fun showAccountPicker(
        title: String,
        allowNone: Boolean,
        current: String,
        onPick: (String) -> Unit
    ) {
        val accounts = store.accounts
        val labels = mutableListOf<String>()
        val keys = mutableListOf<String>()
        if (allowNone) {
            labels += "不选"
            keys += ""
        }
        accounts.forEach {
            labels += accountLabel(it) + if (it.key == current) " ✓" else ""
            keys += it.key
        }
        if (labels.isEmpty()) {
            showNotice("还没有账号，请先在账号管理添加", "warning")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which -> onPick(keys[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 账号管理 ----------
    private fun renderAccounts() {
        val card = Ui.cardLayout(this)
        val titleRow = Ui.row(this)
        titleRow.addView(
            Ui.textView(this, "账号管理", 17f, Ui.textColor, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(Ui.button(this, "添加账号", primary = true) {
            AppLogger.log("点击添加账号")
            showAddAccountMenu()
        })
        titleRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        titleRow.addView(Ui.button(this, "导入 / 导出") {
            AppLogger.log("点击导入导出")
            showTransferMenu()
        })
        card.addView(titleRow)
        card.addSpace(this, 12)
        val accounts = store.accounts
        if (accounts.isEmpty()) {
            card.addView(Ui.textView(this, "还没有账号，点击右上角添加", 14f, Ui.muted))
        }
        accounts.forEachIndexed { index, account ->
            card.addView(buildAccountRow(account, index + 1))
            if (index != accounts.lastIndex) card.addSpace(this, 10)
        }
        card.addSpace(this, 10)
        card.addView(
            Ui.textView(
                this,
                "默认账号按游戏分，每游戏只能选一个；点亮即为该游戏默认，再点取消。" +
                    "社区账号在一处登录后，另一处重新登录可能使旧登录失效，建议用加密备份共享。",
                12.5f, Ui.muted
            )
        )
        pageLayout.addView(card)
    }

    private fun buildAccountRow(account: Account, index: Int): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(Color.rgb(22, 22, 28), 10, context, Ui.cardStroke)
            setPadding(Ui.dp(context, 12), Ui.dp(context, 10), Ui.dp(context, 12), Ui.dp(context, 10))
        }
        val nameView = Ui.textView(
            this, "$index. ${account.name.ifBlank { "未命名账号" }}", 15f, Ui.textColor, true
        )
        ellipsize(nameView)
        nameView.setOnLongClickListener {
            toast("${account.name} · ${account.type} · UID ${account.uid}")
            true
        }
        card.addView(nameView)
        val sub = Ui.textView(
            this,
            "${account.type} · UID ${account.uid}" +
                if (account.note.isNotBlank()) " · ${account.note}" else "",
            12.5f, Ui.muted
        )
        ellipsize(sub)
        card.addView(sub)
        card.addSpace(this, 8)
        // 每游戏默认 chip
        val chipRow = Ui.row(this)
        chipRow.addView(Ui.textView(this, "默认：", 12.5f, Ui.muted))
        val defaults = store.settings.defaultAccounts
        Games.gamesForAccount(account).forEach { (_, gameLabel) ->
            val isDefault = defaults[gameLabel] == account.key
            val chip = Ui.button(this, gameLabel, primary = isDefault) {
                updateSettings { settings ->
                    if (settings.defaultAccounts[gameLabel] == account.key) {
                        settings.defaultAccounts.remove(gameLabel)
                    } else {
                        settings.defaultAccounts[gameLabel] = account.key
                    }
                }
                AppLogger.log("设置默认账号 $gameLabel=${account.name}")
                renderPage()
            }
            chip.textSize = 12f
            chip.minHeight = Ui.dp(this, 36)
            chipRow.addView(chip)
            chipRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 6), 1))
        }
        card.addView(chipRow)
        card.addSpace(this, 8)
        val actions = Ui.row(this)
        actions.addView(Ui.button(this, "备注") { showEditNote(account) })
        actions.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        actions.addView(Ui.button(this, "复制Cookie") {
            if (account.type != "官服") {
                showNotice("暂时不支持该类型复制 Cookie", "warning")
            } else {
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "cookie",
                        "stoken=${account.accessKey}; stuid=${account.uid}; mid=${account.mid}"
                    )
                )
                AppLogger.log("复制Cookie ${account.name}")
                showNotice("Cookie 已复制（注意剪贴板泄露风险）", "success")
            }
        })
        actions.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        actions.addView(Ui.button(this, "删除", dangerButton = true) {
            AlertDialog.Builder(this)
                .setTitle("删除账号")
                .setMessage("确定删除 ${account.name} 吗？")
                .setPositiveButton("删除") { _, _ ->
                    store.delete(account)
                    rows.forEach { if (it.accountKey == account.key) it.accountKey = "" }
                    AppLogger.log("删除账号 ${account.name}（${account.type}）")
                    showNotice("已删除账号：${account.name}", "info")
                    renderPage()
                }
                .setNegativeButton("取消", null)
                .show()
        })
        card.addView(actions)
        return card
    }

    private fun showEditNote(account: Account) {
        val layout = dialogLayout()
        val input = Ui.editText(this, "备注", account.note)
        layout.addView(input)
        AlertDialog.Builder(this)
            .setTitle("修改备注")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                store.accounts = store.accounts.map {
                    if (it.key == account.key) it.copy(note = input.text.toString()) else it
                }
                AppLogger.log("修改备注 ${account.name}")
                renderPage()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 设置 ----------
    private fun renderGeneral() {
        val settings = store.settings
        val card = Ui.cardLayout(this, "设置 · 通用")
        card.addView(Ui.switchRow(
            this, "自动确认登录", "识别后自动确认；屏幕上别人的码也会登录你的账号",
            settings.autoLogin
        ) { value ->
            updateSettings { it.autoLogin = value }
            AppLogger.log("设置自动确认=$value")
        })
        card.addSpace(this, 10)
        card.addView(Ui.switchRow(
            this, "日志开关", "记录每个事件到应用日志文件", settings.logEnabled
        ) { value ->
            updateSettings { it.logEnabled = value }
            AppLogger.enabled = value
            if (value) AppLogger.log("日志开关已开启")
        })
        card.addSpace(this, 14)
        card.addView(Ui.textView(this, "屏幕识别间隔（毫秒）", 15f, Ui.textColor, true))
        card.addSpace(this, 4)
        card.addView(
            Ui.textView(
                this, "最低 10ms。越小越快，耗电发热越高；日常建议 100~500",
                12.5f, Ui.muted
            )
        )
        card.addSpace(this, 8)
        val intervalInput = Ui.editText(
            this, "例如 220", settings.screenScanIntervalMs.toString(), numeric = true
        )
        card.addView(intervalInput)
        card.addSpace(this, 8)
        card.addView(Ui.button(this, "保存识别间隔", primary = true) {
            val value = intervalInput.text.toString().trim().toLongOrNull()
            if (value == null || value !in 10..5000) {
                showNotice("请输入 10~5000 之间的毫秒数", "warning")
                return@button
            }
            updateSettings { it.screenScanIntervalMs = value }
            AppLogger.log("设置屏幕识别间隔=${value}ms")
            showNotice("屏幕识别间隔已设为 ${value}ms", "success")
        })
        pageLayout.addView(card)
        pageLayout.addSpace(this, 12)

        val permissionCard = Ui.cardLayout(this, "权限")
        permissionLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        permissionCard.addView(permissionLayout)
        pageLayout.addView(permissionCard)
        refreshPermissions()
    }

    private fun renderDouyin() {
        val card = Ui.cardLayout(this, "设置 · 抖音")
        card.addView(Ui.textView(this, "Cookie（可选）", 15f, Ui.textColor, true))
        card.addSpace(this, 4)
        card.addView(
            Ui.textView(this, "接口被风控时填自己的抖音 Cookie，仅存本地", 12.5f, Ui.muted)
        )
        card.addSpace(this, 8)
        val cookie = Ui.editText(
            this, "live.douyin.com Cookie", store.settings.douyinCookie,
            password = true, multiline = true
        )
        card.addView(cookie)
        card.addSpace(this, 10)
        card.addView(Ui.button(this, "保存", primary = true) {
            updateSettings { it.douyinCookie = cookie.text.toString().trim() }
            AppLogger.log("保存抖音Cookie设置")
            showNotice("抖音设置已保存", "success")
        })
        pageLayout.addView(card)
    }

    private fun renderBili() {
        val settings = store.settings
        val card = Ui.cardLayout(this, "设置 · B站")
        card.addView(Ui.textView(this, "B服 dispatch（可选）", 15f, Ui.textColor, true))
        card.addSpace(this, 4)
        card.addView(
            Ui.textView(this, "自备 dispatch，填了就不请求 v6qbb", 12.5f, Ui.muted)
        )
        card.addSpace(this, 8)
        val dispatch = Ui.editText(
            this, "dispatch 字符串", settings.bh3Dispatch, multiline = true
        )
        card.addView(dispatch)
        card.addSpace(this, 10)
        card.addView(Ui.button(this, "保存 dispatch", primary = true) {
            updateSettings { it.bh3Dispatch = dispatch.text.toString().trim() }
            AppLogger.log("保存B服dispatch设置")
            showNotice("B站设置已保存", "success")
        })
        card.addSpace(this, 12)
        card.addView(Ui.switchRow(
            this, "允许请求 v6qbb 获取 dispatch", "默认关闭",
            settings.allowV6qbbDispatch
        ) { value ->
            updateSettings { it.allowV6qbbDispatch = value }
            AppLogger.log("设置允许v6qbb=$value")
        })
        pageLayout.addView(card)
    }

    private fun refreshPermissions() {
        val layout = permissionLayout ?: return
        layout.removeAllViews()
        val overlayGranted = Settings.canDrawOverlays(this)
        val notificationGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        val batteryGranted = getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)
        addPermissionRow(
            layout, "悬浮窗",
            if (overlayGranted) "已允许" else "未允许，监视时只能通过通知控制",
            overlayGranted, "去开启"
        ) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        layout.addSpace(this, 10)
        addPermissionRow(
            layout, "通知",
            if (notificationGranted) "已允许" else "未允许，前台服务和扫码结果可能不显示",
            notificationGranted, "申请"
        ) {
            if (Build.VERSION.SDK_INT >= 33) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        layout.addSpace(this, 10)
        addPermissionRow(
            layout, "后台运行",
            if (batteryGranted) "已忽略电池优化" else "建议忽略电池优化，避免直播监视被系统杀掉",
            batteryGranted, "去设置"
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
        layout.addSpace(this, 8)
        layout.addView(
            Ui.textView(
                this,
                "屏幕采集每次启动都由系统弹窗授权，符合 Android 12+ MediaProjection 规则。",
                12.5f, Ui.muted
            )
        )
    }

    private fun addPermissionRow(
        parent: LinearLayout,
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
            Ui.textView(this, description, 12.5f, if (granted) Ui.accent else Ui.warning)
        )
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!granted) {
            row.addView(Ui.button(this, buttonText) { onClick() })
        } else {
            row.addView(Ui.textView(this, "✓", 18f, Ui.accent, true))
        }
        parent.addView(row)
    }

    // ---------- 日志页 ----------
    private fun renderLog() {
        val card = Ui.cardLayout(this)
        val titleRow = Ui.row(this)
        titleRow.addView(
            Ui.textView(this, "日志", 17f, Ui.textColor, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(Ui.button(this, "刷新") {
            AppLogger.log("点击刷新日志")
            refreshLogs()
        })
        titleRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        titleRow.addView(Ui.button(this, "打开日志文件") {
            AppLogger.log("点击打开日志文件")
            openLogFile()
        })
        titleRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8), 1))
        titleRow.addView(Ui.button(this, "清空") {
            AppLogger.clear()
            AppLogger.log("日志已清空")
            refreshLogs()
            showNotice("日志已清空", "info")
        })
        card.addView(titleRow)
        card.addSpace(this, 10)
        logText = Ui.textView(this, "", 11.5f, Ui.muted).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val logScroll = ScrollView(this).apply {
            background = Ui.rounded(Color.rgb(18, 18, 22), 10, context, Ui.cardStroke)
            setPadding(Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 10))
            addView(logText)
        }
        card.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 460))
        )
        pageLayout.addView(card)
        refreshLogs()
    }

    private fun refreshLogs() {
        logText?.text = AppLogger.recentText().ifBlank { "暂无日志" }
    }

    /** 用系统默认应用打开/分享日志文件，不指定具体程序 */
    private fun openLogFile() {
        val file = AppLogger.file()
        if (file == null || !file.exists()) {
            showNotice("日志文件不存在", "warning")
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "text/plain")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(view) }.onFailure {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                startActivity(Intent.createChooser(share, "分享日志文件"))
            }.onFailure {
                showNotice("没有可打开日志文件的应用", "error")
            }
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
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
        page = Page.MAIN
        // 填入第一个空行，没有则新增一行
        var row = rows.firstOrNull { it.url.isBlank() && !ScannerState.isRunning(it.id) }
        if (row == null) {
            row = RowUi("row-${++rowSeq}", "", "")
            rows += row
        }
        row.url = sharedText
        if (accountByKey(row.accountKey) == null) {
            row.accountKey = store.selectedKey?.takeIf { accountByKey(it) != null }
                ?: store.accounts.firstOrNull()?.key.orEmpty()
        }
        persistRows()
        renderPage()
        val rowNo = rows.indexOf(row) + 1
        if (store.accounts.isEmpty()) {
            showNotice("已收到直播分享（第${rowNo}行），请先添加账号后再开始监视", "warning")
        } else {
            ensureNotificationPermission()
            toggleRow(row, rowNo)
        }
    }

    // ---------- 导入 / 导出 ----------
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
            showNotice("没有可导出的账号", "warning")
            return
        }
        val layout = dialogLayout()
        layout.addView(
            Ui.textView(
                this,
                "导出文件使用密码加密（AES-256-GCM），可在 PC 版或另一台安卓设备直接导入。",
                13.5f, Ui.muted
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
                    showNotice("导出密码至少需要 8 个字符", "warning")
                    return@setPositiveButton
                }
                if (first != second) {
                    showNotice("两次输入的导出密码不一致", "warning")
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
                        showNotice("导出失败：${e.message}", "error")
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
                13.5f, Ui.muted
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
                this, "默认合并：同类型、同 UID 的账号更新令牌，其他账号保留。",
                12.5f, Ui.muted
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
                            payload, replace.isChecked, importSettings.isChecked
                        )
                        AppLogger.log("导入账号完成 added=$added updated=$updated")
                        showNotice("导入完成：新增 $added 个，更新 $updated 个", "success")
                        loadRows()
                        renderPage()
                    } catch (e: Exception) {
                        AppLogger.log("导入失败：${e.message}")
                        showNotice("导入失败：${e.message}", "error")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 添加账号（类型联动方式） ----------
    private fun showAddAccountMenu() {
        val types = arrayOf("米哈游官服", "崩坏3 B服", "鸣潮（库洛）")
        AlertDialog.Builder(this)
            .setTitle("添加账号 · 选择类型")
            .setMessage("注意：在安卓端重新登录社区账号，可能使 PC 端旧登录失效。共享登录信息请优先使用导入。")
            .setItems(types) { _, which ->
                AppLogger.log("添加账号选择类型 ${types[which]}")
                when (which) {
                    0 -> showMihoyoMethodMenu()
                    1 -> showBiliLogin()
                    2 -> showKuroLogin()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMihoyoMethodMenu() {
        val methods = arrayOf(
            "扫码登录", "Cookie 登录", "短信登录（确认接口损坏，暂不可用）"
        )
        AlertDialog.Builder(this)
            .setTitle("米哈游官服 · 选择方式")
            .setItems(methods) { _, which ->
                AppLogger.log("添加账号选择方式 ${methods[which]}")
                when (which) {
                    0 -> showMihoyoQrLogin()
                    1 -> showCookieLogin()
                    2 -> showNotice("短信确认登录接口原版已损坏，暂不可用，只能发码", "warning")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun onAccountAdded(account: Account, source: String) {
        store.upsert(account)
        AppLogger.log("$source 添加账号 ${account.name}（${account.type}）")
        showNotice("添加账号成功：${account.name}", "success")
        if (page == Page.ACCT || page == Page.MAIN) renderPage()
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
                            dialog.dismiss()
                            onAccountAdded(account, "米游社扫码")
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
        val input = Ui.editText(this, "粘贴包含 stoken / mid / stuid 的 Cookie", multiline = true)
        layout.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Cookie 登录")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                scope.launch {
                    try {
                        onAccountAdded(api.accountFromCookie(input.text.toString()), "Cookie")
                    } catch (e: Exception) {
                        showNotice("Cookie 登录失败：${e.message}", "error")
                        AppLogger.log("Cookie登录失败：${e.message}")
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
            .setTitle("崩坏3 B服 · 账号密码登录")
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
                    result.code == 0 && result.account != null ->
                        onAccountAdded(result.account, "B服")
                    result.code == 200000 -> {
                        val (gtUser, gt, challenge) = api.biliCaptcha()
                        GeetestDialog.showV3(
                            this@MainActivity, gt, challenge,
                            onSuccess = { validate ->
                                doBiliLogin(
                                    user, password,
                                    Triple(
                                        gtUser,
                                        validate.optString("geetest_challenge"),
                                        validate.optString("geetest_validate")
                                    )
                                )
                            },
                            onError = { showNotice(it, "error") }
                        )
                    }
                    else -> showNotice(
                        result.message.ifBlank { "B服登录失败 code=${result.code}" }, "error"
                    )
                }
            } catch (e: Exception) {
                showNotice("B服登录失败：${e.message}", "error")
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
        layout.addView(Ui.button(this, "发送验证码") {
            val number = phone.text.toString().trim()
            if (number.length != 11) {
                showNotice("请输入 11 位手机号", "warning")
                return@button
            }
            GeetestDialog.showV4(
                this, "3f7e2d848ce0cb7e7d019d621e556ce2",
                onSuccess = { validate ->
                    scope.launch {
                        try {
                            api.kuroSendSms(number, validate.toString())
                            showNotice("验证码已发送", "success")
                        } catch (e: Exception) {
                            showNotice("发送失败：${e.message}", "error")
                        }
                    }
                },
                onError = { showNotice(it, "error") }
            )
        })
        layout.addSpace(this, 10)
        layout.addView(code)
        AlertDialog.Builder(this)
            .setTitle("鸣潮（库洛）· 短信验证码登录")
            .setView(layout)
            .setPositiveButton("登录") { _, _ ->
                scope.launch {
                    try {
                        onAccountAdded(
                            api.kuroLogin(phone.text.toString().trim(), code.text.toString().trim()),
                            "鸣潮短信"
                        )
                    } catch (e: Exception) {
                        showNotice("鸣潮登录失败：${e.message}", "error")
                        AppLogger.log("鸣潮登录失败：${e.message}")
                    }
                }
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
