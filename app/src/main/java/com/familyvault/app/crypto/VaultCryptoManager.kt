package com.familyvault.app.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Thrown when the vault key exists but can no longer be used. The vault is never wiped automatically. */
class VaultKeyUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Hardware-backed (Android Keystore) AES-256-GCM key that wraps the SQLCipher passphrase and
 * encrypts every scanned page stored on disk.
 *
 * Blob format: [1-byte IV length][IV][ciphertext + 128-bit GCM tag].
 */
class VaultCryptoManager(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private fun getOrCreateHardwareSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingEntry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existingEntry != null) return existingEntry.secretKey

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    fun encryptBytes(plainBytes: ByteArray, associatedData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateHardwareSecretKey())
        cipher.updateAAD(associatedData)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainBytes)

        val combined = ByteArray(1 + iv.size + cipherBytes.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
        return combined
    }

    fun decryptBytes(combined: ByteArray, associatedData: ByteArray): ByteArray {
        require(combined.isNotEmpty()) { "Empty ciphertext" }
        val ivSize = combined[0].toInt() and 0xFF
        require(ivSize in 12..16 && combined.size > 1 + ivSize) { "Corrupt ciphertext header" }
        val iv = combined.copyOfRange(1, 1 + ivSize)
        val cipherBytes = combined.copyOfRange(1 + ivSize, combined.size)

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateHardwareSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(cipherBytes)
    }

    /**
     * Returns the SQLCipher passphrase. A new one is only created on a genuinely fresh install
     * (no wrapped passphrase AND no database file). Any other failure is reported instead of
     * silently replacing the key, which previously destroyed the vault.
     */
    fun getOrCreateDatabasePassphrase(databaseFile: File): ByteArray {
        val existingB64 = prefs.getString(ENCRYPTED_DB_PASS_KEY, null)
        if (existingB64 != null) {
            try {
                return decryptBytes(Base64.decode(existingB64, Base64.NO_WRAP), DB_AAD)
            } catch (t: Throwable) {
                throw VaultKeyUnavailableException(
                    "The vault key could not be unlocked by this device's secure hardware.", t
                )
            }
        }
        if (databaseFile.exists()) {
            throw VaultKeyUnavailableException("A vault database exists but its key is missing.")
        }

        val newPassphrase = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val encrypted = encryptBytes(newPassphrase, DB_AAD)
        prefs.edit()
            .putString(ENCRYPTED_DB_PASS_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .commit()
        return newPassphrase
    }

    /** Only used by the explicit, user-confirmed "reset vault" action. */
    fun discardDatabasePassphrase() {
        prefs.edit().remove(ENCRYPTED_DB_PASS_KEY).commit()
    }

    fun encryptBytesToVaultFile(rawBytes: ByteArray, destinationFile: File, associatedData: String): String {
        val encryptedBytes = encryptBytes(rawBytes, associatedData.toByteArray())
        val tmp = File(destinationFile.parentFile, destinationFile.name + ".tmp")
        tmp.writeBytes(encryptedBytes)
        if (!tmp.renameTo(destinationFile)) {
            tmp.delete()
            throw IllegalStateException("Could not write ${destinationFile.name}")
        }
        return sha256Hex(rawBytes)
    }

    fun encryptStreamToVaultFile(inputStream: InputStream, destinationFile: File, associatedData: String): String =
        encryptBytesToVaultFile(inputStream.readBytes(), destinationFile, associatedData)

    fun readDecryptedBytes(encryptedFile: File, associatedData: String): ByteArray =
        decryptBytes(encryptedFile.readBytes(), associatedData.toByteArray())

    fun openDecryptedStream(encryptedFile: File, associatedData: String): InputStream =
        ByteArrayInputStream(readDecryptedBytes(encryptedFile, associatedData))

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "family_vault_hw_aes256_v2"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_FILE = "family_vault_secure_prefs"
        private const val ENCRYPTED_DB_PASS_KEY = "wrapped_sqlcipher_pass_v2"
        private val DB_AAD = "SQLCipher_FamilyVault_v2".toByteArray()

        /** AAD used for scanned page files (must match existing files on devices). */
        const val SCAN_AAD = "VaultScan_v2"

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
