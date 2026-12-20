package dev.deskbridge.app.security

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.deskbridge.app.util.CrashLogStore

/**
 * Triggers Android's native screen lock verification (Pattern, PIN, Password, Face, or Fingerprint
 * when available) before signing a PC authorization challenge with the paired device's ECDSA P-256
 * identity key. Falls back gracefully on phones without biometric hardware or without an OS lock.
 */
object BiometricAuthHelper {
    fun requestApproval(
        activity: FragmentActivity,
        actionLabel: String,
        onApproved: () -> Unit,
        onDenied: (String) -> Unit,
        onLegacyCredentialIntent: (Intent) -> Unit,
        onNeedsInAppFallback: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km != null && km.isDeviceSecure) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val intent = km.createConfirmDeviceCredentialIntent("Approve PC Action", actionLabel)
                    if (intent != null) {
                        onLegacyCredentialIntent(intent)
                        return
                    }
                }.onFailure { err ->
                    CrashLogStore.recordError("ScreenLock", "Legacy lock intent failed", err)
                }
            }
            onNeedsInAppFallback("No device screen lock available on this phone.")
            return
        }

        val bm = BiometricManager.from(activity)
        val candidates = intArrayOf(
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            BiometricManager.Authenticators.DEVICE_CREDENTIAL,
        )
        val selected = candidates.firstOrNull { flags ->
            runCatching { bm.canAuthenticate(flags) == BiometricManager.BIOMETRIC_SUCCESS }
                .getOrDefault(false)
        }
        if (selected == null) {
            onNeedsInAppFallback(
                "No Pattern, PIN, Password, or Biometric lock is set up on this phone.",
            )
            return
        }

        runCatching {
            val executor = ContextCompat.getMainExecutor(activity)
            val prompt = BiometricPrompt(
                activity,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        onApproved()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (errorCode == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL ||
                            errorCode == BiometricPrompt.ERROR_NO_BIOMETRICS ||
                            errorCode == BiometricPrompt.ERROR_HW_NOT_PRESENT ||
                            errorCode == BiometricPrompt.ERROR_HW_UNAVAILABLE
                        ) {
                            onNeedsInAppFallback(errString.toString())
                        } else {
                            onDenied(errString.toString())
                        }
                    }

                    override fun onAuthenticationFailed() {
                        // User can retry within the system dialog.
                    }
                },
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Approve PC Action")
                .setSubtitle(actionLabel)
                .setAllowedAuthenticators(selected)
                .build()
            prompt.authenticate(info)
        }.onFailure { err ->
            CrashLogStore.recordError("ScreenLock", "BiometricPrompt failed: ${err.message}", err)
            onNeedsInAppFallback("Screen lock dialog unavailable (${err.message}).")
        }
    }
}
