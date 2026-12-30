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
 * Stores AI API keys encrypted at rest, one slot per provider
 * (gemini / openai / anthropic / custom).
 *
 * Ciphertext only in SharedPreferences; the AES-GCM key lives in the
 * Android KeyStore. Nothing here throws: keystore failures fall back
 * to plain on-device storage (manifest: allowBackup=false) or an
 * empty key the user re-enters. Keys are never logged.
 * The legacy single gemini_key_enc entry is migrated transparently.
 */
object KeyVault {
    private const val ALIAS = "freefall_gemini_key_v1"
    private const val PLAIN_KEY = "gemini_key"
    private const val GCM_TAG_BITS = 128

    private fun encKey(slot: String): String =
        if (slot == "gemini") "gemini_key_enc" else "enc_${slot}_v1"

    private fun plainKey(slot: String): String =
        if (slot == "gemini") PLAIN_KEY else "plain_${slot}_v1"

    fun save(context: Context, slot: String, plain: String) {
        val trimmed = plain.trim()
        val prefs = context.getSharedPreferences("freefall", Context.MODE_PRIVATE)
        if (trimmed.isEmpty()) {
            prefs.edit().remove(encKey(slot)).remove(plainKey(slot)).apply()
            return
        }
        val enc = runCatching { encrypt(trimmed) }.getOrNull()
        if (enc != null) {
            prefs.edit().putString(encKey(slot), enc).remove(plainKey(slot)).apply()
        } else {
            prefs.edit().putString(plainKey(slot), trimmed).apply()
        }
    }

    fun load(context: Context, slot: String): String {
        val prefs = context.getSharedPreferences("freefall", Context.MODE_PRIVATE)
        val encStr = prefs.getString(encKey(slot), null)
        if (!encStr.isNullOrEmpty()) {
            val dec = runCatching { decrypt(encStr) }.getOrNull()
            if (!dec.isNullOrEmpty()) return dec
            return "" // keystore key gone (lock-screen change): re-enter
        }
        val plain = prefs.getString(plainKey(slot), "") ?: ""
        if (plain.isNotEmpty()) {
            save(context, slot, plain) // migrate legacy plain entry
            return plain
        }
        return ""
    }

    fun clear(context: Context, slot: String) {
        context.getSharedPreferences("freefall", Context.MODE_PRIVATE)
            .edit().remove(encKey(slot)).remove(plainKey(slot)).apply()
    }

    // Legacy single-key convenience (gemini slot).
    fun save(context: Context, plain: String) = save(context, "gemini", plain)
    fun load(context: Context): String = load(context, "gemini")
    fun clear(context: Context) = clear(context, "gemini")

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
