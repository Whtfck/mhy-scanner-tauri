package com.braycep.mhyscanner

import org.json.JSONArray
import org.json.JSONObject

data class Account(
    val uid: String,
    val name: String,
    val type: String,
    val note: String = "",
    val accessKey: String,
    val mid: String = ""
) {
    val key: String get() = "$type\u0000$uid"

    fun toJson(): JSONObject = JSONObject()
        .put("uid", uid)
        .put("name", name)
        .put("type", type)
        .put("note", note)
        .put("access_key", accessKey)
        .put("mid", mid)

    companion object {
        fun fromJson(json: JSONObject): Account = Account(
            uid = json.optString("uid"),
            name = json.optString("name"),
            type = json.optString("type"),
            note = json.optString("note"),
            accessKey = json.optString("access_key"),
            mid = json.optString("mid")
        )
    }
}

data class LiveRowCfg(
    var url: String = "",
    /** 账号 key（type\u0000uid）；JSON 中写成 PC 兼容的 type|uid */
    var accountKey: String = ""
)

data class AppSettings(
    var autoLogin: Boolean = true,
    // 仅为旧备份兼容保留，界面不再提供自动退出/开机自启
    var autoExit: Boolean = false,
    var allowV6qbbDispatch: Boolean = false,
    var bh3Dispatch: String = "",
    var douyinCookie: String = "",
    var screenScanIntervalMs: Long = 220,
    var logEnabled: Boolean = true,
    /** 每游戏默认账号：游戏名 -> 账号 key（type\u0000uid），每游戏至多一个 */
    var defaultAccounts: MutableMap<String, String> = mutableMapOf(),
    /** 直播识别行（地址+账号），重启恢复 */
    var liveRows: MutableList<LiveRowCfg> = mutableListOf(),
    /** 屏幕扫码所选账号 key，空=按游戏用默认账号 */
    var screenAccountKey: String = ""
) {
    fun toJson(): JSONObject {
        val defaults = JSONObject()
        defaultAccounts.forEach { (game, key) -> defaults.put(game, keyToPipe(key)) }
        val rows = JSONArray()
        liveRows.forEach {
            rows.put(JSONObject().put("url", it.url).put("account_key", keyToPipe(it.accountKey)))
        }
        return JSONObject()
            .put("auto_login", autoLogin)
            .put("auto_exit", autoExit)
            .put("allow_v6qbb_dispatch", allowV6qbbDispatch)
            .put("bh3_dispatch", bh3Dispatch)
            .put("douyin_cookie", douyinCookie)
            .put("screen_scan_interval_ms", screenScanIntervalMs)
            .put("log_enabled", logEnabled)
            .put("default_accounts", defaults)
            .put("live_rows", rows)
            .put("screen_account_key", keyToPipe(screenAccountKey))
    }

    companion object {
        fun keyToPipe(key: String): String = key.replace('\u0000', '|')
        fun pipeToKey(value: String): String =
            if (value.contains('\u0000')) value else value.replaceFirst('|', '\u0000')

        fun fromJson(json: JSONObject?): AppSettings {
            if (json == null) return AppSettings()
            val defaults = mutableMapOf<String, String>()
            json.optJSONObject("default_accounts")?.let { obj ->
                obj.keys().forEach { game ->
                    val v = obj.optString(game)
                    if (v.isNotBlank()) defaults[game] = pipeToKey(v)
                }
            }
            val rows = mutableListOf<LiveRowCfg>()
            json.optJSONArray("live_rows")?.let { array ->
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let {
                        rows += LiveRowCfg(
                            url = it.optString("url"),
                            accountKey = pipeToKey(it.optString("account_key"))
                        )
                    }
                }
            }
            return AppSettings(
                autoLogin = json.optBoolean("auto_login", true),
                autoExit = json.optBoolean("auto_exit", false),
                allowV6qbbDispatch = json.optBoolean("allow_v6qbb_dispatch", false),
                bh3Dispatch = json.optString("bh3_dispatch"),
                douyinCookie = json.optString("douyin_cookie"),
                screenScanIntervalMs = json.optLong("screen_scan_interval_ms", 220).coerceIn(10, 5000),
                logEnabled = json.optBoolean("log_enabled", true),
                defaultAccounts = defaults,
                liveRows = rows,
                screenAccountKey = pipeToKey(json.optString("screen_account_key"))
            )
        }
    }
}

object Games {
    val all: List<Pair<Int, String>> = listOf(
        1 to "崩坏3", 4 to "原神", 8 to "星穹铁道", 12 to "绝区零", 152 to "鸣潮"
    )

    fun compatible(account: Account, gameId: Int): Boolean = when (account.type) {
        "鸣潮官服" -> gameId == 152
        "崩坏3B服" -> gameId == 1
        else -> gameId in listOf(1, 4, 8, 12)
    }

    fun gamesForAccount(account: Account): List<Pair<Int, String>> =
        all.filter { compatible(account, it.first) }
}

object LiveLink {
    /** 由地址识别直播平台：douyin / bilibili / null（无法识别） */
    fun detectPlatform(input: String): String? {
        val url = Regex("""https?://[^\s"'<>，。；;]+""").find(input)?.value ?: input.trim()
        return when {
            Regex("""live\.douyin\.com/\d+""").containsMatchIn(url) ||
                Regex("""douyin\.com/(?:[^/?#]+/)*live/\d+""").containsMatchIn(url) ||
                Regex("""[?&](?:live_)?web_rid=\d+""").containsMatchIn(url) ||
                url.contains("v.douyin.com/") -> "douyin"
            Regex("""live\.bilibili\.com/\d+""").containsMatchIn(url) ||
                url.contains("b23.tv/") -> "bilibili"
            else -> null
        }
    }

    fun platformLabel(input: String): String = when (detectPlatform(input)) {
        "douyin" -> "抖音"
        "bilibili" -> "B站"
        else -> "—"
    }
}

data class GameQr(
    val gameId: Int,
    val gameName: String,
    val ticket: String,
    val rawText: String
)

object QrParser {
    fun parse(text: String): GameQr? {
        val value = text.trim()
        if (value.contains("KURO")) {
            return GameQr(152, "鸣潮", value, value)
        }
        if (value.length < 85) return null
        val marker = value.substring(79, minOf(82, value.length))
        val (id, name) = when (marker) {
            "8F3" -> 1 to "崩坏3"
            "9E&" -> 4 to "原神"
            "8F%" -> 8 to "星穹铁道"
            "%BA" -> 12 to "绝区零"
            else -> return null
        }
        return GameQr(id, name, value.takeLast(24), value)
    }

    fun accountForGame(
        accounts: List<Account>,
        selectedKey: String?,
        gameId: Int
    ): Account? {
        val types = when (gameId) {
            152 -> listOf("鸣潮官服")
            1 -> listOf("官服", "崩坏3B服")
            else -> listOf("官服")
        }
        val selected = accounts.firstOrNull { it.key == selectedKey }
        if (selected != null && selected.type in types) return selected
        return accounts.firstOrNull { it.type in types }
    }
}

data class BackupPayload(
    val accounts: List<Account>,
    val settings: AppSettings,
    val selectedType: String = "",
    val selectedUid: String = ""
) {
    fun toJson(): JSONObject {
        val array = JSONArray()
        accounts.forEach { array.put(it.toJson()) }
        return JSONObject()
            .put("version", 1)
            .put("exported_at", System.currentTimeMillis() / 1000)
            .put("accounts", array)
            .put("settings", settings.toJson())
            .put("selected_type", selectedType)
            .put("selected_uid", selectedUid)
    }

    companion object {
        fun fromJson(json: JSONObject): BackupPayload {
            val array = json.optJSONArray("accounts") ?: JSONArray()
            val accounts = buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { add(Account.fromJson(it)) }
                }
            }
            return BackupPayload(
                accounts = accounts,
                settings = AppSettings.fromJson(json.optJSONObject("settings")),
                selectedType = json.optString("selected_type"),
                selectedUid = json.optString("selected_uid")
            )
        }
    }
}
