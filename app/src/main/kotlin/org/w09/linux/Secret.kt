package org.w09.linux

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 账号字段的落盘加密。
 *
 * 为什么不用 EncryptedSharedPreferences：那要引 androidx.security-crypto，
 * 为一个字段加一条传递依赖，还得跟着它升 Jetpack 版本。AndroidKeyStore 是
 * 平台自带的，密钥生成在 TEE 里、永不导出，应用只持有一个句柄 —— 把
 * prefs.xml 拷走也解不开。minSdk 是 26，KeyGenParameterSpec 从 23 就有。
 *
 * 密文格式 `v1:<base64(iv || ciphertext)>`。没有前缀的是上一版留下的明文，
 * 读到就地加密回写，用户不必重输，之后明文不再出现。
 *
 * 密钥不可用时（极少数设备禁用了 keystore，或密钥被系统清掉）宁可丢掉这个
 * 字段，也不退回明文 —— 丢掉只是让用户重敲一次，退回明文则是长期泄露。
 */
object Secret {

    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "snowpath.prefs"
    private const val PREFIX = "v1:"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    /** GCM 的 IV 长度。AndroidKeyStore 固定给 12 字节，解密时按这个切。 */
    private const val IV_LEN = 12

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    fun get(p: SharedPreferences, field: String, def: String = ""): String {
        val raw = p.getString(field, null) ?: return def
        if (raw.isEmpty()) return def
        if (!raw.startsWith(PREFIX)) {
            // 旧版的明文：先加密回写，再把原文交还给界面，用户无感。
            put(p.edit(), field, raw).apply()
            return raw
        }
        return try {
            decrypt(raw.substring(PREFIX.length)) ?: def
        } catch (t: Throwable) {
            def
        }
    }

    /**
     * 这个字段现在能不能读出来。
     *
     * 用来区分「本来就没填」与「填过但解不开」—— 后者说明密钥已经不在了，
     * 输入框不该继续被锁住。上一版留下的明文算可读，下次 get 会自动升级。
     */
    fun readable(p: SharedPreferences, field: String): Boolean {
        val raw = p.getString(field, null) ?: return false
        if (raw.isEmpty()) return false
        if (!raw.startsWith(PREFIX)) return true
        return try {
            decrypt(raw.substring(PREFIX.length)) != null
        } catch (t: Throwable) {
            false
        }
    }

    fun put(e: SharedPreferences.Editor, field: String, value: String): SharedPreferences.Editor {
        if (value.isEmpty()) return e.remove(field)
        return try {
            e.putString(field, PREFIX + encrypt(value))
        } catch (t: Throwable) {
            e.remove(field)
        }
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    private fun decrypt(body: String): String? {
        val all = Base64.decode(body, Base64.NO_WRAP)
        if (all.size <= IV_LEN) return null
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, all, 0, IV_LEN))
        return String(c.doFinal(all, IV_LEN, all.size - IV_LEN), Charsets.UTF_8)
    }
}
