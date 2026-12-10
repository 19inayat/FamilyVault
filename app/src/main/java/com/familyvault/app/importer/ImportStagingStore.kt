package com.familyvault.app.importer

import android.content.Context
import android.net.Uri
import com.familyvault.app.crypto.VaultCryptoManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Encrypted holding area between the background folder scan and the user's review.
 *
 * Each scanned file becomes one AES-GCM encrypted JSON record (hardware-backed key, same as the
 * vault's page files), written atomically, so a scan interrupted by the OS resumes where it left
 * off and nothing readable is ever written to disk. The background scan never opens the vault
 * database: it only needs the set of already-imported file hashes, which the app writes here
 * (encrypted) while the vault is unlocked.
 */
class ImportStagingStore(context: Context) {
    private val appContext = context.applicationContext
    private val crypto = VaultCryptoManager(appContext)
    private val dir = File(appContext.filesDir, STAGING_DIR).apply { mkdirs() }
    private val ledgerFile = File(dir, "known_sources.bin")
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var treeUri: Uri?
        get() = prefs.getString(KEY_TREE, null)?.let(Uri::parse)
        set(value) { prefs.edit().putString(KEY_TREE, value?.toString()).apply() }

    @Synchronized
    fun write(doc: StagedDocument) {
        val bytes = crypto.encryptBytes(doc.toJson().toString().toByteArray(), AAD)
        val target = File(dir, doc.id + SUFFIX)
        val tmp = File(dir, doc.id + SUFFIX + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) { tmp.delete(); throw IllegalStateException("Could not save scan result") }
    }

    fun ids(): Set<String> = dir.listFiles { f -> f.name.endsWith(SUFFIX) }?.map { it.name.removeSuffix(SUFFIX) }?.toSet().orEmpty()

    fun readAll(): List<StagedDocument> = dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull { f ->
        try {
            StagedDocument.fromJson(JSONObject(String(crypto.decryptBytes(f.readBytes(), AAD))))
        } catch (_: Throwable) {
            null
        }
    }.sortedWith(compareBy({ it.folderName ?: "￿" }, { it.relativePath }))

    @Synchronized
    fun remove(doc: StagedDocument, deletePages: Boolean) {
        if (deletePages) doc.pages.forEach { File(it.encryptedFilePath).delete() }
        File(dir, doc.id + SUFFIX).delete()
    }

    /** Discards every staged result and its encrypted page files. */
    @Synchronized
    fun clear() {
        readAll().forEach { remove(it, deletePages = true) }
        dir.listFiles { f -> f.name.endsWith(SUFFIX) }?.forEach { it.delete() }
    }

    fun writeKnownSourceHashes(hashes: Collection<String>) {
        val bytes = crypto.encryptBytes(JSONArray(hashes.toList()).toString().toByteArray(), LEDGER_AAD)
        val tmp = File(dir, ledgerFile.name + ".tmp")
        tmp.writeBytes(bytes)
        tmp.renameTo(ledgerFile)
    }

    fun readKnownSourceHashes(): Set<String> = try {
        if (!ledgerFile.exists()) emptySet() else {
            val arr = JSONArray(String(crypto.decryptBytes(ledgerFile.readBytes(), LEDGER_AAD)))
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        }
    } catch (_: Throwable) {
        emptySet()
    }

    companion object {
        const val STAGING_DIR = "import_staging"
        private const val SUFFIX = ".rec"
        private const val PREFS = "folder_import"
        private const val KEY_TREE = "tree_uri"
        private val AAD = "ImportStaging_v1".toByteArray()
        private val LEDGER_AAD = "ImportLedger_v1".toByteArray()

        /** Called by the explicit "erase vault" action. */
        fun wipe(context: Context) {
            File(context.applicationContext.filesDir, STAGING_DIR).deleteRecursively()
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }
}
