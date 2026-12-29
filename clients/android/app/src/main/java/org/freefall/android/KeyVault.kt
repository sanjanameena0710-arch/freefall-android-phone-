package org.freefall.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the user's Gemini API key encrypted at rest.
 *
 * The key is AES-GCM encrypted with a key held in the Android KeyStore
 * (hardware-backed on most phones), so the SharedPreferences file only
 * ever holds ciphertext. Nothing here throws: any keystore failure falls
 * back to plain on-device storage (still never backed up: the manifest
 * sets allowBackup=false) or to an empty key the user re-enters.
 * The key is never logged anywhere.
 */
object KeyVault {
    private const val ALIAS = "freefall_gemini_key_v1"
    private const val ENC_KEY = "gemini_key_enc"
    private const val PLAIN_KEY = "gemini_key"
    private const val GCM_TAG_BITS = 128

    fun save(context: Context, plain: String) {
        val trimmed = plain.trim()
        val prefs = context.getSharedPreferences("freefall", Context.MODE_PRIVATE)
        if (trimmed.isEmpty()) {
            prefs.edit().remove(ENC_KEY).remove(PLAIN_KEY).apply()
            return
        }
        val enc = runCatching { encrypt(trimmed) }.getOrNull()
        if (enc != null) {
            prefs.edit().putString(ENC_KEY, enc).remove(PLAIN_KEY).apply()
        } else {
            prefs.edit().putString(PLAIN_KEY, trimmed).apply()
        }
    }

    fun load(context: Context): String {
        val prefs = context.getSharedPreferences("freefall", Context.MODE_PRIVATE)
        val encStr = prefs.getString(ENC_KEY, null)
        if (!encStr.isNullOrEmpty()) {
            val dec = runCatching { decrypt(encStr) }.getOrNull()
            if (!dec.isNullOrEmpty()) return dec
            // Keystore key gone (lock-screen change etc.): user re-enters.
            return ""
        }
        val plain = prefs.getString(PLAIN_KEY, "") ?: ""
        if (plain.isNotEmpty()) save(context, plain) // migrate legacy plain
        return plain
    }

    fun clear(context: Context) {
        context.getSharedPreferences("freefall", Context.MODE_PRIVATE)
            .edit().remove(ENC_KEY).remove(PLAIN_KEY).apply()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey() as SecretKey
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        return "$iv.$ct"
    }

    private fun decrypt(stored: String): String {
        val parts = stored.split(".", limit = 2)
        require(parts.size == 2) { "bad vault entry" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(GCM_TAG_BITS, Base64.decode(parts[0], Base64.NO_WRAP)),
        )
        return cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }
}
