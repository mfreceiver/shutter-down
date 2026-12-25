// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.security

import androidx.annotation.MainThread
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import cn.vectory.shutterdown.core.AppLockContract
import cn.vectory.shutterdown.core.VaultResult
import java.util.concurrent.CancellationException

/** AndroidX retains its prompt across configuration changes; retain the authority ticket as well. No Activity is retained. */
internal class BiometricPromptState : ViewModel() {
    val fence = BiometricRequestFence()
    var ownerLock: AppLockContract? = null
    /** True while the pending prompt is a CONFIRMATION (disable-lock etc.), not an unlock:
     *  success must NOT advance the lock contract (already unlocked), only the caller's sink. */
    var confirmOnly = false
    override fun onCleared() { fence.invalidate(); ownerLock = null }
}

data class BiometricAvailability(val available: Boolean, val platformCode: Int, val allowedAuthenticators: Int)

sealed interface AuthenticationEvent {
    val requestId: Long
    data class Succeeded(override val requestId: Long, val lockEpoch: Long, val authenticationType: Int) : AuthenticationEvent
    data class FailedAttempt(override val requestId: Long) : AuthenticationEvent
    data class Error(override val requestId: Long, val platformCode: Int) : AuthenticationEvent
    data class StaleCallbackIgnored(override val requestId: Long) : AuthenticationEvent
}

/**
 * Main-thread adapter over ONE core AppLockContract, never an independent UI lock or a background-worker gate.
 * A owns lifecycle->onBackgrounded/onForegrounded, immediate masking and external-flow tokens. No grace period.
 * Picker/delete trips defer the prompt via core.beginExternalFlow, NEVER exempt the lock. The only exemption
 * (v0.1.6) is the share-sheet round trip (beginExternalFlow(exemptsRelock = true), ended on resume).
 * Android lifecycle/device-credential callback ordering still needs a real device PoC: a late result fails closed.
 */
@MainThread
class AndroidBiometricAuthenticator(
    private val activity: FragmentActivity,
    private val lock: AppLockContract,
) : DefaultLifecycleObserver {
    private val state = ViewModelProvider(activity)[BiometricPromptState::class.java]
    private var prompt: BiometricPrompt? = null
    private var sink: (AuthenticationEvent) -> Unit = {}

    init {
        if (state.ownerLock !== lock) state.fence.invalidate()
        // Reconnect to the SAME old ticket, never replace it with a new ticket while AndroidX still has a prompt.
        state.fence.pending?.let { prompt = attach(it) }
        activity.lifecycle.addObserver(this)
    }

    fun availability(): BiometricAvailability {
        val code = BiometricManager.from(activity).canAuthenticate(AUTHENTICATORS)
        return BiometricAvailability(code == BiometricManager.BIOMETRIC_SUCCESS, code, AUTHENTICATORS)
    }

    /** Call while resumed and core.shouldPromptAuth(). Positive result means a request STARTED, not authentication success. */
    fun authenticate(
        title: String,
        subtitle: String? = null,
        onEvent: (AuthenticationEvent) -> Unit,
    ): VaultResult<Long> {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !lock.shouldPromptAuth())
            return VaultResult.Rejected("authentication deferred until resumed, locked, outside external flow")
        if (!availability().available) return VaultResult.Unsupported("strong biometric or device credential unavailable")
        if (title.isBlank()) return VaultResult.Rejected("authentication title is required")
        state.confirmOnly = false
        val ticket = state.fence.begin(lock.epoch) ?: return VaultResult.NeedsValidation("previous prompt awaiting terminal callback")
        state.ownerLock = lock
        sink = onEvent
        return try {
            val info = BiometricPrompt.PromptInfo.Builder().setTitle(title).setAllowedAuthenticators(AUTHENTICATORS)
                .apply { if (!subtitle.isNullOrBlank()) setSubtitle(subtitle) }
                // No negative button when DEVICE_CREDENTIAL is enabled; Android provides credential fallback.
                .build()
            prompt = attach(ticket)
            prompt!!.authenticate(info)
            VaultResult.Success(ticket.requestId)
        } catch (error: CancellationException) {
            state.fence.invalidate(); state.fence.complete(ticket, lock.epoch)
            throw error
        } catch (error: Exception) {
            state.fence.invalidate(); state.fence.complete(ticket, lock.epoch)
            VaultResult.Failure("BIOMETRIC_PROMPT_START_FAILED")
        }
    }

    /** Re-lock/dispose invalidates authority BEFORE asking Android to cancel. It cannot unlock or release task leases. */
    fun cancel() { state.fence.invalidate(); prompt?.cancelAuthentication() }

    /**
     * Confirmation prompt for an ALREADY-UNLOCKED session (e.g. disabling the app lock):
     * unlike [authenticate] it does NOT require [AppLockContract.shouldPromptAuth], and a successful
     * authentication does not advance the lock contract — only [onResult](true) fires. Cancel/error
     * and any stale callback fire [onResult](false); reuse of the fence/ticket/epoch protections means
     * a rotation or relock mid-prompt fails closed.
     */
    fun confirm(title: String, subtitle: String? = null, onResult: (Boolean) -> Unit): VaultResult<Long> {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            return VaultResult.Rejected("confirmation deferred until resumed")
        if (!availability().available) return VaultResult.Unsupported("strong biometric or device credential unavailable")
        if (title.isBlank()) return VaultResult.Rejected("confirmation title is required")
        val ticket = state.fence.begin(lock.epoch) ?: return VaultResult.NeedsValidation("previous prompt awaiting terminal callback")
        state.confirmOnly = true
        state.ownerLock = lock
        sink = { event -> onResult(event is AuthenticationEvent.Succeeded) }
        return try {
            val info = BiometricPrompt.PromptInfo.Builder().setTitle(title).setAllowedAuthenticators(AUTHENTICATORS)
                .apply { if (!subtitle.isNullOrBlank()) setSubtitle(subtitle) }
                .build()
            prompt = attach(ticket)
            prompt!!.authenticate(info)
            VaultResult.Success(ticket.requestId)
        } catch (error: CancellationException) {
            state.confirmOnly = false
            state.fence.invalidate(); state.fence.complete(ticket, lock.epoch)
            throw error
        } catch (error: Exception) {
            state.confirmOnly = false
            state.fence.invalidate(); state.fence.complete(ticket, lock.epoch)
            VaultResult.Failure("BIOMETRIC_PROMPT_START_FAILED")
        }
    }

    // A configuration change recreates the activity but AndroidX retains the prompt; cancelling here would
    // discard a possibly-succeeded authentication across rotation (G6: rotation must not relock).
    override fun onStop(owner: LifecycleOwner) { if (activity.isChangingConfigurations) return; cancel() }
    override fun onDestroy(owner: LifecycleOwner) {
        state.fence.invalidate()
        sink = {}
        activity.lifecycle.removeObserver(this)
    }

    private fun attach(ticket: BiometricRequestFence.Ticket): BiometricPrompt = BiometricPrompt(
        activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val current = state.ownerLock === lock && (state.confirmOnly || lock.shouldPromptAuth()) &&
                    activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                val accepted = state.fence.complete(ticket, lock.epoch)
                if (current && accepted) {
                    // A confirmation must not advance the lock contract (session is already unlocked).
                    if (!state.confirmOnly) lock.onAuthResult(true)
                    sink(AuthenticationEvent.Succeeded(ticket.requestId, ticket.lockEpoch, result.authenticationType))
                } else sink(AuthenticationEvent.StaleCallbackIgnored(ticket.requestId))
            }
            override fun onAuthenticationFailed() {
                if (state.ownerLock === lock && state.fence.isCurrent(ticket, lock.epoch))
                    sink(AuthenticationEvent.FailedAttempt(ticket.requestId))
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                // errString is deliberately not logged/returned. Terminal cancellation cannot authorize unlock.
                val accepted = state.fence.complete(ticket, lock.epoch)
                val current = state.ownerLock === lock && accepted
                sink(if (current) AuthenticationEvent.Error(ticket.requestId, errorCode)
                    else AuthenticationEvent.StaleCallbackIgnored(ticket.requestId))
            }
        },
    )

    companion object {
        const val AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    }
}
