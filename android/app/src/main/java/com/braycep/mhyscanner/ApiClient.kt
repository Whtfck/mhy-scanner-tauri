package com.braycep.mhyscanner

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class ConfirmResult(
    val success: Boolean,
    val code: Int,
    val message: String,
    val needSms: Boolean = false
)

data class LiveTarget(
    val platform: String,
    val roomId: String,
    val urls: List<String>
)

data class BiliLoginResult(
    val code: Int,
    val message: String,
    val account: Account? = null,
    val gtUserId: String = "",
    val gt: String = "",
    val challenge: String = ""
)

class ApiClient(private val store: AccountStore) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val noRedirectClient = client.newBuilder().followRedirects(false).build()
    private val deviceId: String get() = sharedDeviceId

    /**
     * 二维码占用：识别瞬间立刻发 Panda scan（与原版一致），
     * 在账号匹配/手动确认/stoken 校验之前先把 ticket 占住。
     * 返回 (是否已占用, 失败原因)；鸣潮无此接口，返回 (false, "")。
     */
    suspend fun occupyQr(qr: GameQr): Pair<Boolean, String> = io {
        val scanUrl = when (qr.gameId) {
            1 -> "https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/scan"
            4 -> "https://api-sdk.mihoyo.com/hk4e_cn/combo/panda/qrcode/scan"
            8 -> "https://api-sdk.mihoyo.com/hkrpg_cn/combo/panda/qrcode/scan"
            12 -> "https://api-sdk.mihoyo.com/nap_cn/combo/panda/qrcode/scan"
            else -> return@io false to ""
        }
        val started = System.currentTimeMillis()
        AppLogger.log("二维码占用开始 game=${qr.gameName} ticket=${qr.ticket}")
        val panda = postJson(
            scanUrl,
            JSONObject()
                .put("passport_app_id", "bll8iq97cem8")
                .put("ticket", qr.ticket)
                .put("app_id", qr.gameId)
                .put("device", deviceId)
                .put("ts", System.currentTimeMillis() / 1000),
            mapOf(
                "x-rpc-app_id" to "bll8iq97cem8",
                "x-rpc-device_id" to deviceId
            )
        )
        val elapsed = System.currentTimeMillis() - started
        if (panda.optInt("retcode") != 0) {
            val msg = "二维码占用失败 retcode=${panda.optInt("retcode")} " +
                "message=${panda.optString("message")}"
            AppLogger.log("$msg 耗时=${elapsed}ms")
            return@io false to msg
        }
        val passportUrl = panda.optJSONObject("data")?.optString("passport_qr_url").orEmpty()
        if (passportUrl.isBlank()) {
            val msg = "二维码占用失败：服务器未返回 passport_qr_url"
            AppLogger.log(msg)
            return@io false to msg
        }
        synchronized(pendingPassportUrls) { pendingPassportUrls[qr.ticket] = passportUrl }
        AppLogger.log("二维码占用成功 game=${qr.gameName} 耗时=${elapsed}ms")
        true to ""
    }

    private fun takePendingPassportUrl(ticket: String): String? =
        synchronized(pendingPassportUrls) { pendingPassportUrls.remove(ticket) }

    // ---------- 米哈游官服 ----------

    suspend fun createMihoyoQrLogin(): Pair<String, String> = io {
        val json = postJson(
            "https://passport-api.mihoyo.com/account/ma-cn-passport/app/createQRLogin",
            JSONObject(),
            mapOf(
                "x-rpc-app_id" to "dw9y09jqjpxc",
                "x-rpc-device_id" to deviceId
            )
        )
        val data = json.optJSONObject("data") ?: JSONObject()
        data.optString("ticket") to data.optString("url")
    }

    suspend fun pollMihoyoQrLogin(ticket: String): Account? = io {
        val json = postJson(
            "https://passport-api.mihoyo.com/account/ma-cn-passport/app/queryQRLoginStatus",
            JSONObject().put("ticket", ticket),
            mapOf(
                "x-rpc-app_id" to "dw9y09jqjpxc",
                "x-rpc-device_id" to deviceId
            )
        )
        val data = json.optJSONObject("data") ?: return@io null
        if (data.optString("status") != "Confirmed") return@io null
        val user = data.optJSONObject("user_info") ?: JSONObject()
        val uid = user.optString("aid")
        val mid = user.optString("mid")
        val token = data.optJSONArray("tokens")?.optJSONObject(0)?.optString("token").orEmpty()
        if (uid.isBlank() || token.isBlank()) return@io null
        Account(uid, nickname(uid), "官服", "", token, mid)
    }

    suspend fun accountFromCookie(cookie: String): Account = io {
        val values = cookie.split(';').mapNotNull { part ->
            val pieces = part.trim().split('=', limit = 2)
            if (pieces.size == 2) pieces[0].trim() to pieces[1].trim() else null
        }.toMap()
        val uid = values["stuid"] ?: values["ltuid"] ?: values["account_id"]
            ?: throw IllegalArgumentException("Cookie 缺少 stuid/ltuid/account_id")
        val token = values["stoken"] ?: throw IllegalArgumentException("Cookie 缺少 stoken")
        val mid = values["mid"] ?: throw IllegalArgumentException("Cookie 缺少 mid")
        Account(uid, nickname(uid), "官服", "", token, mid)
    }

    private fun nickname(uid: String): String {
        val json = getJson("https://bbs-api.miyoushe.com/user/api/getUserFullInfo?uid=$uid")
        return json.optJSONObject("data")
            ?.optJSONObject("user_info")
            ?.optString("nickname")
            .orEmpty()
    }

    private fun confirmOfficial(account: Account, qr: GameQr): ConfirmResult {
        // 优先用识别瞬间已占用的结果，不重复 scan；不再在占用前校验 stoken，
        // 那次额外请求正是把 ticket 让给别人的窗口，stoken 失效会在 passport scan 报错。
        val passportUrl = takePendingPassportUrl(qr.ticket)?.also {
            AppLogger.log("确认登录：使用已占用的二维码，不重复 scan")
        } ?: run {
            val scanUrl = when (qr.gameId) {
                1 -> "https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/scan"
                4 -> "https://api-sdk.mihoyo.com/hk4e_cn/combo/panda/qrcode/scan"
                8 -> "https://api-sdk.mihoyo.com/hkrpg_cn/combo/panda/qrcode/scan"
                12 -> "https://api-sdk.mihoyo.com/nap_cn/combo/panda/qrcode/scan"
                else -> return ConfirmResult(false, -1, "未知游戏")
            }
            val panda = postJson(
                scanUrl,
                JSONObject()
                    .put("passport_app_id", "bll8iq97cem8")
                    .put("ticket", qr.ticket)
                    .put("app_id", qr.gameId)
                    .put("device", deviceId)
                    .put("ts", System.currentTimeMillis() / 1000),
                mapOf(
                    "x-rpc-app_id" to "bll8iq97cem8",
                    "x-rpc-device_id" to deviceId
                )
            )
            if (panda.optInt("retcode") != 0) {
                return ConfirmResult(
                    false, panda.optInt("retcode"),
                    "二维码占用失败 retcode=${panda.optInt("retcode")} " +
                        "message=${panda.optString("message")}"
                )
            }
            panda.optJSONObject("data")?.optString("passport_qr_url").orEmpty()
        }
        val ticket = extractParam(passportUrl, "tk=")
        val tokenTypes = extractParam(passportUrl, "token_types=")
        for (confirm in listOf(false, true)) {
            val url = if (confirm) {
                "https://passport-api.mihoyo.com/account/ma-cn-passport/app/confirmQRLogin"
            } else {
                "https://passport-api.mihoyo.com/account/ma-cn-passport/app/scanQRLogin"
            }
            val json = postJson(
                url,
                JSONObject()
                    .put("ticket", ticket)
                    .put("token_types", JSONArray().put(tokenTypes)),
                mapOf(
                    "x-rpc-app_id" to "bll8iq97cem8",
                    "x-rpc-device_id" to deviceId,
                    "Cookie" to "stoken=${account.accessKey};mid=${account.mid}"
                )
            )
            if (json.optInt("retcode") != 0) {
                return ConfirmResult(
                    false,
                    json.optInt("retcode"),
                    (if (confirm) "确认登录失败" else "扫码登录失败") +
                        " retcode=${json.optInt("retcode")} message=${json.optString("message")}"
                )
            }
        }
        return ConfirmResult(true, 0, "扫码成功")
    }

    // ---------- 崩坏3 B服 ----------

    suspend fun biliLogin(
        user: String,
        password: String,
        geetest: Triple<String, String, String>? = null
    ): BiliLoginResult = io {
        val device = BiliDevice.random()
        val rsa = biliPost(device, "/api/client/rsa", device.baseParams())
        val publicKey = rsa.optString("rsa_key")
        val hash = rsa.optString("hash")
        if (publicKey.isBlank()) throw IllegalStateException("B服接口未返回 RSA 公钥")
        val params = device.baseParams()
        val (gtUser, challenge, validate) = geetest ?: Triple("", "", "")
        params["gt_user_id"] = gtUser
        params["challenge"] = challenge
        params["validate"] = validate
        params["seccode"] = if (validate.isEmpty()) "" else "$validate|jordan"
        params["captcha_type"] = "1"
        params["user_id"] = user
        params["pwd"] = rsaEncryptBase64("$hash$password", publicKey)
        val json = biliPost(device, "/api/client/login", params)
        val code = json.optInt("code", -1)
        if (code != 0) {
            return@io BiliLoginResult(code, json.optString("message", "B服登录失败"))
        }
        val uid = json.optLong("uid").toString()
        val accessKey = json.optString("access_key")
        val name = runCatching {
            val infoParams = device.baseParams()
            infoParams["uid"] = uid
            infoParams["access_key"] = accessKey
            infoParams["channel_id"] = "1"
            biliPost(device, "/api/client/user.info", infoParams).optString("uname")
        }.getOrDefault("")
        BiliLoginResult(
            code = 0,
            message = "",
            account = Account(uid, name, "崩坏3B服", "", accessKey, "")
        )
    }

    suspend fun biliCaptcha(): Triple<String, String, String> = io {
        val device = BiliDevice.random()
        val json = biliPost(device, "/api/client/start_captcha", device.baseParams())
        Triple(
            json.optString("gt_user_id"),
            json.optString("gt"),
            json.optString("challenge")
        )
    }

    private fun confirmBh3Bili(account: Account, qr: GameQr): ConfirmResult {
        val settings = store.settings
        val dispatch = when {
            settings.bh3Dispatch.isNotBlank() -> settings.bh3Dispatch
            settings.allowV6qbbDispatch -> getText("https://api.v6qbb.cloud/get_bh3_bilibili_oa")
            else -> return ConfirmResult(
                false, -1,
                "未配置 B服 dispatch，且未允许请求 api.v6qbb.cloud（设置中可开启）"
            )
        }
        if (takePendingPassportUrl(qr.ticket) != null) {
            AppLogger.log("B服确认：二维码已占用，跳过重复 scanCheck")
        } else {
            val scan = postJson(
                "https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/scan",
                JSONObject()
                    .put("app_id", "1")
                    .put("device", "0000000000000000")
                    .put("ticket", qr.ticket)
                    .put("ts", System.currentTimeMillis() / 1000)
            )
            if (scan.optInt("retcode") != 0) {
                return ConfirmResult(
                    false, scan.optInt("retcode"),
                    "B服扫码检查失败 retcode=${scan.optInt("retcode")} " +
                        "message=${scan.optString("message")}"
                )
            }
        }
        val externalBody = JSONObject()
            .put("device", "0000000000000000")
            .put("app_id", 1)
            .put("channel_id", 14)
            .put(
                "data",
                JSONObject()
                    .put("access_key", account.accessKey)
                    .put("uid", account.uid.toLongOrNull() ?: 0)
                    .toString()
            )
        externalBody.put("sign", bh3Sign(externalBody))
        val external = postJson(
            "https://api-sdk.mihoyo.com/bh3_cn/combo/granter/login/v2/login",
            externalBody
        )
        if (external.optInt("retcode") != 0) {
            return ConfirmResult(false, external.optInt("retcode"), "B服外部登录失败：$external")
        }
        val data = external.optJSONObject("data") ?: JSONObject()
        val openId = data.optString("open_id")
        val comboToken = data.optString("combo_token")
        val comboId = data.optString("combo_id")
        val raw = JSONObject()
            .put("heartbeat", false)
            .put("open_id", openId)
            .put("device_id", "0000000000000000")
            .put("app_id", "1")
            .put("channel_id", "14")
            .put("combo_token", comboToken)
            .put("asterisk_name", account.name)
            .put("combo_id", comboId)
            .put("account_type", "2")
        val ext = JSONObject().put(
            "data", JSONObject()
                .put("accountType", "2")
                .put("accountID", "")
                .put("c", openId)
                .put("accountToken", comboToken)
                .put("dispatch", dispatch)
        )
        val confirm = postJson(
            "https://api-sdk.mihoyo.com/bh3_cn/combo/panda/qrcode/confirm",
            JSONObject()
                .put("device", "0000000000000000")
                .put("app_id", 1)
                .put("ts", System.currentTimeMillis() / 1000)
                .put("ticket", qr.ticket)
                .put(
                    "payload", JSONObject()
                        .put("proto", "Combo")
                        .put("raw", raw.toString())
                        .put("ext", ext.toString())
                )
        )
        val code = confirm.optInt("retcode")
        return ConfirmResult(code == 0, code, if (code == 0) "扫码成功" else "B服确认失败")
    }

    // ---------- 鸣潮 / 库街区 ----------

    suspend fun kuroSendSms(phone: String, geetestJson: String) = io {
        val json = kuroPost(
            "https://api.kurobbs.com/user/getSmsCode",
            null,
            mapOf("mobile" to phone, "geeTestData" to geetestJson)
        )
        if (!json.optBoolean("success")) {
            throw IllegalStateException("获取验证码失败：${json.optString("msg")}")
        }
    }

    suspend fun kuroLogin(phone: String, code: String): Account = io {
        val json = kuroPost(
            "https://api.kurobbs.com/user/sdkLogin",
            null,
            mapOf("mobile" to phone, "code" to code)
        )
        if (json.optInt("code") != 200) {
            throw IllegalStateException("鸣潮登录失败：${json.optString("msg")}")
        }
        val data = json.optJSONObject("data") ?: JSONObject()
        val uid = data.optString("userId").ifBlank {
            data.optLong("userId").takeIf { it != 0L }?.toString().orEmpty()
        }
        val token = data.optString("token")
        val info = kuroPost(
            "https://api.kurobbs.com/user/mineV2",
            token,
            mapOf("otherUserId" to uid)
        )
        val name = info.optJSONObject("data")
            ?.optJSONObject("mine")
            ?.optString("userName")
            .orEmpty()
        Account(uid, name, "鸣潮官服", "", token, "")
    }

    suspend fun kuroSendScanSms(account: Account) = io {
        kuroPost(
            "https://api.kurobbs.com/user/sms/scanSms",
            account.accessKey,
            mapOf("geeTestData" to "")
        )
        Unit
    }

    private fun confirmKuro(
        account: Account,
        qr: GameQr,
        autoLogin: Boolean,
        smsCode: String
    ): ConfirmResult {
        if (smsCode.isBlank()) {
            val role = kuroPost(
                "https://api.kurobbs.com/user/auth/roleInfos",
                account.accessKey,
                mapOf("qrCode" to qr.ticket)
            )
            val code = role.optInt("code", -1)
            if (code != 200) {
                return ConfirmResult(false, code, role.optString("msg", "鸣潮扫码检查失败"))
            }
        }
        val json = kuroPost(
            "https://api.kurobbs.com/user/auth/scanLogin",
            account.accessKey,
            mapOf(
                "autoLogin" to autoLogin.toString(),
                "qrCode" to qr.ticket,
                "id" to "",
                "verifyCode" to smsCode
            )
        )
        val code = json.optInt("code", -1)
        return ConfirmResult(
            success = code == 200,
            code = code,
            message = if (code == 200) "鸣潮扫码成功" else json.optString("msg", "鸣潮确认失败"),
            needSms = code == 2240
        )
    }

    suspend fun confirm(
        account: Account,
        qr: GameQr,
        autoLogin: Boolean,
        smsCode: String = ""
    ): ConfirmResult = io {
        AppLogger.log("开始确认登录 game=${qr.gameName} account=${account.name} type=${account.type}")
        val result = when {
            qr.gameId == 152 || account.type == "鸣潮官服" ->
                confirmKuro(account, qr, autoLogin, smsCode)
            account.type == "崩坏3B服" -> confirmBh3Bili(account, qr)
            else -> confirmOfficial(account, qr)
        }
        AppLogger.log("确认登录结果 success=${result.success} code=${result.code} msg=${result.message}")
        result
    }

    // ---------- 直播链接解析 ----------

    suspend fun resolveLive(input: String, preferredPlatform: String? = null): LiveTarget = io {
        val shareUrl = extractUrl(input)
        var finalUrl = shareUrl ?: input.trim()
        var html = ""
        if (shareUrl != null) {
            val followed = followRedirects(shareUrl)
            finalUrl = followed.first
            html = followed.second
        }
        val combined = "$input\n$finalUrl\n$html"
        val platform = preferredPlatform ?: when {
            combined.contains("bilibili.com") || combined.contains("b23.tv") -> "bilibili"
            else -> "douyin"
        }
        AppLogger.log("解析直播分享 platform=$platform finalUrl=${finalUrl.take(160)}")
        if (platform == "bilibili") {
            val roomId = extractBiliRoomId(combined)
                ?: throw IllegalArgumentException("未能从分享内容中解析 B站直播间 ID")
            resolveBilibili(roomId)
        } else {
            val roomId = extractDouyinRoomId(combined)
            resolveDouyin(roomId, html)
        }
    }

    private fun resolveDouyin(roomId: String?, initialHtml: String): LiveTarget {
        val cookie = store.settings.douyinCookie
        val candidates = linkedSetOf<String>()
        extractFlvUrls(initialHtml).forEach(candidates::add)
        var resolvedRoomId = roomId.orEmpty()
        if (resolvedRoomId.isNotBlank()) {
            val page = getText(
                "https://live.douyin.com/$resolvedRoomId",
                mapOf(
                    "User-Agent" to WEB_UA,
                    "Accept" to "text/html,application/xhtml+xml",
                    "Referer" to "https://live.douyin.com/"
                ) + if (cookie.isNotBlank()) mapOf("Cookie" to cookie) else emptyMap()
            )
            extractFlvUrls(page).forEach(candidates::add)
            if (resolvedRoomId.isBlank()) {
                resolvedRoomId = extractDouyinRoomId(page).orEmpty()
            }
        }
        if (candidates.isEmpty() && resolvedRoomId.isNotBlank()) {
            // enter 接口作为兜底；无签名时可能返回空响应。
            val url = "https://live.douyin.com/webcast/room/web/enter/" +
                "?aid=6383&app_name=douyin_web&live_id=1&device_platform=web" +
                "&browser_language=zh-CN&browser_platform=Win32&browser_name=Edge" +
                "&browser_version=139.0.0.0&is_need_double_stream=false&web_rid=$resolvedRoomId"
            val text = getText(
                url,
                mapOf(
                    "User-Agent" to WEB_UA,
                    "Referer" to "https://live.douyin.com/$resolvedRoomId",
                    "Accept" to "application/json, text/plain, */*"
                ) + if (cookie.isNotBlank()) mapOf("Cookie" to cookie) else emptyMap()
            )
            val json = runCatching { JSONObject(text) }.getOrNull()
            val streamUrl = json?.optJSONObject("data")
                ?.optJSONArray("data")?.optJSONObject(0)
                ?.optJSONObject("stream_url")
            val streamDataText = streamUrl?.optJSONObject("pull_datas")
                ?.let { pull ->
                    pull.keys().asSequence().firstOrNull()
                        ?.let { pull.optJSONObject(it)?.optString("stream_data") }
                }
                ?: streamUrl?.optJSONObject("live_core_sdk_data")
                    ?.optJSONObject("pull_data")?.optString("stream_data")
            val flv = streamDataText
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?.optJSONObject("data")?.optJSONObject("origin")
                ?.optJSONObject("main")?.optString("flv")
            if (!flv.isNullOrBlank()) candidates += flv
        }
        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "未能解析抖音拉流地址（可能未开播、分享链接已失效或被风控；可在设置中填写抖音 Cookie）"
            )
        }
        val sorted = candidates.sortedBy {
            when {
                it.contains("origin") -> 0
                it.contains("_hd") -> 1
                else -> 2
            }
        }
        AppLogger.log("抖音直播解析成功 room=$resolvedRoomId urls=${sorted.size}")
        return LiveTarget("douyin", resolvedRoomId, sorted)
    }

    private fun resolveBilibili(roomId: String): LiveTarget {
        val init = getJson(
            "https://api.live.bilibili.com/room/v1/Room/room_init?id=$roomId",
            mapOf("User-Agent" to WEB_UA)
        )
        when (init.optInt("code")) {
            60004 -> throw IllegalStateException("B站直播间不存在")
            0 -> Unit
            else -> throw IllegalStateException("B站直播间接口异常 code=${init.optInt("code")}")
        }
        val data = init.optJSONObject("data") ?: JSONObject()
        if (data.optInt("live_status") != 1) {
            throw IllegalStateException("B站直播间未开播")
        }
        val realId = data.optLong("room_id")
        val playUrl = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
            "?codec=0&format=0,2&only_audio=0&only_video=0&protocol=0,1&qn=10000&room_id=$realId"
        val play = getJson(playUrl, mapOf("User-Agent" to WEB_UA))
        val urls = mutableListOf<String>()
        val streams = play.optJSONObject("data")
            ?.optJSONObject("playurl_info")
            ?.optJSONObject("playurl")
            ?.optJSONArray("stream")
        if (streams != null) {
            for (i in 0 until streams.length()) {
                val formats = streams.optJSONObject(i)?.optJSONArray("format") ?: continue
                for (j in 0 until formats.length()) {
                    val format = formats.optJSONObject(j) ?: continue
                    if (format.optString("format_name") != "flv") continue
                    val codecs = format.optJSONArray("codec") ?: continue
                    for (k in 0 until codecs.length()) {
                        val codec = codecs.optJSONObject(k) ?: continue
                        val infos = codec.optJSONArray("url_info") ?: continue
                        for (m in 0 until infos.length()) {
                            val info = infos.optJSONObject(m) ?: continue
                            val url = info.optString("host") +
                                codec.optString("base_url") +
                                info.optString("extra")
                            if (url.isNotBlank()) urls += url
                        }
                    }
                }
            }
        }
        if (urls.isEmpty()) throw IllegalStateException("未能解析 B站 FLV 拉流地址")
        AppLogger.log("B站直播解析成功 room=$realId urls=${urls.size}")
        return LiveTarget("bilibili", realId.toString(), urls.distinct())
    }

    private fun followRedirects(startUrl: String): Pair<String, String> {
        var current = startUrl
        repeat(8) {
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/json")
                .build()
            noRedirectClient.newCall(request).execute().use { response ->
                val location = response.header("Location")
                if (response.code in 300..399 && !location.isNullOrBlank()) {
                    current = response.request.url.resolve(location)?.toString() ?: location
                    return@repeat
                }
                val body = response.body?.string().orEmpty()
                return current to body
            }
        }
        return current to ""
    }

    private fun extractUrl(text: String): String? {
        val regex = Regex("""https?://[^\s"'<>，。；;]+""")
        return regex.find(text)?.value?.trimEnd(')', ']', '}', '。')
    }

    private fun extractDouyinRoomId(text: String): String? {
        val patterns = listOf(
            Regex("""live_web_rid=(\d+)"""),
            Regex("""web_rid=(\d+)"""),
            Regex("""room_id=(\d+)"""),
            Regex("""live\.douyin\.com/(\d+)"""),
            Regex("""douyin\.com/live/(\d+)"""),
            Regex("""douyin\.com/follow/live/(\d+)"""),
            Regex("""douyin\.com/root/live/(\d+)"""),
            Regex("""douyin\.com/(?:[^/?#]+/)*live/(\d+)"""),
            Regex(""""roomId"\s*:\s*"?(\d+)"""),
            Regex(""""room_id"\s*:\s*"?(\d+)"""),
            Regex(""""web_rid"\s*:\s*"?(\d+)""")
        )
        for (pattern in patterns) {
            pattern.find(text)?.groupValues?.getOrNull(1)?.let { return it }
        }
        val trimmed = text.trim()
        return trimmed.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun extractBiliRoomId(text: String): String? {
        val patterns = listOf(
            Regex("""live\.bilibili\.com/(\d+)"""),
            Regex("""room_id=(\d+)"""),
            Regex(""""room_id"\s*:\s*"?(\d+)""")
        )
        for (pattern in patterns) {
            pattern.find(text)?.groupValues?.getOrNull(1)?.let { return it }
        }
        val trimmed = text.trim()
        return trimmed.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun extractFlvUrls(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val normalized = html
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .replace("\\/", "/")
        val urls = linkedSetOf<String>()
        listOf("https://", "http://").forEach { scheme ->
            normalized.split(scheme).drop(1).forEach { part ->
                val end = part.indexOfFirst { it == '"' || it == '\\' || it.isWhitespace() }
                if (end > 0) {
                    val candidate = scheme + part.substring(0, end)
                    if (candidate.contains(".flv")) urls += candidate
                }
            }
        }
        return urls.toList()
    }

    // ---------- HTTP helpers ----------

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun getJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject {
        val text = getText(url, headers)
        return runCatching { JSONObject(text) }
            .getOrElse { throw IllegalStateException("接口返回非 JSON：${text.take(200)}") }
    }

    private fun getText(url: String, headers: Map<String, String> = emptyMap()): String {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            AppLogger.log("GET ${url.take(120)} HTTP ${response.code} len=${text.length}")
            if (!response.isSuccessful) {
                throw IllegalStateException("请求失败 HTTP ${response.code}：${text.take(200)}")
            }
            return text
        }
    }

    private fun postJson(
        url: String,
        body: JSONObject,
        headers: Map<String, String> = emptyMap()
    ): JSONObject {
        val builder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        headers.forEach { (k, v) -> builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            AppLogger.log("POST ${url.take(120)} HTTP ${response.code} body=${text.take(200)}")
            return runCatching { JSONObject(text) }
                .getOrElse { throw IllegalStateException("接口返回非 JSON：${text.take(200)}") }
        }
    }

    private fun kuroPost(
        url: String,
        token: String?,
        form: Map<String, String>
    ): JSONObject {
        val body = FormBody.Builder().apply {
            form.forEach { (k, v) -> add(k, v) }
        }.build()
        val builder = Request.Builder()
            .url(url)
            .post(body)
            .header("devCode", store.devCode)
            .header("source", "android")
            .header("version", "2.5.0")
            .header("versionCode", "2500")
        if (!token.isNullOrBlank()) builder.header("token", token)
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            AppLogger.log("kuro $url HTTP ${response.code} body=${text.take(200)}")
            return runCatching { JSONObject(text) }
                .getOrElse { throw IllegalStateException("库街区接口返回非 JSON") }
        }
    }

    private fun biliPost(
        device: BiliDevice,
        path: String,
        params: Map<String, String>
    ): JSONObject {
        val sorted = params.toSortedMap()
        val signSource = sorted.values.joinToString("") + BILI_SIGN_KEY
        val sign = md5Hex(signSource)
        val bodyText = buildString {
            sorted.forEach { (key, value) ->
                append(key).append('=')
                append(if (key == "pwd") urlEncode(value) else value)
                append('&')
            }
            append("sign=").append(sign)
        }
        val request = Request.Builder()
            .url(BILI_BASE + path)
            .post(bodyText.toRequestBody(FORM_MEDIA_TYPE))
            .header("User-Agent", "Mozilla/5.0 BSGameSDK")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            AppLogger.log("bili $path HTTP ${response.code} body=${text.take(200)}")
            return runCatching { JSONObject(text) }
                .getOrElse { throw IllegalStateException("B服接口返回非 JSON") }
        }
    }

    private data class BiliDevice(
        val buvid: String,
        val androidId: String,
        val mac: String,
        val imei: String,
        val udid: String
    ) {
        fun baseParams(): MutableMap<String, String> {
            val now = System.currentTimeMillis().toString()
            return linkedMapOf(
                "operators" to "5",
                "merchant_id" to "590",
                "isRoot" to "0",
                "domain_switch_count" to "0",
                "sdk_type" to "1",
                "sdk_log_type" to "1",
                "timestamp" to now,
                "client_timestamp" to now,
                "support_abis" to "arm64-v8a,armeabi-v7a,armeabi",
                "access_key" to "",
                "sdk_ver" to "3.4.2",
                "oaid" to "",
                "dp" to "1280*720",
                "original_domain" to "",
                "imei" to imei,
                "version" to "1",
                "udid" to udid,
                "apk_sign" to "4502a02a00395dec05a4134ad593224d",
                "platform_type" to "3",
                "old_buvid" to buvid,
                "cur_buvid" to buvid,
                "android_id" to androidId,
                "fingerprint" to "",
                "mac" to mac,
                "server_id" to "378",
                "domain" to "line1-sdk-center-login-sh.biligame.net",
                "app_id" to "180",
                "version_code" to "510",
                "net" to "4",
                "pf_ver" to "12",
                "c" to "1",
                "brand" to "Android",
                "channel_id" to "1",
                "uid" to "",
                "game_id" to "180",
                "ver" to "6.1.0",
                "model" to "Android"
            )
        }

        companion object {
            fun random(): BiliDevice {
                val random = SecureRandom()
                fun hex(length: Int): String {
                    val chars = "0123456789ABCDEF"
                    return buildString {
                        repeat(length) { append(chars[random.nextInt(chars.length)]) }
                    }
                }
                val mac = (0 until 6).joinToString(":") { index ->
                    val value = if (index == 0) {
                        (random.nextInt(256) and 0xFE) or 0x02
                    } else {
                        random.nextInt(256)
                    }
                    "%02X".format(value)
                }
                return BiliDevice(
                    buvid = "XZ" + hex(32),
                    androidId = hex(16).lowercase(),
                    mac = mac,
                    imei = buildString { repeat(15) { append(random.nextInt(10)) } },
                    udid = "XX" + hex(32)
                )
            }
        }
    }

    companion object {
        // 占用（ScannerService）与确认（ConfirmActivity）是不同 ApiClient 实例，
        // device_id 和已占用结果必须进程内共享，否则确认时会重复 scan 同一 ticket，
        // 被服务器判为已被使用。
        private val sharedDeviceId: String = UUID.randomUUID().toString()
        private val pendingPassportUrls = mutableMapOf<String, String>()

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val FORM_MEDIA_TYPE =
            "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
        private const val BILI_BASE = "https://line1-sdk-center-login-sh.biligame.net"
        private const val BILI_SIGN_KEY = "dbf8f1b4496f430b8a3c0f436a35b931"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private fun extractParam(url: String, key: String): String =
            url.substringAfter(key, "").substringBefore('&').substringBefore('#')

        private fun md5Hex(value: String): String =
            MessageDigest.getInstance("MD5")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~")

        private fun rsaEncryptBase64(message: String, publicKeyPem: String): String {
            val base64 = publicKeyPem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace("\\s".toRegex(), "")
            val key = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(Base64.decode(base64, Base64.DEFAULT)))
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return Base64.encodeToString(
                cipher.doFinal(message.toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP
            )
        }

        private fun bh3Sign(body: JSONObject): String {
            val pairs = body.keys().asSequence()
                .filter { it != "sign" }
                .map { key ->
                    val value = body.opt(key)
                    key to if (value is String) value else value.toString()
                }
                .sortedBy { it.first }
                .joinToString("&") { "${it.first}=${it.second}" }
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(
                SecretKeySpec(
                    "0ebc517adb1b62c6b408df153331f9aa".toByteArray(Charsets.UTF_8),
                    "HmacSHA256"
                )
            )
            return mac.doFinal(pairs.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}
