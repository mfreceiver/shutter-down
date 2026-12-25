// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import cn.vectory.shutterdown.BuildConfig
import cn.vectory.shutterdown.R
import cn.vectory.shutterdown.core.UiLock
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LockGateUiTest {
    private val compose = createComposeRule()

    @get:Rule
    val rule = withComposeTestActivity(compose)

    @Test fun `protected content and dialog leave composition on the first locked frame`() {
        val app = RuntimeEnvironment.getApplication()
        val loading = app.getString(R.string.lock_loading)
        val locked = app.getString(R.string.lock_locked)
        val unlock = app.getString(R.string.lock_unlock)
        val version = app.getString(R.string.lock_version, BuildConfig.VERSION_NAME)
        val protectedPhoto = compose.onNodeWithTag("protected-photo", useUnmergedTree = true)
        val confirmation = compose.onNodeWithText("确认删除这张照片？", useUnmergedTree = true)
        var lockUi by mutableStateOf(UiLock.MASKED_UNKNOWN)
        var entered = 0
        var disposed = 0
        var unlockRequests = 0

        compose.setContent {
            ShutterDownTheme {
                LockGate(lockUi, onUnlockRequest = { unlockRequests++ }) {
                    DisposableEffect(Unit) {
                        entered++
                        onDispose { disposed++ }
                    }
                    Text("受保护照片", Modifier.testTag("protected-photo"))
                    AlertDialog(
                        onDismissRequest = {},
                        title = { Text("确认删除这张照片？") },
                        confirmButton = { TextButton(onClick = {}) { Text("确认删除") } },
                    )
                }
            }
        }

        compose.onNodeWithText(loading).assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertIsDisplayed()
        compose.onNodeWithText(locked).assertDoesNotExist()
        compose.onNodeWithText(version).assertDoesNotExist()
        compose.onNodeWithText(unlock).assertDoesNotExist()
        protectedPhoto.assertDoesNotExist()
        confirmation.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, entered)
            assertEquals(0, disposed)
            lockUi = UiLock.LOCKED
        }

        compose.onNodeWithText(locked).assertIsDisplayed()
        compose.onNodeWithText(version).assertIsDisplayed()
        compose.onNodeWithText(unlock).assertIsDisplayed().performClick()
        compose.onNodeWithText(loading).assertDoesNotExist()
        protectedPhoto.assertDoesNotExist()
        confirmation.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, unlockRequests)
            assertEquals(0, entered)
            assertEquals(0, disposed)
            lockUi = UiLock.UNLOCKED
        }

        protectedPhoto.assertExists()
        confirmation.assertIsDisplayed()
        compose.onNodeWithText(locked).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, entered)
            assertEquals(0, disposed)
        }

        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            lockUi = UiLock.LOCKED
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()

        compose.onNodeWithText(locked).assertIsDisplayed()
        protectedPhoto.assertDoesNotExist()
        confirmation.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, entered)
            assertEquals(1, disposed)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionShareExemptionTest {
    @Test fun `share return at sixty seconds stays unlocked and invalidates old gestures`() {
        val session = unlockedSession()
        val gesture = requireNotNull(session.gestureOrNull())
        session.shareFlow.launching {}
        // The deadline runs from registration, including time before the Activity stops.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        session.background()
        assertEquals(gesture.lockEpoch + 1, session.lockContract.epoch)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(40))
        session.foreground()
        session.shareFlow.onResumed()

        assertEquals(UiLock.UNLOCKED, session.lockUi.value)
        assertFalse(session.gestureValidator.isCurrent(gesture))
        assertFalse(session.shareFlow.isActive)
    }

    @Test fun `share return one millisecond past sixty seconds locks before resume`() {
        val session = unlockedSession()
        session.shareFlow.launching {}
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        session.background()
        ShadowSystemClock.advanceBy(Duration.ofMillis(40_001))
        session.foreground()

        assertEquals(UiLock.LOCKED, session.lockUi.value)
        assertFalse(session.shouldPromptAuth())
        session.shareFlow.onResumed()
        assertTrue(session.shouldPromptAuth())
    }

    @Test fun `screen off cancels the share exemption immediately`() {
        val session = unlockedSession()
        session.shareFlow.launching {}
        session.background()
        assertEquals(UiLock.UNLOCKED, session.lockUi.value)

        session.deviceLocked()

        assertFalse(session.shareFlow.isActive)
        assertEquals(UiLock.LOCKED, session.lockUi.value)
        session.foreground()
        assertEquals(UiLock.LOCKED, session.lockUi.value)
    }

    @Test fun `other external flows relock immediately and defer only the auth prompt`() {
        val session = unlockedSession()
        for (kind in ExternalKind.entries.filter { it != ExternalKind.SHARE }) {
            val token = session.beginExternal(kind)
            session.background()
            session.foreground()

            assertEquals(kind.name, UiLock.LOCKED, session.lockUi.value)
            assertFalse(kind.name, session.shouldPromptAuth())
            session.endExternal(token)
            assertTrue(kind.name, session.shouldPromptAuth())
            session.onAuthResult(true)
        }
    }

    private fun unlockedSession() = SessionViewModel(RuntimeEnvironment.getApplication()).apply {
        setLockEnabled(true)
        foreground()
        onAuthResult(true)
        assertEquals(UiLock.UNLOCKED, lockUi.value)
    }
}

// The test-only manifest is outside the APK's merged manifest used by Robolectric.
// Register its activity before createComposeRule launches it, only in the shadow package manager.
internal fun withComposeTestActivity(compose: TestRule): TestRule = RuleChain.outerRule(object : ExternalResource() {
    override fun before() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
    }
}).around(compose)
