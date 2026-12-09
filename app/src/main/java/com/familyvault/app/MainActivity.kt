package com.familyvault.app

import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.familyvault.app.crypto.VaultKeyUnavailableException
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.data.VaultSession
import com.familyvault.app.security.AppLockManager
import com.familyvault.app.ui.LockScreen
import com.familyvault.app.ui.VaultApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : FragmentActivity() {

    val lockManager by lazy { AppLockManager(this) }

    private var repository by mutableStateOf<VaultRepository?>(null)
    private var status by mutableStateOf("Vault locked")
    private var busy by mutableStateOf(false)
    private var vaultError by mutableStateOf<String?>(null)
    private var pinSet by mutableStateOf(false)
    private var systemAuthAvailable by mutableStateOf(false)

    private var lastInteraction = SystemClock.elapsedRealtime()

    /** True while our own scanner / file picker is in front, so leaving for it doesn't lock the vault. */
    private var externalActivityOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Blocks screenshots, screen recording and the recent-apps thumbnail.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)

        repository = VaultSession.repository
        refreshAuthOptions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val repo = repository
                    if (repo == null) {
                        LockScreen(
                            status = status,
                            busy = busy,
                            systemAuthAvailable = systemAuthAvailable,
                            pinSet = pinSet,
                            vaultError = vaultError,
                            onSystemAuth = { promptSystemAuth() },
                            onPinEntered = { verifyPin(it) },
                            onPinCreated = { createPinAndUnlock(it) },
                            onRetry = { vaultError = null; refreshAuthOptions(); if (systemAuthAvailable) promptSystemAuth() },
                            onEraseVault = { eraseVault() }
                        )
                    } else {
                        VaultApp(activity = this@MainActivity, repo = repo, onLock = { lock("Locked manually") })
                    }
                }
            }
        }

        if (repository == null) {
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed && repository == null && systemAuthAvailable && vaultError == null) promptSystemAuth()
            }, 300L)
        }
        startIdleWatcher()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastInteraction = SystemClock.elapsedRealtime()
    }

    override fun onResume() {
        super.onResume()
        externalActivityOpen = false
        lastInteraction = SystemClock.elapsedRealtime()
        refreshAuthOptions()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !externalActivityOpen && repository != null) {
            lock("Auto-lock: app left the screen")
        }
    }

    /** Call right before launching the document scanner or a system file picker. */
    fun beginExternalActivity() {
        externalActivityOpen = true
    }

    fun lock(reason: String) {
        if (repository == null) return
        repository = null
        status = "Vault locked"
        (application as FamilyVaultApp).appScope.launch { VaultSession.lock(reason) }
    }

    private fun startIdleWatcher() {
        lifecycleScope.launch {
            while (true) {
                delay(15_000)
                if (repository == null) continue
                val limitMs = lockManager.autoLockMinutes * 60_000L
                // Give the external scanner/picker more time before locking underneath it.
                val effective = if (externalActivityOpen) maxOf(limitMs, 10 * 60_000L) else limitMs
                if (SystemClock.elapsedRealtime() - lastInteraction > effective) {
                    lock("Auto-lock: idle for ${lockManager.autoLockMinutes} min")
                }
            }
        }
    }

    private fun refreshAuthOptions() {
        pinSet = lockManager.isPinSet
        systemAuthAvailable = chooseAuthenticators() != null
    }

    private fun chooseAuthenticators(): Int? {
        val bm = BiometricManager.from(this)
        val strongPin = BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        val weakPin = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
        return when {
            bm.canAuthenticate(strongPin) == BiometricManager.BIOMETRIC_SUCCESS -> strongPin
            bm.canAuthenticate(weakPin) == BiometricManager.BIOMETRIC_SUCCESS -> weakPin
            bm.canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS -> BIOMETRIC_STRONG
            else -> null
        }
    }

    private fun promptSystemAuth() {
        val authenticators = chooseAuthenticators()
        if (authenticators == null) {
            // Never open the vault without a check: fall back to the app PIN screen.
            refreshAuthOptions()
            status = if (pinSet) "Enter your app PIN" else "Create an app PIN to protect the vault"
            return
        }
        try {
            val builder = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock FamilyVault")
                .setSubtitle("Verify fingerprint or screen lock")
                .setAllowedAuthenticators(authenticators)
            if (authenticators == BIOMETRIC_STRONG) builder.setNegativeButtonText("Cancel")

            BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val method = if (result.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)
                        "screen lock" else "biometric"
                    unlock(method)
                }

                override fun onAuthenticationFailed() {
                    lockManager.recordFailedAttempt()
                }

                override fun onAuthenticationError(code: Int, err: CharSequence) {
                    status = "Locked: $err"
                }
            }).authenticate(builder.build())
        } catch (t: Throwable) {
            status = "Unlock error: ${t.localizedMessage}"
        }
    }

    private fun verifyPin(pin: String) {
        busy = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) { lockManager.verifyPin(pin) }
            busy = false
            when (result) {
                AppLockManager.PinResult.Success -> unlock("app PIN")
                is AppLockManager.PinResult.Wrong -> status = "Wrong PIN. ${result.attemptsBeforeLockout} attempt(s) left before a timeout."
                is AppLockManager.PinResult.LockedOut -> status = "Too many wrong PINs. Try again in ${(result.remainingMs + 999) / 1000} s."
            }
        }
    }

    private fun createPinAndUnlock(pin: String) {
        busy = true
        lifecycleScope.launch {
            withContext(Dispatchers.Default) { lockManager.setPin(pin) }
            pinSet = true
            unlock("app PIN", extraAudit = "APP_PIN_SET")
        }
    }

    private fun unlock(method: String, extraAudit: String? = null) {
        busy = true
        lifecycleScope.launch {
            try {
                val repo = VaultSession.unlock(applicationContext, "Owner ($method)")
                val failed = lockManager.consumeFailedAttemptsSinceUnlock()
                extraAudit?.let { repo.audit(it, "SECURITY", null, "App PIN created") }
                repo.audit(
                    "VAULT_UNLOCKED", "SESSION", null,
                    "via $method" + if (failed > 0) " after $failed failed attempt(s)" else ""
                )
                repo.refreshReminderSchedule()
                vaultError = null
                lastInteraction = SystemClock.elapsedRealtime()
                repository = repo
            } catch (e: VaultKeyUnavailableException) {
                vaultError = e.message
            } catch (t: Throwable) {
                vaultError = "Could not open the vault database (${t.javaClass.simpleName}: ${t.localizedMessage})."
            } finally {
                busy = false
            }
        }
    }

    private fun eraseVault() {
        busy = true
        lifecycleScope.launch {
            VaultSession.resetVault(applicationContext)
            vaultError = null
            busy = false
            status = "Vault erased. Unlock to start a new one."
            refreshAuthOptions()
        }
    }
}
