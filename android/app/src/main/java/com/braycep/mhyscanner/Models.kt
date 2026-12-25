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

data class AppSettings(
    var autoLogin: Boolean = true,
    var autoExit: Boolean = false,
    var allowV6qbbDispatch: Boolean = false,
    var bh3Dispatch: String = "",
    var douyinCookie: String = "",
    var screenScanIntervalMs: Long = 220
) {
    fun toJson(): JSONObject = JSONObject()
        .put("auto_login", autoLogin)
        .put("auto_exit", autoExit)
        .put("allow_v6qbb_dispatch", allowV6qbbDispatch)
        .put("bh3_dispatch", bh3Dispatch)
        .put("douyin_cookie", douyinCookie)
        .put("screen_scan_interval_ms", screenScanIntervalMs)

    companion object {
        fun fromJson(json: JSONObject?): AppSettings {
            if (json == null) return AppSettings()
            return AppSettings(
                autoLogin = json.optBoolean("auto_login", true),
                autoExit = json.optBoolean("auto_exit", false),
                allowV6qbbDispatch = json.optBoolean("allow_v6qbb_dispatch", false),
                bh3Dispatch = json.optString("bh3_dispatch"),
                douyinCookie = json.optString("douyin_cookie"),
                screenScanIntervalMs = json.optLong("screen_scan_interval_ms", 220).coerceIn(50, 5000)
            )
        }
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
