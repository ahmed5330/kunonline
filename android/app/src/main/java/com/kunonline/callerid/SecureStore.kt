package com.kunonline.callerid

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecureStore {
    private const val KEY_ALIAS = "kun_online_caller_cache_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    @Volatile private var cachedKey: SecretKey? = null

    @Synchronized
    private fun secretKey(): SecretKey {
        cachedKey?.let { return it }
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let {
            cachedKey = it
            return it
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey().also { cachedKey = it }
    }

    private fun isPermanentCorruption(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is AEADBadTagException || current is BadPaddingException || current is IllegalArgumentException) {
                return true
            }
            current = current.cause
        }
        return false
    }

    fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val encrypted = Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        return "$iv.$encrypted"
    }

    fun decrypt(value: String?): String? = decryptDetailed(value).first

    private fun decryptDetailed(value: String?): Pair<String?, Boolean> {
        if (value.isNullOrBlank()) return null to false
        val parts = value.split('.', limit = 2)
        if (parts.size != 2) return null to true
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8) to false
        } catch (error: Throwable) {
            // Only treat cryptographic tag/format errors as permanent corruption;
            // transient Keystore/TEE contention must never wipe a valid session.
            null to isPermanentCorruption(error)
        }
    }

    fun put(context: Context, prefsName: String, key: String, value: String?) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        if (value == null) {
            prefs.edit().remove(key).apply()
            return
        }
        runCatching { encrypt(value) }
            .onSuccess { prefs.edit().putString(key, it).apply() }
            .onFailure { prefs.edit().remove(key).apply() }
    }

    fun get(context: Context, prefsName: String, key: String): String? {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val raw = runCatching { prefs.getString(key, null) }.getOrElse {
            prefs.edit().remove(key).apply()
            null
        }
        if (raw == null) return null
        val (decrypted, corrupted) = decryptDetailed(raw)
        if (decrypted == null && corrupted) prefs.edit().remove(key).apply()
        return decrypted
    }
}
