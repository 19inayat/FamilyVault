package com.familyvault.app.reminders

import android.content.Context

/** Holds only expiry dates (epoch days). No names, numbers or document types leave the vault. */
class ReminderStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("family_vault_reminders", Context.MODE_PRIVATE)

    fun saveExpiryEpochDays(days: List<Long>) {
        prefs.edit().putString(KEY_DAYS, days.sorted().joinToString(",")).apply()
    }

    fun expiryEpochDays(): List<Long> =
        prefs.getString(KEY_DAYS, "").orEmpty().split(",").mapNotNull { it.trim().toLongOrNull() }

    var lastNotifiedEpochDay: Long
        get() = prefs.getLong(KEY_LAST, Long.MIN_VALUE)
        set(value) { prefs.edit().putLong(KEY_LAST, value).apply() }

    companion object {
        private const val KEY_DAYS = "expiry_epoch_days"
        private const val KEY_LAST = "last_notified_epoch_day"
    }
}
