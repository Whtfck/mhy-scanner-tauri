package com.braycep.mhyscanner

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

object GeetestDialog {
    @SuppressLint("SetJavaScriptEnabled")
    fun showV3(
        activity: Activity,
        gt: String,
        challenge: String,
        onSuccess: (JSONObject) -> Unit,
        onError: (String) -> Unit
    ) {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <script src="https://static.geetest.com/static/js/gt.0.5.2.js"></script></head>
            <body style="background:#101014;color:#eee;font-family:sans-serif">
            <p>正在加载极验…</p>
            <script>
            window.onload = function() {
              initGeetest({
                protocol: 'https://',
                gt: ${JSONObject.quote(gt)},
                challenge: ${JSONObject.quote(challenge)},
                new_captcha: true,
                product: 'bind',
                api_server: 'api.geetest.com'
              }, function(captchaObj) {
                captchaObj.onReady(function(){ captchaObj.verify(); });
                captchaObj.onSuccess(function(){
                  AndroidBridge.success(JSON.stringify(captchaObj.getValidate()));
                });
                captchaObj.onError(function(e){
                  AndroidBridge.error(JSON.stringify(e || {}));
                });
              });
            };
            </script></body></html>
        """.trimIndent()
        showWebView(activity, html, onSuccess, onError)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun showV4(
        activity: Activity,
        captchaId: String,
        onSuccess: (JSONObject) -> Unit,
        onError: (String) -> Unit
    ) {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <script src="https://static.geetest.com/v4/gt4.js"></script></head>
            <body style="background:#101014;color:#eee;font-family:sans-serif">
            <p>正在加载极验…</p>
            <script>
            window.onload = function() {
              initGeetest4({
                captchaId: ${JSONObject.quote(captchaId)},
                product: 'bind',
                clientType: 'android'
              }, function(captchaObj) {
                captchaObj.onReady(function(){ captchaObj.showCaptcha(); });
                captchaObj.onSuccess(function(){
                  AndroidBridge.success(JSON.stringify(captchaObj.getValidate()));
                });
                captchaObj.onError(function(e){
                  AndroidBridge.error(JSON.stringify(e || {}));
                });
              });
            };
            </script></body></html>
        """.trimIndent()
        showWebView(activity, html, onSuccess, onError)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWebView(
        activity: Activity,
        html: String,
        onSuccess: (JSONObject) -> Unit,
        onError: (String) -> Unit
    ) {
        var dialog: AlertDialog? = null
        val webView = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(object {
                @JavascriptInterface
                fun success(json: String) {
                    activity.runOnUiThread {
                        dialog?.dismiss()
                        runCatching { JSONObject(json) }
                            .onSuccess(onSuccess)
                            .onFailure { onError("极验结果解析失败") }
                    }
                }

                @JavascriptInterface
                fun error(message: String) {
                    activity.runOnUiThread {
                        dialog?.dismiss()
                        onError("极验失败：$message")
                    }
                }
            }, "AndroidBridge")
            loadDataWithBaseURL("https://static.geetest.com/", html, "text/html", "UTF-8", null)
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("安全验证")
            .setView(webView)
            .setNegativeButton("取消") { _, _ -> onError("已取消验证") }
            .create()
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.94).toInt(),
            (activity.resources.displayMetrics.heightPixels * 0.78).toInt()
        )
    }
}
