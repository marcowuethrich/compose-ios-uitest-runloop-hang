@file:OptIn(ExperimentalTestApi::class, ExperimentalForeignApi::class)

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.Foundation.NSRunLoop
import platform.Foundation.NSThread
import platform.posix.getenv
import platform.posix.usleep

class RunLoopHangTest {

    @BeforeTest
    fun installProbe() = MainRunLoopProbe.install()

    @AfterTest
    fun uninstallProbe() = MainRunLoopProbe.uninstall()

    /**
     * ui-test's isOnUiThread() is false on the main thread, so runOnUiThread() never runs its action
     * directly there: it queues it with performBlock and runs it inside NSRunLoop.runMode, and these
     * calls nest within one frame.
     */
    @Test
    fun runOnUiThreadRunsTheActionDirectlyOnTheMainThread() = runComposeUiTest {
        // The expression ui-test's isOnUiThread() returns (Synchronization.darwinMain.kt).
        val isOnUiThread = NSRunLoop.currentRunLoop === NSRunLoop.mainRunLoop
        println("NSThread.isMainThread=${NSThread.isMainThread}, NSRunLoop.currentRunLoop === NSRunLoop.mainRunLoop is $isOnUiThread")

        val depth = runOnUiThread { MainRunLoopProbe.depth }
        println("runOnUiThread {} on the main thread ran its action inside $depth NSRunLoop.runMode call(s)")

        MainRunLoopProbe.resetCounts()
        mainClock.advanceTimeByFrame()
        println("one mainClock.advanceTimeByFrame(): ${MainRunLoopProbe.runs} NSRunLoop.runMode calls, nested ${MainRunLoopProbe.maxDepth} deep")

        assertEquals(0, depth, "runOnUiThread on the main thread should run its action directly, not inside NSRunLoop.runMode")
    }

    /**
     * The hang: if the wall clock reads at least 1 microsecond earlier inside the render loop's
     * NSRunLoop.runMode than in the NSDate.new() just before it, waitForIdle() can block the main
     * thread for good. Without the clockstep interposer the wall clock is left alone and this passes.
     */
    @Test
    fun waitForIdleReturnsWhenTheWallClockStepsBack() = runComposeUiTest {
        val stepMicros = getenv("CLOCKSTEP_US")?.toKString()?.toLongOrNull() ?: 5L
        val frameWorkMicros = getenv("FRAME_WORK_US")?.toKString()?.toUIntOrNull() ?: 1_000u
        var animate by mutableStateOf(false)
        var frames = 0
        var stepAtNextFrame = false
        setContent {
            // Stands in for an animation: one frame callback per frame, for 120 frames. The sleep
            // stands in for the work of a real frame, which takes milliseconds, not microseconds.
            if (animate) {
                LaunchedEffect(Unit) {
                    repeat(120) {
                        withFrameNanos {
                            usleep(frameWorkMicros)
                            frames++
                            if (frames == 60) stepAtNextFrame = true
                        }
                    }
                }
            }
        }
        // A frame starts with the outermost runMode (depth 1, AbstractMainTestClock.advanceScheduler).
        // The next wall clock read after that is the NSDate.new() of the render loop's runOnUiThread
        // (depth 2): step the clock back right after it.
        MainRunLoopProbe.onEntry = { depth ->
            if (depth == 1 && stepAtNextFrame) {
                stepAtNextFrame = false
                ClockStep.arm(stepMicros * 1_000)
            }
        }
        if (ClockStep.isLoaded) {
            println("clockstep interposer loaded: the wall clock steps back $stepMicros us in frame 61")
        } else {
            println("clockstep interposer not loaded: the wall clock is not touched")
        }

        val watchdog = MainThreadWatchdog()
        animate = true
        watchdog.guard { waitForIdle() }

        println("waitForIdle() returned after $frames frames (clockstep: ${ClockStep.report()})")
        assertEquals(
            0,
            watchdog.stallCount,
            "waitForIdle() blocked the main thread in NSRunLoop.runMode until the watchdog woke the main run loop",
        )
        assertEquals(120, frames)
    }
}
