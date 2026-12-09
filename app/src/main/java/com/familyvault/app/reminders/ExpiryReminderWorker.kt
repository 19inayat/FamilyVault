package com.familyvault.app.reminders

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.familyvault.app.MainActivity
import com.familyvault.app.security.AppLockManager
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Daily check that posts a generic notification ("N documents expire soon") on the 30/7/1/0-day
 * marks. It reads only the cached expiry dates, never the encrypted vault.
 */
class ExpiryReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!AppLockManager(ctx).remindersEnabled) return Result.success()
        val store = ReminderStore(ctx)
        val today = LocalDate.now().toEpochDay()
        if (store.lastNotifiedEpochDay == today) return Result.success()

        val left = store.expiryEpochDays().map { it - today }
        val hitsMilestone = left.any { it in MILESTONES }
        if (!hitsMilestone) return Result.success()
        val soon = left.count { it in 0..30 }
        val expired = left.count { it < 0 }

        val text = buildString {
            if (soon > 0) append("$soon document(s) expire within 30 days. ")
            if (expired > 0) append("$expired already expired. ")
            append("Open FamilyVault to review.")
        }
        if (notify(ctx, text)) store.lastNotifiedEpochDay = today
        return Result.success()
    }

    companion object {
        private const val CHANNEL_ID = "expiry_reminders"
        private const val WORK_NAME = "familyvault_expiry_reminders"
        private val MILESTONES = setOf(30L, 7L, 1L, 0L)

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Document expiry reminders", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ExpiryReminderWorker>(1, TimeUnit.DAYS).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        private fun notify(context: Context, text: String): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return false
            val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("FamilyVault reminder")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            return try {
                NotificationManagerCompat.from(context).notify(1001, n)
                true
            } catch (_: SecurityException) {
                false
            }
        }
    }
}
