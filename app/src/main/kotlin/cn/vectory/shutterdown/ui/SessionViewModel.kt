// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import cn.vectory.shutterdown.core.AppLockContract
import cn.vectory.shutterdown.core.GestureValidator
import cn.vectory.shutterdown.core.UiLock
import cn.vectory.shutterdown.core.UnlockedUserGesture
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which external (out-of-app) flow a stashed result came from. */
enum class ExternalKind(val exemptsRelock: Boolean = false) {
    PHOTO_PICKER, PERMISSION_DIALOG, SOURCE_DELETE, SECURITY_SETTINGS,
    /** v0.1.6：系统分享面板往返不重新锁定；仅此一种 kind 豁免（见 AppLockContract.beginExternalFlow）。 */
    SHARE(exemptsRelock = true),
}

/** Raw external-flow payload, stashed before unlock; deliberately minimal and never auto-processed. */
sealed interface ExternalPayload {
    data class Picked(val uriStrings: List<String>) : ExternalPayload
    data class SystemResult(val resultOk: Boolean) : ExternalPayload
}

/** A stashed external-flow result awaiting processing after unlock (docs/design §2.3 rule 5). */
data class StashedExternalResult(val token: String, val kind: ExternalKind, val payload: ExternalPayload, val stashedAt: Instant)

/**
 * Activity-scoped session truth: the UI lock contract (migrated from the library host's synchronized assembly)
 * plus the interface-level reservation for stashing external-flow results until after unlock.
 * The lock is ON by default for FIRST INSTALLS (full invariant-6 semantics): config comes
 * from [LockConfigStore], which preserves any explicitly stored choice and keeps never-toggled
 * upgrades from pre-default-on builds on the legacy OFF default (2026-11-03) — a
 * cold start with the lock on begins LOCKED (persisted across process restarts) and prompts
 * for strong biometric or the device credential; returning to the foreground relocks with zero grace.
 */
class SessionViewModel(application: Application) : AndroidViewModel(application) {
    private val lockStore = LockConfigStore(application)
    // 单调时钟注入：分享豁免 60 秒限时按 elapsedRealtime（含休眠）计，不受墙钟调整影响。
    private val lock = AppLockContract(nowMs = android.os.SystemClock::elapsedRealtime)
        .apply { onConfigLoaded(lockStore.loadEnabled()) }
    private val mutableLockUi = MutableStateFlow(UiLock.MASKED_UNKNOWN)
    val lockUi: StateFlow<UiLock> = mutableLockUi.asStateFlow()

    /**
     * User-facing lock toggle (Settings 应用锁 switch, default ON). Disabling is only performed after a
     * fresh authentication confirmation (MainActivity.confirmDisableLock). While disabled, LockGate /
     * biometric prompt and the relock-on-foreground rule are skipped; enabling takes effect immediately
     * and locks.
     */
    private val mutableLockEnabled = MutableStateFlow(lockStore.loadEnabled())
    val lockEnabled: StateFlow<Boolean> = mutableLockEnabled.asStateFlow()

    fun setLockEnabled(enabled: Boolean) {
        if (mutableLockEnabled.value != enabled)
            cn.vectory.shutterdown.core.OpDebugLog.info(
                cn.vectory.shutterdown.core.OpDebugCategory.LOCK, if (enabled) "应用锁已启用" else "应用锁已关闭")
        lockStore.storeEnabled(enabled)
        mutableLockEnabled.value = enabled
        lock.onConfigLoaded(enabled)
        publish()
    }

    /** The platform auth adapter (AndroidBiometricAuthenticator) advances this contract directly. */
    val lockContract: AppLockContract get() = lock

    /** Non-null when biometric+credential is unavailable: shown on LockGate with a system-settings shortcut. */
    private val mutableAuthProblem = MutableStateFlow<String?>(null)
    val authProblem: StateFlow<String?> = mutableAuthProblem.asStateFlow()

    private val activeKind = HashMap<String, ExternalKind>()
    private val stash = MutableStateFlow<StashedExternalResult?>(null)
    val pendingExternal: StateFlow<StashedExternalResult?> = stash.asStateFlow()

    init { publish() }

    fun foreground() { lock.onForegrounded(); publish() }

    /** Rotation is not leaving the app (G6): callers skip this on isChangingConfigurations. */
    fun background() { lock.onBackgrounded(); publish() }

    /** Begins an external flow; its deferred auth prompt must not loop (see AppLockContract). */
    fun beginExternal(kind: ExternalKind): String {
        val token = UUID.randomUUID().toString()
        lock.beginExternalFlow(token, kind.exemptsRelock); activeKind[token] = kind
        return token
    }

    /**
     * 分享面板往返的外部流程跟踪（v0.1.6）：[ShareFiles.share] 在 startActivity(chooser) 前经此 begin(SHARE)，
     * 启动失败立即 end；回前台（MainActivity.onResume）调用 [ShareFlowTracker.onResumed] 结束，之后恢复即时锁。
     */
    val shareFlow = ShareFlowTracker(begin = { beginExternal(ExternalKind.SHARE) }, end = ::endExternal)

    private val mutableSettingsLaunchError = MutableStateFlow<String?>(null)
    val settingsLaunchError: StateFlow<String?> = mutableSettingsLaunchError.asStateFlow()

    private val systemSettings = SettingsRoundTrip(
        begin = { beginExternal(ExternalKind.SECURITY_SETTINGS) },
        end = ::endExternal,
        lockBeforeReturn = {
            // An external settings window may pause this Activity without stopping it.
            if (lockEnabled.value) {
                lock.onDeviceLocked()
                publish()
            }
        },
    )

    fun openSystemSettings(fromSourceBrowser: Boolean, launch: () -> Unit) {
        mutableSettingsLaunchError.value = null
        systemSettings.launch(fromSourceBrowser, launch) {
            mutableSettingsLaunchError.value = "无法打开系统设置，请重试。"
        }
    }

    /** 「无法打开系统设置」的显式清除出口：此前只会在下一次 openSystemSettings 时清空，
     *  跨锁屏 / 设置 / 来源浏览三处常驻；各展示点提供「知道了」，或离开来源浏览时调用。 */
    fun clearSettingsLaunchError() { mutableSettingsLaunchError.value = null }

    internal fun finishSystemSettings(): Boolean? = systemSettings.onResume()

    /** 锁后恢复位置（v0.1.6 R08）：纯内存的网格滚动 / 查看器照片 id，不落盘，随进程消亡。 */
    val positions = UiPositionHolder()

    /** 屏幕熄灭/设备上锁：任何豁免立即作废并锁定（见 AppLockContract.onDeviceLocked）。 */
    fun deviceLocked() { shareFlow.drop(); lock.onDeviceLocked(); publish() }

    fun endExternal(token: String) {
        lock.endExternalFlow(token); activeKind.remove(token); publish()
    }

    /** Stashes a raw external result; business processing happens only after unlock, by the owning screen. */
    fun stashResult(token: String, payload: ExternalPayload) {
        val kind = activeKind[token] ?: return // stale callback for an unknown/ended token is dropped
        stash.value = StashedExternalResult(token, kind, payload, Instant.now())
    }

    /** Consumes the single stashed result (kept until unlock-then-process per §2.3). */
    fun consumeStashed(): StashedExternalResult? {
        val current = stash.value
        stash.value = null
        return current
    }

    fun gestureOrNull(): UnlockedUserGesture? = lock.gestureOrNull(Instant.now())

    val gestureValidator: GestureValidator get() = lock

    fun shouldPromptAuth(): Boolean = lock.shouldPromptAuth()

    /** ON_RESUME auto-prompt gate: at most once per epoch; manual unlock bypasses this. */
    fun claimAutoPrompt(): Boolean = lock.claimAutoPrompt()

    /** Called by the activity with the adapter availability so LockGate can explain a missing lock screen. */
    fun onAuthAvailability(available: Boolean) {
        mutableAuthProblem.value = if (available) null else
            "请先设置系统屏幕锁。"
    }

    /** Only the platform auth adapter may call this, after verifying the callback belongs to the current prompt. */
    fun onAuthResult(success: Boolean) { lock.onAuthResult(success); publish() }

    private fun publish() { mutableLockUi.value = lock.state }
}
