package com.braycep.mhyscanner

import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 与 PC 端 crates/mhy-core/src/backup.rs 完全相同的跨端备份协议：
 * PBKDF2-HMAC-SHA256 + AES-256-GCM，JSON 信封。
 */
object BackupCrypto {
    private const val MAGIC = "MHY_SCANNER_ACCOUNT_BACKUP"
    private const val VERSION = 1
    private const val ITERATIONS = 310_000

    fun encrypt(payload: BackupPayload, password: String): String {
        require(password.length >= 8) { "导出密码至少需要 8 个字符" }
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(deriveKey(password, salt, ITERATIONS), "AES"),
            GCMParameterSpec(128, nonce)
        )
        val ciphertext = cipher.doFinal(payload.toJson().toString().toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("magic", MAGIC)
            .put("version", VERSION)
            .put("created_at", System.currentTimeMillis() / 1000)
            .put(
                "kdf", JSONObject()
                    .put("name", "PBKDF2-HMAC-SHA256")
                    .put("iterations", ITERATIONS)
                    .put("salt", encode(salt))
            )
            .put(
                "cipher", JSONObject()
                    .put("name", "AES-256-GCM")
                    .put("nonce", encode(nonce))
            )
            .put("ciphertext", encode(ciphertext))
            .toString(2)
    }

    fun parseImport(content: String, password: String): BackupPayload {
        val root = runCatching { JSONObject(content) }
            .getOrElse { throw IllegalArgumentException("导入文件不是有效 JSON") }
        if (root.optString("magic") == MAGIC) {
            return decrypt(root, password)
        }
        return parseLegacyPcConfig(root)
    }

    private fun decrypt(root: JSONObject, password: String): BackupPayload {
        if (root.optInt("version") != VERSION) {
            throw IllegalArgumentException("不支持的备份格式或版本")
        }
        val kdf = root.optJSONObject("kdf")
            ?: throw IllegalArgumentException("备份缺少 KDF 参数")
        val cipherInfo = root.optJSONObject("cipher")
            ?: throw IllegalArgumentException("备份缺少加密参数")
        if (kdf.optString("name") != "PBKDF2-HMAC-SHA256" ||
            cipherInfo.optString("name") != "AES-256-GCM"
        ) {
            throw IllegalArgumentException("不支持的备份加密算法")
        }
        val iterations = kdf.optInt("iterations")
        require(iterations in 10_000..2_000_000) { "备份 KDF 参数异常" }
        val salt = decode(kdf.optString("salt"))
        val nonce = decode(cipherInfo.optString("nonce"))
        require(salt.size == 16 && nonce.size == 12) { "备份加密参数损坏" }
        val ciphertext = decode(root.optString("ciphertext"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(deriveKey(password, salt, iterations), "AES"),
            GCMParameterSpec(128, nonce)
        )
        val plain = runCatching { cipher.doFinal(ciphertext) }
            .getOrElse { throw IllegalArgumentException("密码错误或备份文件已损坏") }
        val payloadJson = JSONObject(String(plain, Charsets.UTF_8))
        if (payloadJson.optInt("version") != VERSION) {
            throw IllegalArgumentException("不支持的备份内容版本")
        }
        return BackupPayload.fromJson(payloadJson)
    }

    private fun parseLegacyPcConfig(root: JSONObject): BackupPayload {
        val array = root.optJSONArray("account")
            ?: throw IllegalArgumentException("既不是加密备份，也不是 PC 版 userinfo.json 配置")
        val accounts = buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { add(Account.fromJson(it)) }
            }
        }
        if (accounts.any { it.accessKey.startsWith("dpapi:") }) {
            throw IllegalArgumentException(
                "该 PC 配置中的令牌由 Windows DPAPI 加密，无法直接导入；请在 PC 端使用“导出账号”生成加密备份"
            )
        }
        val last = root.optInt("last_account", 0)
        val selected = accounts.getOrNull(last - 1)
        return BackupPayload(
            accounts = accounts,
            settings = AppSettings(
                autoLogin = root.optBoolean("auto_login", true),
                autoExit = root.optBoolean("auto_exit", false),
                allowV6qbbDispatch = root.optBoolean("allow_v6qbb_dispatch", false),
                bh3Dispatch = root.optString("bh3_dispatch"),
                douyinCookie = root.optString("douyin_cookie"),
                screenScanIntervalMs = root.optLong("screen_scan_interval_ms", 220).coerceIn(50, 5000)
            ),
            selectedType = selected?.type.orEmpty(),
            selectedUid = selected?.uid.orEmpty()
        )
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
    }

    private fun encode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decode(value: String): ByteArray =
        runCatching { Base64.decode(value, Base64.DEFAULT) }
            .getOrElse { throw IllegalArgumentException("备份文件已损坏") }
}
