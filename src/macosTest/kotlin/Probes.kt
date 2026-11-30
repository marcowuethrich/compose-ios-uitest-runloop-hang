@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import platform.CoreFoundation.CFRunLoopAddObserver
import platform.CoreFoundation.CFRunLoopGetMain
import platform.CoreFoundation.CFRunLoopObserverCreateWithHandler
import platform.CoreFoundation.CFRunLoopObserverInvalidate
import platform.CoreFoundation.CFRunLoopObserverRef
import platform.CoreFoundation.CFRunLoopWakeUp
import platform.CoreFoundation.kCFRunLoopCommonModes
import platform.CoreFoundation.kCFRunLoopEntry
import platform.CoreFoundation.kCFRunLoopExit
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.posix._exit
import platform.posix.dlsym
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.getpid
import platform.posix.system
import platform.posix.usleep

/**
 * Counts the main run loop's runs with a public CFRunLoopObserver: each NSRunLoop.runMode call on
 * the main run loop is one kCFRunLoopEntry and one kCFRunLoopExit. [depth] is how many of those
 * calls are active on the main thread right now. Main thread only, except [entries].
 */
object MainRunLoopProbe {
    var depth = 0
        private set
    var maxDepth = 0
        private set
    var runs = 0
        private set

    /** Every entry so far; the watchdog reads it from another thread to see progress. */
    val entries = AtomicInt(0)

    /** Called on every entry, with the new depth. */
    var onEntry: ((depth: Int) -> Unit)? = null

    private var observer: CFRunLoopObserverRef? = null

    fun install() {
        observer = CFRunLoopObserverCreateWithHandler(null, kCFRunLoopEntry or kCFRunLoopExit, true, 0) { _, activity ->
            if (activity == kCFRunLoopEntry) {
                depth++
                runs++
                if (depth > maxDepth) maxDepth = depth
                entries.incrementAndFetch()
                onEntry?.invoke(depth)
            } else {
                depth--
            }
        }
        CFRunLoopAddObserver(CFRunLoopGetMain(), observer, kCFRunLoopCommonModes)
    }

    fun uninstall() {
        observer?.let { CFRunLoopObserverInvalidate(it) }
        observer = null
        onEntry = null
    }

    /** Starts a new count; call it at depth 0. */
    fun resetCounts() {
        runs = 0
        maxDepth = depth
    }
}

/**
 * The wall clock interposer in clockstep/clockstep.c, when the process was started with it in
 * DYLD_INSERT_LIBRARIES. Without it, [arm] does nothing and the wall clock is the real one.
 */
object ClockStep {
    private val rtldDefault = (-2L).toCPointer<CPointed>() // RTLD_DEFAULT
    private val armFunction = dlsym(rtldDefault, "clockstep_arm")?.reinterpret<CFunction<(Long) -> Unit>>()
    private val reportFunction =
        dlsym(rtldDefault, "clockstep_report")?.reinterpret<CFunction<() -> CPointer<ByteVar>?>>()

    val isLoaded: Boolean get() = armFunction != null

    /** Steps the wall clock back by [nanoseconds] right after the next wall clock read on the main thread. */
    fun arm(nanoseconds: Long) {
        armFunction?.invoke(nanoseconds)
    }

    fun report(): String = reportFunction?.invoke()?.toKString() ?: "the clockstep interposer is not loaded"
}

/**
 * Watches the main run loop from a background thread while [guard] runs its block. When no new run
 * of the main run loop starts for [stallMillis], it prints the main thread's stack (with
 * /usr/bin/sample), then wakes the main run loop once with CFRunLoopWakeUp. If the main thread is
 * still stuck after that, it ends the process: nothing hangs for long.
 */
class MainThreadWatchdog(private val stallMillis: Int = 2_000) {
    private val stalls = AtomicInt(0)

    val stallCount: Int get() = stalls.load()

    fun <T> guard(block: () -> T): T {
        val active = AtomicBoolean(true)
        dispatch_async(dispatch_get_global_queue(0, 0u)) {
            var lastEntries = MainRunLoopProbe.entries.load()
            var quietMillis = 0
            var wokeUp = false
            while (active.load()) {
                usleep(100_000u)
                val entries = MainRunLoopProbe.entries.load()
                if (entries != lastEntries) {
                    lastEntries = entries
                    quietMillis = 0
                    continue
                }
                quietMillis += 100
                if (!wokeUp && quietMillis >= stallMillis && active.load()) {
                    stalls.incrementAndFetch()
                    println("watchdog: no new run of the main run loop for ${stallMillis / 1000} s; " +
                        "the main thread is ${MainRunLoopProbe.depth} runMode calls deep.")
                    println("watchdog: clockstep: ${ClockStep.report()}")
                    printMainThreadStack()
                    println("watchdog: waking the main run loop once with CFRunLoopWakeUp(CFRunLoopGetMain())")
                    wokeUp = true
                    quietMillis = 0
                    CFRunLoopWakeUp(CFRunLoopGetMain())
                } else if (wokeUp && quietMillis >= 3_000 && active.load()) {
                    println("watchdog: the main thread is still blocked 3 s after the wake-up; exiting with code 2")
                    _exit(2)
                }
            }
        }
        try {
            return block()
        } finally {
            active.store(false)
        }
    }

    /**
     * The main thread's frames from `sample`, innermost first: the run loop frames and those in
     * ui-test's darwin and skiko sources, up to the test. Each runMode frame is marked with its level.
     */
    private fun printMainThreadStack() {
        val file = "/tmp/runloop-hang-sample-${getpid()}.txt"
        val exit = system("/usr/bin/sample ${getpid()} 1 -mayDie -file $file >/dev/null 2>&1")
        val frames = (if (exit == 0) readLines(file) else emptyList())
            .dropWhile { !it.contains("com.apple.main-thread") }
            .drop(1)
            .takeWhile { it.trimStart().startsWith("+") }
            .mapNotNull { frameLine.find(it.trimStart(' ', '+', '!', ':', '|')) }
            .map { it.groupValues[1] to it.groupValues[2] }
            .reversed()
        if (frames.isEmpty()) {
            println("watchdog: could not sample the main thread (sample exit $exit)")
            return
        }
        println("watchdog: main thread stack, innermost first (full sample: $file):")
        var level = frames.count { (name, _) -> name.contains("runMode:beforeDate:") }
        for ((name, location) in frames) {
            if (name.contains("\$<bridge") || name.contains("knbridge")) continue // Kotlin/Native glue
            val shown = systemFrames.any { name.contains(it) } || location.substringBefore(':') in sourceFiles
            if (shown) {
                val short = if (name.startsWith("kfun:")) {
                    name.removePrefix("kfun:").substringBefore('(').removeSuffix("#internal")
                } else {
                    name
                }
                val mark = if (name.contains("runMode:beforeDate:")) "  <- level ${level--}" else ""
                println("    $short  $location".trimEnd() + mark)
            }
            if (location.startsWith("RunLoopHangTest.kt")) break
        }
    }

    /** "775 name  (in image) + 12  [0x1a2b]  File.kt:44" -> name, "File.kt:44" (the location is optional) */
    private val frameLine = Regex("""^\d+ (.+?)  \(in [^)]+\) \+ \d+ +\[[0-9a-fx,]+\](?: +(\S+:\d+))?""")

    private val systemFrames = listOf(
        "mach_msg2_trap", "__CFRunLoopServiceMachPort", "__CFRunLoopRun", "runMode:beforeDate:",
        "__CFRUNLOOP_IS_CALLING_OUT_TO_A_BLOCK__", "TestCoroutineScheduler#runCurrent",
    )
    private val sourceFiles = setOf(
        "Synchronization.darwinMain.kt", "ComposeUiTest.skiko.kt", "AbstractMainTestClock.kt", "RunLoopHangTest.kt",
    )

    private fun readLines(path: String): List<String> {
        val handle = fopen(path, "r") ?: return emptyList()
        val lines = mutableListOf<String>()
        try {
            memScoped {
                val buffer = allocArray<ByteVar>(4096)
                val line = StringBuilder()
                while (fgets(buffer, 4096, handle) != null) {
                    line.append(buffer.toKString())
                    if (line.endsWith('\n')) {
                        lines += line.toString().trimEnd('\n')
                        line.clear()
                    }
                }
            }
        } finally {
            fclose(handle)
        }
        return lines
    }
}
