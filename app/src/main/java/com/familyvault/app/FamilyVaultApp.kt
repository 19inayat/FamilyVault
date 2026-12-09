package com.familyvault.app

import android.app.Application
import com.familyvault.app.reminders.ExpiryReminderWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class FamilyVaultApp : Application() {

    /** Outlives activities, so locking/audit writes finish even if the screen goes away. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        ExpiryReminderWorker.createChannel(this)
        ExpiryReminderWorker.schedule(this)
    }
}
