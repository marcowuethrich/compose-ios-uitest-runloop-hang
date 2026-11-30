@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import platform.Foundation.*
import platform.darwin.*
import platform.posix._exit
import platform.posix.usleep

// The check in ui-test's Synchronization.darwinMain.kt
fun isOnUiThread(): Boolean = NSRunLoop.currentRunLoop === NSRunLoop.mainRunLoop

// The shape of ui-test's runOnUiThread when isOnUiThread() is false
fun runOnUiThreadLike(deadline: NSDate, action: () -> Unit) {
    NSRunLoop.mainRunLoop.performBlock(action)
    NSRunLoop.mainRunLoop.runMode(NSDefaultRunLoopMode, deadline)
}

fun main() {
    println("NSThread.isMainThread=${NSThread.isMainThread} isOnUiThread()=${isOnUiThread()}")
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC.toLong()), dispatch_get_global_queue(0, 0u)) {
        println("main thread still blocked after 3 s")
        _exit(1)
    }
    // advanceScheduler (level 1) -> render loop (level 2) -> redraw (level 3)
    runOnUiThreadLike(NSDate()) {
        runOnUiThreadLike(NSDate.dateWithTimeIntervalSinceNow(1e-3)) {
            usleep(20_000u) // performFrame
            runOnUiThreadLike(NSDate()) { }
        }
    }
    println("returned")
}
