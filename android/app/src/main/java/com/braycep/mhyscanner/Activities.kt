package com.braycep.mhyscanner

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.braycep.mhyscanner.Ui.addSpace
import com.braycep.mhyscanner.Ui.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class CapturePermissionActivity : ComponentActivity() {
    private val launcher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, ScannerService::class.java).apply {
                action = ScannerService.ACTION_START_SCREEN
                putExtra(ScannerService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScannerService.EXTRA_RESULT_DATA, result.data)
                putExtra(
                    ScannerService.EXTRA_ACCOUNT_KEY,
                    this@CapturePermissionActivity.intent
                        .getStringExtra(ScannerService.EXTRA_ACCOUNT_KEY).orEmpty()
                )
            }
            ContextCompat.startForegroundService(this, intent)
            AppLogger.log("用户已授权屏幕采集")
        } else {
            AppLogger.log("屏幕 用户取消采集授权")
            ScannerState.setFlow(ScannerState.SCREEN, status = "未开始", running = false)
            ScannerState.notify("已取消屏幕采集授权", "warning")
            toast("已取消屏幕采集授权")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        val manager = getSystemService(MediaProjectionManager::class.java)
        launcher.launch(manager.createScreenCaptureIntent())
    }
}

class ConfirmActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: AccountStore
    private lateinit var api: ApiClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        store = AccountStore(this)
        api = ApiClient(store)
        render(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(source: Intent) {
        val accountKey = source.getStringExtra(EXTRA_ACCOUNT_KEY)
        val account = store.accounts.firstOrNull { it.key == accountKey }
        val gameId = source.getIntExtra(EXTRA_GAME_ID, 0)
        val gameName = source.getStringExtra(EXTRA_GAME_NAME).orEmpty()
        val ticket = source.getStringExtra(EXTRA_TICKET).orEmpty()
        val rawText = source.getStringExtra(EXTRA_RAW_TEXT).orEmpty()
        val smsMode = source.getBooleanExtra(EXTRA_SMS_MODE, false)
        val flowId = source.getStringExtra(EXTRA_FLOW_ID) ?: ScannerState.SCREEN
        val rowNo = source.getIntExtra(EXTRA_ROW_NO, 0)
        val flowLabel = if (flowId == ScannerState.SCREEN) "屏幕扫码" else "第${rowNo}行"
        val logPrefix = if (flowId == ScannerState.SCREEN) "屏幕" else "直播行$rowNo"
        if (account == null || ticket.isBlank()) {
            toast("确认信息已失效，请重新监视")
            finish()
            return
        }
        val qr = GameQr(gameId, gameName, ticket, rawText)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 20), Ui.dp(context, 8), Ui.dp(context, 20), Ui.dp(context, 4))
        }
        card.addView(
            Ui.textView(
                this,
                if (smsMode) {
                    "库街区要求短信验证，验证码已发送到账号手机。"
                } else {
                    "正在使用账号 ${account.name}（${account.type}）登录 $gameName，确认吗？"
                },
                15f,
                Ui.muted
            )
        )
        card.addSpace(this, 14)
        val smsInput = if (smsMode) {
            Ui.editText(this, "短信验证码", numeric = true).also {
                card.addView(it)
                card.addSpace(this, 12)
            }
        } else {
            null
        }
        val status = Ui.textView(this, "", 14f, Ui.accent)
        card.addView(status)
        card.addSpace(this, 12)
        card.addView(Ui.button(this, if (smsMode) "确认登录" else "确认登录", primary = true) {
            val smsCode = smsInput?.text?.toString()?.trim().orEmpty()
            if (smsMode && smsCode.isBlank()) {
                status.text = "请输入短信验证码"
                return@button
            }
            status.text = "正在确认…"
            scope.launch {
                try {
                    val result = api.confirm(
                        account,
                        qr,
                        autoLogin = store.settings.autoLogin,
                        smsCode = smsCode
                    )
                    when {
                        result.success -> {
                            ScannerState.setFlow(flowId, status = "登录成功", running = false, rowNo = rowNo)
                            AppLogger.log("$logPrefix 登录成功 game=$gameName account=${account.name}")
                            ScannerState.notify(
                                "登录成功（$flowLabel）：$gameName ${account.name}", "success"
                            )
                            toast("登录成功（$flowLabel）：$gameName ${account.name}")
                            finish()
                        }
                        result.needSms && !smsMode -> {
                            runCatching { api.kuroSendScanSms(account) }
                            ScannerState.setFlow(flowId, status = "需验证码", running = false, rowNo = rowNo)
                            ScannerState.notify("${flowLabel}需要短信验证码，已发送", "warning")
                            val next = Intent(this@ConfirmActivity, ConfirmActivity::class.java).apply {
                                putExtras(source)
                                putExtra(EXTRA_SMS_MODE, true)
                            }
                            startActivity(next)
                            finish()
                        }
                        else -> {
                            ScannerState.setFlow(flowId, status = "扫码失败", running = false, rowNo = rowNo)
                            ScannerState.notify(
                                "${flowLabel}扫码失败：${result.message}", "error"
                            )
                            AppLogger.log("$logPrefix 确认失败：${result.message}")
                            status.text = "确认失败：${result.message}"
                        }
                    }
                } catch (e: Exception) {
                    ScannerState.setFlow(flowId, status = "扫码失败", running = false, rowNo = rowNo)
                    ScannerState.notify("${flowLabel}扫码失败：${e.message}", "error")
                    status.text = "确认异常：${e.message}"
                    AppLogger.log("$logPrefix 确认异常：${e.message}")
                }
            }
        })
        card.addSpace(this, 10)
        card.addView(Ui.button(this, "取消") {
            ScannerState.setFlow(flowId, status = "未开始", running = false, rowNo = rowNo)
            AppLogger.log("$logPrefix 用户取消确认登录")
            ScannerState.notify("${flowLabel}已取消确认登录", "info")
            finish()
        })
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (smsMode) "鸣潮短信验证" else "确认登录")
            .setView(ScrollView(this).apply { addView(card) })
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener {
            if (!isFinishing) finish()
        }
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    companion object {
        const val EXTRA_ACCOUNT_KEY = "account_key"
        const val EXTRA_GAME_ID = "game_id"
        const val EXTRA_GAME_NAME = "game_name"
        const val EXTRA_TICKET = "ticket"
        const val EXTRA_RAW_TEXT = "raw_text"
        const val EXTRA_SMS_MODE = "sms_mode"
        const val EXTRA_FLOW_ID = "flow_id"
        const val EXTRA_ROW_NO = "row_no"
    }
}

class OverlayMenuActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 20), Ui.dp(context, 20), Ui.dp(context, 20), Ui.dp(context, 20))
        }
        val card = Ui.cardLayout(this, "MHY 扫码器")
        card.addView(Ui.textView(this, ScannerState.status, 14f, Ui.muted))
        card.addSpace(this, 14)
        if (ScannerState.screenScanning) {
            card.addView(Ui.button(this, "停止屏幕监视") {
                ScannerService.stop(this, ScannerService.ACTION_STOP_SCREEN)
                finish()
            })
            card.addSpace(this, 10)
        }
        // 每条直播行单独停止
        ScannerState.runningLiveFlows().forEach { (rowId, no) ->
            card.addView(Ui.button(this, "停止直播行$no") {
                ScannerService.stopLive(this, rowId)
                finish()
            })
            card.addSpace(this, 10)
        }
        card.addView(Ui.button(this, "停止全部监视", dangerButton = true) {
            ScannerService.stop(this, ScannerService.ACTION_STOP_ALL)
            finish()
        })
        card.addSpace(this, 10)
        card.addView(Ui.button(this, "打开主界面", primary = true) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
            finish()
        })
        card.addSpace(this, 10)
        card.addView(Ui.button(this, "关闭") { finish() })
        root.addView(
            ScrollView(this).apply { addView(card) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(root)
    }
}
