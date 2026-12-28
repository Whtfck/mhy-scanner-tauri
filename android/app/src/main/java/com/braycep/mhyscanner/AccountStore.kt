package com.braycep.mhyscanner

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 账号令牌只以 Android Keystore AES-GCM 密文落盘；明文仅在进程内短暂存在。
 */
class AccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("scanner_store", Context.MODE_PRIVATE)

    var accounts: List<Account>
        get() {
            val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
            return runCatching {
                val array = JSONArray(decrypt(raw))
                buildList {
                    for (i in 0 until array.length()) {
                        array.optJSONObject(i)?.let { add(Account.fromJson(it)) }
                    }
                }
            }.getOrElse {
                AppLogger.log("读取账号失败：${it.message}")
                emptyList()
            }
        }
        set(value) {
            val array = JSONArray()
            value.forEach { array.put(it.toJson()) }
            prefs.edit().putString(KEY_ACCOUNTS, encrypt(array.toString())).apply()
        }

    var settings: AppSettings
        get() {
            val raw = prefs.getString(KEY_SETTINGS, null) ?: return AppSettings()
            return runCatching { AppSettings.fromJson(JSONObject(decrypt(raw))) }
                .getOrDefault(AppSettings())
        }
        set(value) {
            AppLogger.enabled = value.logEnabled
            prefs.edit().putString(KEY_SETTINGS, encrypt(value.toJson().toString())).apply()
        }

    var selectedKey: String?
        get() = prefs.getString(KEY_SELECTED, null)
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_SELECTED) else putString(KEY_SELECTED, value)
            }.apply()
        }

    var devCode: String
        get() {
            prefs.getString(KEY_DEV_CODE, null)?.let { return it }
            val created = java.util.UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEV_CODE, created).apply()
            return created
        }
        set(value) = prefs.edit().putString(KEY_DEV_CODE, value).apply()

    fun upsert(account: Account): Boolean {
        val current = accounts.toMutableList()
        val index = current.indexOfFirst { it.key == account.key }
        val added = index < 0
        if (added) current += account else current[index] = account
        accounts = current
        selectedKey = account.key
        return added
    }

    fun delete(account: Account) {
        accounts = accounts.filterNot { it.key == account.key }
        if (selectedKey == account.key) selectedKey = accounts.firstOrNull()?.key
        val current = settings
        current.defaultAccounts.entries.removeAll { it.value == account.key }
        current.liveRows.forEach { if (it.accountKey == account.key) it.accountKey = "" }
        if (current.screenAccountKey == account.key) current.screenAccountKey = ""
        settings = current
    }

    /** 清理指向不存在账号的默认/直播行/屏幕选择（导入后调用） */
    fun pruneSettings() {
        val keys = accounts.map { it.key }.toSet()
        val current = settings
        current.defaultAccounts.entries.removeAll { it.value !in keys }
        current.liveRows.forEach { if (it.accountKey !in keys) it.accountKey = "" }
        if (current.screenAccountKey !in keys) current.screenAccountKey = ""
        settings = current
    }

    fun importPayload(
        payload: BackupPayload,
        replace: Boolean,
        importSettings: Boolean
    ): Pair<Int, Int> {
        val current = if (replace) mutableListOf() else accounts.toMutableList()
        var added = 0
        var updated = 0
        payload.accounts.forEach { incoming ->
            val index = current.indexOfFirst { it.key == incoming.key }
            if (index >= 0) {
                current[index] = incoming
                updated++
            } else {
                current += incoming
                added++
            }
        }
        accounts = current
        if (importSettings) {
            // 旧备份无默认账号/直播行字段时保留本机现有值，不被空值冲掉
            val local = settings
            val incoming = payload.settings
            if (incoming.defaultAccounts.isEmpty()) {
                incoming.defaultAccounts = local.defaultAccounts
            }
            if (incoming.liveRows.isEmpty()) incoming.liveRows = local.liveRows
            if (incoming.screenAccountKey.isBlank()) {
                incoming.screenAccountKey = local.screenAccountKey
            }
            settings = incoming
        }
        pruneSettings()
        val selected = current.firstOrNull {
            it.type == payload.selectedType && it.uid == payload.selectedUid
        }
        selectedKey = selected?.key ?: current.firstOrNull()?.key
        return added to updated
    }

    fun exportPayload(): BackupPayload {
        val all = accounts
        val selected = all.firstOrNull { it.key == selectedKey }
        return BackupPayload(
            accounts = all,
            settings = settings,
            selectedType = selected?.type.orEmpty(),
            selectedUid = selected?.uid.orEmpty()
        )
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val bytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val parts = stored.split(':', limit = 2)
        require(parts.size == 2) { "密文格式错误" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(128, Base64.decode(parts[0], Base64.DEFAULT))
        )
        return String(
            cipher.doFinal(Base64.decode(parts[1], Base64.DEFAULT)),
            Charsets.UTF_8
        )
    }

    companion object {
        private const val KEY_ALIAS = "mhy_scanner_account_store_v1"
        private const val KEY_ACCOUNTS = "accounts_encrypted"
        private const val KEY_SETTINGS = "settings_encrypted"
        private const val KEY_SELECTED = "selected_account_key"
        private const val KEY_DEV_CODE = "kuro_dev_code"
    }
}
