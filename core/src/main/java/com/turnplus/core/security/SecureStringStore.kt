// Перенесено из qWDTT (SpaceNeuroX/proxy-turn-vk-android), GPL-3.0. Адаптация: TURNPLUS Client.
package com.turnplus.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Шифрование строковых секретов через AndroidKeyStore: AES-256-GCM.
 * Формат хранения: v1:<b64iv>:<b64ct>.
 */
class SecureStringStore(context: Context) {
    private val appContext = context.applicationContext

    companion object {
        private const val TAG = "TurnPlusSecureStore"
        private const val KEY_ALIAS = "turnplus.settings.secrets"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val VERSION_PREFIX = "v1:"
        private const val MAX_CACHE_ENTRIES = 512

        /** Кэш расшифровки по шифротексту: убирает повторные Keystore IPC на частых чтениях DataStore. */
        private val decryptCache = ConcurrentHashMap<String, String>()
    }

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val encoded = VERSION_PREFIX +
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP) +
            ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        if (decryptCache.size > MAX_CACHE_ENTRIES) decryptCache.clear()
        decryptCache[encoded] = value
        return encoded
    }

    fun decrypt(value: String?): String? {
        if (value.isNullOrBlank() || !value.startsWith(VERSION_PREFIX)) return null
        decryptCache[value]?.let { return it }
        val payload = value.removePrefix(VERSION_PREFIX)
        val parts = payload.split(":", limit = 2)
        if (parts.size != 2) return null

        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(encrypted).toString(Charsets.UTF_8)
            if (decryptCache.size > MAX_CACHE_ENTRIES) decryptCache.clear()
            decryptCache[value] = plain
            plain
        }.getOrNull()
    }

    private fun getOrCreateKey(): SecretKey {
        synchronized(appContext) {
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            Log.d(TAG, "key not found, generating AES-256 key (first use)")
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            return generator.generateKey()
        }
    }
}
