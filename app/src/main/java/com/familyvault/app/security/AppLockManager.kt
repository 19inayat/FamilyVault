package com.familyvault.app.security

import android.content.Context
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * App-level lock settings: optional app PIN (PBKDF2-HMAC-SHA256, salted, with escalating lockout
 * after repeated failures), auto-lock timeout and reminder preference.
 */
class AppLockManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    sealed class PinResult {
        object Success : PinResult()
        data class Wrong(val attemptsBeforeLockout: Int) : PinResult()
        data class LockedOut(val remainingMs: Long) : PinResult()
    }

    val isPinSet: Boolean get() = prefs.contains(KEY_PIN_HASH)

    var autoLockMinutes: Int
        get() = prefs.getInt(KEY_AUTO_LOCK_MIN, DEFAULT_AUTO_LOCK_MIN)
        set(value) { prefs.edit().putInt(KEY_AUTO_LOCK_MIN, value.coerceIn(1, 60)).apply() }

    var remindersEnabled: Boolean
        get() = prefs.getBoolean(KEY_REMINDERS, true)
        set(value) { prefs.edit().putBoolean(KEY_REMINDERS, value).apply() }

    fun setPin(pin: String) {
        require(isValidPinFormat(pin)) { "PIN must be 6 to 12 digits" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = derive(pin, salt, PBKDF2_ITERATIONS)
        prefs.edit()
            .putString(KEY_PIN_SALT, b64(salt))
            .putString(KEY_PIN_HASH, b64(hash))
            .putInt(KEY_PIN_ITER, PBKDF2_ITERATIONS)
            .putInt(KEY_FAILED_STREAK, 0)
            .putLong(KEY_LOCKOUT_UNTIL, 0)
            .commit()
    }

    fun clearPin() {
        prefs.edit().remove(KEY_PIN_HASH).remove(KEY_PIN_SALT).remove(KEY_PIN_ITER).commit()
    }

    fun remainingLockoutMs(now: Long = System.currentTimeMillis()): Long =
        (prefs.getLong(KEY_LOCKOUT_UNTIL, 0) - now).coerceAtLeast(0)

    /** Slow (PBKDF2) - call from a background thread. */
    fun verifyPin(pin: String): PinResult {
        val lockout = remainingLockoutMs()
        if (lockout > 0) return PinResult.LockedOut(lockout)
        val salt = prefs.getString(KEY_PIN_SALT, null)?.let { unb64(it) } ?: return PinResult.Wrong(0)
        val expected = prefs.getString(KEY_PIN_HASH, null)?.let { unb64(it) } ?: return PinResult.Wrong(0)
        val iterations = prefs.getInt(KEY_PIN_ITER, PBKDF2_ITERATIONS)
        val actual = derive(pin, salt, iterations)
        return if (MessageDigest.isEqual(expected, actual)) {
            prefs.edit().putInt(KEY_FAILED_STREAK, 0).putLong(KEY_LOCKOUT_UNTIL, 0).commit()
            PinResult.Success
        } else {
            recordFailedAttempt()
            val streak = prefs.getInt(KEY_FAILED_STREAK, 0)
            if (streak >= FREE_ATTEMPTS) {
                val penalty = BASE_LOCKOUT_MS shl (streak - FREE_ATTEMPTS).coerceAtMost(8)
                prefs.edit().putLong(KEY_LOCKOUT_UNTIL, System.currentTimeMillis() + penalty).commit()
                PinResult.LockedOut(penalty)
            } else {
                PinResult.Wrong(FREE_ATTEMPTS - streak)
            }
        }
    }

    /** Counts failed unlocks (PIN or biometric) so they can be written to the activity log after unlock. */
    fun recordFailedAttempt() {
        prefs.edit()
            .putInt(KEY_FAILED_STREAK, prefs.getInt(KEY_FAILED_STREAK, 0) + 1)
            .putInt(KEY_FAILED_SINCE_UNLOCK, prefs.getInt(KEY_FAILED_SINCE_UNLOCK, 0) + 1)
            .commit()
    }

    fun consumeFailedAttemptsSinceUnlock(): Int {
        val n = prefs.getInt(KEY_FAILED_SINCE_UNLOCK, 0)
        if (n != 0) prefs.edit().putInt(KEY_FAILED_SINCE_UNLOCK, 0).apply()
        return n
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    companion object {
        private const val PREFS = "family_vault_lock_prefs"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_PIN_ITER = "pin_iter"
        private const val KEY_FAILED_STREAK = "failed_streak"
        private const val KEY_FAILED_SINCE_UNLOCK = "failed_since_unlock"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until"
        private const val KEY_AUTO_LOCK_MIN = "auto_lock_minutes"
        private const val KEY_REMINDERS = "reminders_enabled"
        private const val PBKDF2_ITERATIONS = 120_000
        private const val FREE_ATTEMPTS = 5
        private const val BASE_LOCKOUT_MS = 30_000L
        const val DEFAULT_AUTO_LOCK_MIN = 2

        fun isValidPinFormat(pin: String) = pin.length in 6..12 && pin.all { it.isDigit() }
    }
}
