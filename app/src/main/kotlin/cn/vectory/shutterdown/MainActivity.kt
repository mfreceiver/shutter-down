// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import cn.vectory.shutterdown.platform.security.AndroidBiometricAuthenticator
import cn.vectory.shutterdown.platform.security.AuthenticationEvent
import cn.vectory.shutterdown.ui.ImportFlowViewModel
import cn.vectory.shutterdown.ui.LibraryViewModel
import cn.vectory.shutterdown.ui.LocalSecureWindowPolicy
import cn.vectory.shutterdown.ui.OpDebugLogFileStore
import cn.vectory.shutterdown.ui.SessionViewModel
import cn.vectory.shutterdown.ui.SettingsViewModel
import cn.vectory.shutterdown.ui.ShareFiles
import cn.vectory.shutterdown.ui.ShutterDownApp
import cn.vectory.shutterdown.ui.ShutterDownTheme
import cn.vectory.shutterdown.ui.SourceDeleteViewModel
import cn.vectory.shutterdown.ui.UploadViewModel
import cn.vectory.shutterdown.ui.secureWindowPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private val session: SessionViewModel by viewModels()
    private val model: LibraryViewModel by viewModels { LibraryViewModel.factory(application, session) }
    // Activity-scoped import flow: the S4 import keeps running while its screen is left (design §2.3).
    private val importFlow: ImportFlowViewModel by viewModels { ImportFlowViewModel.factory(application, session) }
    // S5: activity-scoped so an in-flight system delete request survives leaving its screen.
    private val sourceDelete: SourceDeleteViewModel by viewModels { SourceDeleteViewModel.factory(application, session) }
    // M2 upload host: activity-scoped so jobs keep advancing while their screen is left; shares the library Room instance.
    private val upload: UploadViewModel by viewModels { UploadViewModel.factory(application, session, model.repository) }
    // S14 settings host: server/target forms and the connection test.
    private val settings: SettingsViewModel by viewModels { SettingsViewModel.factory(application, model.repository) }

    /** Invariant 6: strong biometric with device-credential fallback; see AndroidBiometricAuthenticator. */
    private lateinit var authenticator: AndroidBiometricAuthenticator
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { session.deviceLocked() }
    }

    override fun onDestroy() {
        val _ = runCatching { unregisterReceiver(screenOffReceiver) }
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        session.foreground()
    }

    override fun onResume() {
        super.onResume()
        // v0.1.6：分享面板往返在回前台时结束（沿用外部流程语义，不加宽限窗口）；必须在自动弹验证之前，
        // 之后的下一次退后台恢复 0 宽限即时锁。无分享进行中时为空操作。
        // 60 秒限时的超时判断在更早的 onStart → session.foreground() → AppLockContract.onForegrounded 内完成
        // （首帧之前），超时已补锁；这里结束豁免只是收尾，不会解锁。
        session.shareFlow.onResumed()
        if (importFlow.onSettingsResumeCheck()) {
            session.onAuthAvailability(authenticator.availability().available)
        }
        // §2.3 rule 3: auto-prompt at most once per epoch (cancel/error stays locked; manual button then).
        maybePromptAuth(auto = true)
    }

    override fun onStop() {
        // super must ALWAYS run (returning before it throws SuperNotCalledException); only the
        // session relock below is skipped for a rotation (G6, keep prompt across recreation).
        super.onStop()
        if (isChangingConfigurations) return
        session.background()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 2026-11-05：调试日志仅内存、进程结束时清除——移除 v0.1.10 的文件 sink；
        // 清掉升级前版本可能遗留的持久化文件（一次性，删除失败静默）。
        lifecycleScope.launch(Dispatchers.IO) { OpDebugLogFileStore.clearLegacy(filesDir) }
        authenticator = AndroidBiometricAuthenticator(this, session.lockContract)
        // 2026-11-05：FLAG_SECURE（禁截屏/录屏/最近任务缩略图）仅在应用锁启用时保留，未启用锁不限制。
        // 先同步按当前锁状态设置（首帧前生效，锁启用时不留空窗），再收集 lockEnabled 流，设置里开关锁时同步增删。
        applySecureFlag(session.lockEnabled.value)
        lifecycleScope.launch { session.lockEnabled.collect(::applySecureFlag) }
        enableEdgeToEdge()
        // v0.1.6：分享豁免只覆盖“分享面板往返”；屏幕熄灭（设备上锁）立即作废豁免并上锁，避免在分享面板里熄屏后
        // 解锁设备直接回到未锁的应用。
        registerReceiver(
            screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED,
        )
        // v0.1.5：分享用的临时副本（cacheDir/share）在进程启动时清一次，不留明文图片副本；IO 线程。
        lifecycleScope.launch(Dispatchers.IO) { ShareFiles.clearOnceAtStartup(applicationContext) }
        setContent {
            val lockEnabled by session.lockEnabled.collectAsState()
            CompositionLocalProvider(LocalSecureWindowPolicy provides secureWindowPolicy(lockEnabled)) {
                ShutterDownTheme {
                    ShutterDownApp(
                        model, session, importFlow, sourceDelete, upload, settings,
                        onUnlockRequest = { maybePromptAuth(auto = false) },
                        onOpenSecuritySettings = ::launchSecuritySettings,
                        onDisableLockRequest = ::confirmDisableLock,
                        onEnableLockRequest = ::requestEnableLock,
                    )
                }
            }
        }
    }

    /** 应用锁启用 ⇒ FLAG_SECURE；未启用 ⇒ 清除（Window 标志可动态增删，对当前窗口立即生效）。 */
    private fun applySecureFlag(lockEnabled: Boolean) {
        if (lockEnabled) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    /** Manual unlock button: same gates as the auto prompt but without the once-per-epoch claim. */
    private fun maybePromptAuth(auto: Boolean) {
        if (!session.shouldPromptAuth()) return
        if (auto && !session.claimAutoPrompt()) return
        val availability = authenticator.availability()
        session.onAuthAvailability(availability.available)
        if (!availability.available) return
        // The adapter advances the contract itself; onAuthResult re-publishes the UI state (idempotent).
        authenticator.authenticate("解锁 ShutterDown", "使用生物识别或屏幕锁", ::onAuthEvent)
    }

    private fun onAuthEvent(event: AuthenticationEvent) {
        if (event is AuthenticationEvent.Succeeded) session.onAuthResult(true)
    }

    /**
     * Turning the app lock OFF requires a fresh authentication confirmation (invariant 6 full
     * semantics): strong biometric or device credential, then session.setLockEnabled(false). Any failure,
     * cancellation or unavailable authenticator leaves the switch ON (fail closed).
     */
    private fun confirmDisableLock() {
        if (!session.lockEnabled.value) return
        val availability = authenticator.availability()
        session.onAuthAvailability(availability.available)
        if (!availability.available) {
            // 2026-11-05：验证器不可用时不再静默返回——保持开启（fail closed）并明确引导
            // 用户去系统设置录入/重新验证锁屏凭证，而不是无声无息地“点了没反应”。
            launchSecuritySettings()
            return
        }
        authenticator.confirm("关闭应用锁", "验证以关闭应用锁") { confirmed ->
            if (confirmed) session.setLockEnabled(false)
        }
    }

    /**
     * 2026-11-05（167、:170）：开启锁前的可用性预检 + 一次验证。
     * 无硬件/未录入锁屏凭证时拒绝开启（不假开启），并引导去系统安全设置；
     * 验证失败或取消同样不开启（fail closed）。锁严格性不变（0 宽限即时锁不受影响）。
     */
    private fun requestEnableLock() {
        if (session.lockEnabled.value) return
        val availability = authenticator.availability()
        session.onAuthAvailability(availability.available)
        if (!availability.available) {
            launchSecuritySettings()
            return
        }
        authenticator.confirm("开启应用锁", "验证以开启应用锁") { confirmed ->
            if (confirmed) session.setLockEnabled(true)
        }
    }

    private fun launchSecuritySettings() {
        session.openSystemSettings(fromSourceBrowser = false) {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        }
    }
}
