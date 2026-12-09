package com.familyvault.app.data

import android.content.Context
import com.familyvault.app.crypto.VaultCryptoManager
import com.familyvault.app.data.local.VaultDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns the single open database connection. Unlock / lock / reset are serialized so a lock can
 * never close the database underneath an unlock that is in progress.
 */
object VaultSession {

    private val mutex = Mutex()

    @Volatile
    var repository: VaultRepository? = null
        private set

    suspend fun unlock(context: Context, actor: String): VaultRepository = withContext(Dispatchers.IO) {
        mutex.withLock {
            repository?.let { it.actor = actor; return@withLock it }
            val appContext = context.applicationContext
            val crypto = VaultCryptoManager(appContext)
            val pass = crypto.getOrCreateDatabasePassphrase(VaultDatabase.databaseFile(appContext))
            val db = try {
                VaultDatabase.open(appContext, pass)
            } finally {
                pass.fill(0)
            }
            VaultRepository(appContext, db, actor).also { repo ->
                repo.dao.cleanupSprint1TestProfile()
                repository = repo
            }
        }
    }

    suspend fun lock(reason: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val repo = repository ?: return@withLock
            repository = null
            try {
                repo.audit("VAULT_LOCKED", "SESSION", null, reason)
                repo.refreshReminderSchedule()
            } catch (_: Throwable) {
            }
            repo.close()
        }
    }

    /** Explicit, user-confirmed wipe of all vault data on this device. */
    suspend fun resetVault(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            repository?.close()
            repository = null
            VaultDatabase.deleteVaultFiles(context)
            VaultCryptoManager(context).discardDatabasePassphrase()
        }
    }
}
