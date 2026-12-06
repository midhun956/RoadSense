package com.roadsense.app.data.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppIdentityInfo(
    val packageName: String,
    val sha1ColonFormatted: String,
    val sha1HeaderHex: String
)

/**
 * Android Keystore-backed AES-256-GCM encrypted vault for the user's personal Google Maps API key.
 * - Never logs the plaintext key.
 * - Excluded from cloud backups and device transfers via backup_rules.xml / data_extraction_rules.xml.
 * - Never included in diagnostic exports or ride exports.
 */
class ApiKeyVault(private val context: Context) {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "roadsense_google_api_key_aes"
        private const val VAULT_FILE_NAME = "roadsense_api_vault.enc"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val IV_BYTES = 12

        fun encryptWithKey(plaintext: ByteArray, key: SecretKey): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)
            return ByteArray(1 + iv.size + ciphertext.size).apply {
                this[0] = iv.size.toByte()
                System.arraycopy(iv, 0, this, 1, iv.size)
                System.arraycopy(ciphertext, 0, this, 1 + iv.size, ciphertext.size)
            }
        }

        fun decryptWithKey(blob: ByteArray, key: SecretKey): ByteArray {
            if (blob.size < 2) error("Invalid encrypted blob")
            val ivLen = blob[0].toInt() and 0xFF
            if (ivLen <= 0 || blob.size <= 1 + ivLen) error("Corrupt IV length")
            val iv = blob.copyOfRange(1, 1 + ivLen)
            val ciphertext = blob.copyOfRange(1 + ivLen, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        fun redactKey(raw: String?): String {
            if (raw.isNullOrBlank()) return "Not configured"
            val trimmed = raw.trim()
            return if (trimmed.length <= 8) "••••••••" else "${trimmed.take(4)}••••${trimmed.takeLast(4)}"
        }

        @Suppress("DEPRECATION")
        fun readAppIdentity(context: Context): AppIdentityInfo {
            val pkg = context.packageName
            val signatures = runCatching {
                val pm = context.packageManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                    val signingInfo = info.signingInfo
                    if (signingInfo == null) emptyArray()
                    else if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
                    else signingInfo.signingCertificateHistory
                } else {
                    pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures ?: emptyArray()
                }
            }.getOrDefault(emptyArray())

            val certBytes = signatures.firstOrNull()?.toByteArray()
            if (certBytes == null) {
                return AppIdentityInfo(pkg, "Unavailable", "")
            }
            val digest = MessageDigest.getInstance("SHA-1").digest(certBytes)
            val colon = digest.joinToString(":") { b -> String.format("%02X", b) }
            val hex = digest.joinToString("") { b -> String.format("%02X", b) }
            return AppIdentityInfo(pkg, colon, hex)
        }
    }

    private val vaultFile = File(context.filesDir, VAULT_FILE_NAME)
    private val _hasKey = MutableStateFlow(vaultFile.exists() && vaultFile.length() > IV_BYTES)
    val hasKey: StateFlow<Boolean> = _hasKey.asStateFlow()

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    suspend fun saveKey(rawKey: String) = withContext(Dispatchers.IO) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            clearKey()
            return@withContext
        }
        val key = getOrCreateKey()
        val encrypted = encryptWithKey(trimmed.toByteArray(Charsets.UTF_8), key)
        val tmp = File(context.filesDir, "$VAULT_FILE_NAME.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(vaultFile)) {
            vaultFile.writeBytes(encrypted)
            tmp.delete()
        }
        _hasKey.value = true
    }

    suspend fun getDecryptedKey(): String? = withContext(Dispatchers.IO) {
        if (!vaultFile.exists() || vaultFile.length() <= IV_BYTES) return@withContext null
        runCatching {
            val key = getOrCreateKey()
            val bytes = vaultFile.readBytes()
            String(decryptWithKey(bytes, key), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    suspend fun getMaskedPreview(): String = withContext(Dispatchers.IO) {
        redactKey(getDecryptedKey())
    }

    suspend fun clearKey() = withContext(Dispatchers.IO) {
        if (vaultFile.exists()) {
            // Overwrite before deleting
            runCatching {
                val zeros = ByteArray(vaultFile.length().toInt().coerceIn(1, 512))
                SecureRandom().nextBytes(zeros)
                vaultFile.writeBytes(zeros)
            }
            vaultFile.delete()
        }
        _hasKey.value = false
    }
}
