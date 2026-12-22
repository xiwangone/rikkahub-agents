package me.rerere.rikkahub.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val TARGET_PACKAGE = "excp.rikkahub.agents"
private const val WAIT_TIMEOUT_MS = 10_000L

/**
 * Generates Baseline Profile and Startup Profile covering:
 * 1. Cold start to the main chat screen first frame.
 * 2. Opening the conversation list (drawer / history) and scrolling.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val baselineProfileRule = BaselineProfileRule()

    @Test
    fun generateBaselineProfile() {
        baselineProfileRule.collect(
            packageName = TARGET_PACKAGE,
            includeInStartupProfile = true,
            maxIterations = 3,
        ) {
            pressHome()
            startActivityAndWait()

            // Wait for chat/home first frame to settle.
            device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).depth(0)), WAIT_TIMEOUT_MS)
            device.waitForIdle()

            // Open conversation drawer / list via left-edge swipe or menu button.
            val width = device.displayWidth
            val height = device.displayHeight
            device.swipe(12, height / 2, (width * 0.7f).toInt(), height / 2, 20)
            device.waitForIdle()

            // Scroll the conversation list if a scrollable container is present.
            device.findObject(By.scrollable(true))?.let { list ->
                list.fling(Direction.DOWN)
                device.waitForIdle()
                list.fling(Direction.UP)
                device.waitForIdle()
            }

            // Close drawer back to chat screen.
            device.pressBack()
            device.waitForIdle()
        }
    }
}
