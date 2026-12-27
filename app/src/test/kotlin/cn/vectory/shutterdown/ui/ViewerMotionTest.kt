// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerMotionTest {
    private val compose = createComposeRule()
    @get:Rule val rule = withComposeTestActivity(compose)

    private var transform = ViewerTransform(2f)
    private var released = Velocity.Zero
    private var interrupted = false

    private fun viewer() {
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("photo")
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = {}) }
                .pointerInput(Unit) {
                    detectViewerTransform(
                        current = { transform },
                        viewSize = { ViewerSize(1000f, 1000f) },
                        imageWidth = 1000, imageHeight = 1000,
                        onTransform = { transform = it },
                        onGestureStart = { interrupted },
                        onGestureEnd = { released = it },
                    )
                })
        }
    }

    @Test fun fastDragReleasesInFingerDirectionAndRegrabSkipsSlop() {
        viewer()
        val photo = compose.onNodeWithTag("photo")
        photo.performTouchInput {
            down(center)
            for (i in 1..5) moveTo(center + Offset(i * 16f, 0f), 16)
            up()
        }
        assertTrue(released.x > 0f)
        val before = transform.x
        interrupted = true
        photo.performTouchInput {
            down(center)
            moveTo(center - Offset(2f, 0f))
            up()
        }
        assertEquals(before - 2f, transform.x, 0.01f)
    }

    @Test fun holdingStillBeforeReleaseDiscardsEarlierVelocity() {
        viewer()
        compose.onNodeWithTag("photo").performTouchInput {
            down(center)
            for (i in 1..5) moveTo(center + Offset(i * 16f, 0f), 16)
            advanceEventTime(200)
            up()
        }
        assertTrue(transform.x > 0f)
        assertEquals(Velocity.Zero, released)
    }

    @Test fun movingPinchKeepsFocusAndDoesNotFlingOnPointerChange() {
        viewer()
        compose.onNodeWithTag("photo").performTouchInput {
            down(0, center - Offset(60f, 0f))
            down(1, center + Offset(60f, 0f))
            updatePointerTo(0, center - Offset(90f, 0f))
            updatePointerTo(1, center + Offset(150f, 0f))
            move()
            up(1)
            up(0)
        }
        assertEquals(ViewerTransform(4f, 30f, 0f), transform)
        assertEquals(Velocity.Zero, released)
    }

    @Test fun flingStopsAtEachEdgeIndependently() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val clock = BroadcastFrameClock()
        val view = ViewerSize(1000f, 1000f)
        val job = launch(Dispatchers.Unconfined + clock) {
            flingViewer(
                OverScroller(context), ViewConfiguration.get(context),
                ViewerTransform(2f, 498.5f, 0f), view, view, Velocity(3000f, -3000f),
            ) { transform = it }
        }
        fun frame(time: Long) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            clock.sendFrame(time * 16_000_000)
        }
        frame(1)
        assertEquals(500f, transform.x)
        val firstY = transform.y
        assertTrue(firstY < 0f)
        for (i in 2L..200L) {
            frame(i)
            if (job.isCompleted) break
        }
        assertTrue(job.isCompleted)
        assertTrue(transform.y < firstY && transform.y >= -500f)
        assertEquals(500f, transform.x)
    }
}
