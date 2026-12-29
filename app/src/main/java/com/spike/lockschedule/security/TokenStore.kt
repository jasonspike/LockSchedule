package com.spike.lockschedule.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object TokenStore {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "lockschedule_sync_pat_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TOKEN_FILE = "sync_token.bin"
    private const val GCM_TAG_BITS = 128

    fun saveToken(context: Context, token: String) {
        val trimmed = token.trim()
        val file = tokenFile(context)
        if (trimmed.isEmpty()) {
            runCatching { file.delete() }
            return
        }
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))

        val out = ByteArray(1 + iv.size + encrypted.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(encrypted, 0, out, 1 + iv.size, encrypted.size)
        file.writeBytes(out)
    }

    fun getToken(context: Context): String? {
        val file = tokenFile(context)
        if (!file.exists()) return null
        return try {
            val raw = file.readBytes()
            if (raw.size < 2) return null
            val ivLen = raw[0].toInt() and 0xFF
            if (ivLen <= 0 || raw.size <= 1 + ivLen) return null
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val encrypted = raw.copyOfRange(1 + ivLen, raw.size)
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8).ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun hasToken(context: Context): Boolean = tokenFile(context).exists() && !getToken(context).isNullOrBlank()

    fun clearToken(context: Context) {
        runCatching { tokenFile(context).delete() }
    }

    private fun tokenFile(context: Context): File = File(context.noBackupFilesDir, TOKEN_FILE)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}
