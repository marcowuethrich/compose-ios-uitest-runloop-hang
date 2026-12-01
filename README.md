# Compose Multiplatform iOS ui-test: `waitForIdle()` can block the main thread forever

On iOS, ui-test's `isOnUiThread()` is `NSRunLoop.currentRunLoop === NSRunLoop.mainRunLoop`
([`Synchronization.darwinMain.kt`](https://github.com/JetBrains/compose-multiplatform-core/blob/v1.12.1/compose/ui/ui-test/src/darwinMain/kotlin/androidx/compose/ui/test/Synchronization.darwinMain.kt#L53)).
In Kotlin/Native each read of these properties returns a new Kotlin wrapper, so `===` is false even
on the main thread. So `runOnUiThread` never runs its action directly: it queues it with
`performBlock` and runs one `NSRunLoop.runMode(NSDefaultRunLoopMode, NSDate.new())`, and these calls
nest three deep in every `waitForIdle()` frame. If the wall clock reads at least 1 µs earlier inside
`runMode` than in the `NSDate.new()` just before it, the middle run waits with no timeout, the
nested run can take its only wake-up, and then the main thread blocks forever.

This repository shows both parts on the Mac itself (`macosArm64`, no simulator needed): the
nesting, and the hang once the wall clock is stepped back on purpose. ui-test's run loop code is in
`darwinMain`, the same on iOS and macOS; the hang was first seen in a `runComposeUiTest` test on an
iOS simulator.

Issue: [CMP-11204](https://youtrack.jetbrains.com/issue/CMP-11204). Fix: [compose-multiplatform-core#3682](https://github.com/JetBrains/compose-multiplatform-core/pull/3682).

## Result

`./run.sh` runs four checks. Same results with Compose Multiplatform 1.12.1 and 1.13.0-rc01:

| Run | What | Result |
|---|---|---|
| 1 | The issue's plain Kotlin/Native snippet, no Compose | `isOnUiThread()=false`; the main thread is still blocked after 3 s |
| 2 | `runOnUiThread {}` and one `mainClock.advanceTimeByFrame()` in `runComposeUiTest` | the action runs inside a `runMode` call; one frame makes 3 `runMode` calls, nested 3 deep. Fails. |
| 3 | `waitForIdle()` over 120 frames, real wall clock | returns. Passes. |
| 4 | Run 3 with the wall clock stepped back 5 µs once, in frame 61 | the main thread blocks in the render loop's `runMode` (level 2) until the watchdog wakes the main run loop. Fails. |

## Run it

Needs a Mac with Apple silicon, Xcode (Kotlin/Native links with it; it also brings `clang`) and a
JDK 17 or newer.

```bash
./run.sh
```

It builds both binaries with Gradle, builds the clock interposer with `clang`, runs the four checks
and prints a summary. It exits 1 when one of the ui-test runs (2 to 4) fails, 0 when all three pass.
Run 1 copies ui-test's code instead of using it, so it fails with every version and does not count.
Nothing hangs: every check has its own watchdog, which acts after 2 to 5 s, and `run.sh` kills
anything still running after 60 s. Options:

* `COMPOSE_VERSION=1.13.0-rc01 ./run.sh`: another Compose Multiplatform version (Maven Central, the
  JetBrains dev repository or Maven Local, for a fix built with `publishToMavenLocal`).
* `CLOCKSTEP_US=20 ./run.sh`: another clock step for run 4 (default 5 µs).
* `FRAME_WORK_US=0 ./run.sh`: another amount of work per frame for runs 3 and 4 (default 1000 µs).

`./gradlew macosArm64Test` runs both tests through Gradle, without the interposer: the
`runOnUiThread` test (run 2) fails and the `waitForIdle` test (run 3) passes.

## How it works

* [`snippet/src/macosMain/kotlin/repro.kt`](snippet/src/macosMain/kotlin/repro.kt) is the code in
  the issue. It copies `isOnUiThread()` and the shape of `runOnUiThread`, and gives level 2 a
  deadline 1 ms in the future to stand in for the backward clock read. A `dispatch_after` on a
  background queue ends it after 3 s.
* [`RunLoopHangTest.kt`](src/macosTest/kotlin/RunLoopHangTest.kt) uses the published
  `org.jetbrains.compose.ui:ui-test` and `androidx.compose.ui.test.v2.runComposeUiTest`. To see the
  nesting without private API, [`Probes.kt`](src/macosTest/kotlin/Probes.kt) adds a public
  `CFRunLoopObserver` for `kCFRunLoopEntry` and `kCFRunLoopExit` to the main run loop: each `runMode`
  call is one entry and one exit, and the observer counts them and their depth.
* Runs 3 and 4 start a 120-frame `withFrameNanos` loop and call `waitForIdle()`. Each frame sleeps
  1 ms in its frame callback, which stands in for the work of a real frame.
* [`clockstep/clockstep.c`](clockstep/clockstep.c) interposes `clock_gettime()` and `gettimeofday()`
  when it is in `DYLD_INSERT_LIBRARIES`. In frame 61, when the frame's outermost `runMode` (level 1)
  starts, the test asks it to step the wall clock back 5 µs right after the next wall clock read on
  the main thread. The interposer reports which function made that read and the next one:
  `-[__NSPlaceholderDate init]` (the `NSDate.new()` of the render loop's `runOnUiThread`), then
  `CFAbsoluteTimeGetCurrent` (inside `runMode:beforeDate:`). So the render loop's `runMode` gets a
  deadline a few µs in the future (4 µs in the output below). This is the inferred trigger (see
  below), placed where the hang was seen. Without the interposer the test finds nothing to arm and
  the wall clock is left alone.
* The watchdog is a background thread. When no new run of the main run loop starts for 2 s, it prints
  the main thread's stack (from `/usr/bin/sample`), then calls `CFRunLoopWakeUp(CFRunLoopGetMain())`
  once. That one wake-up unblocks the main thread: it was waiting for a wake-up that never came,
  not working. The test then fails. If the main thread were still blocked 3 s later, the watchdog
  would end the process with exit code 2. Without such a wake-up the test stays blocked:
  `testTimeout` cannot end it, because its timer runs on the blocked thread.

The work per frame can matter. Measured with 5 runs of run 4 each, on a Mac busy with other builds:
with no frame work (120 frames in about 100 ms) 3 of 5 runs hung in one series and 5 of 5 in a
later one; with 200 µs, 1 ms and 4 ms of work per frame all 5 hung, apart from the case below. Our
reading of CoreFoundation: the deadline timer has to fire before the nested level 3 run has
finished, so that level 3 takes its wake-up. A near-empty frame can end before the timer fires, and
then level 2 gets its wake-up and returns.

Run 4 also passes when the main thread is paused between the two reads for longer than the step.
The interposer then reports the next read as later, not earlier (159 µs after, in one run on a busy
Mac), the deadline has already passed, and `runMode` polls. A larger `CLOCKSTEP_US` makes this
rarer.

## Observed output

With Compose Multiplatform 1.12.1. With 1.13.0-rc01 the output differs only in timings, the
sample's file name and ui-test's frame names and line numbers (the render loop is at
`ComposeUiTest.skiko.kt:314` there).

```text
$ ./run.sh
=== 1. Plain Kotlin/Native, no Compose: the issue's snippet
$ snippet/build/bin/macosArm64/debugExecutable/repro.kexe
NSThread.isMainThread=true isOnUiThread()=false
main thread still blocked after 3 s

=== 2. ui-test: runOnUiThread on the main thread
$ build/bin/macosArm64/debugTest/test.kexe --ktest_filter=RunLoopHangTest.runOnUiThread*
[ RUN      ] RunLoopHangTest.runOnUiThreadRunsTheActionDirectlyOnTheMainThread
NSThread.isMainThread=true, NSRunLoop.currentRunLoop === NSRunLoop.mainRunLoop is false
runOnUiThread {} on the main thread ran its action inside 1 NSRunLoop.runMode call(s)
one mainClock.advanceTimeByFrame(): 3 NSRunLoop.runMode calls, nested 3 deep
kotlin.AssertionError: runOnUiThread on the main thread should run its action directly, not inside NSRunLoop.runMode. Expected <0>, actual <1>.
[  FAILED  ] RunLoopHangTest.runOnUiThreadRunsTheActionDirectlyOnTheMainThread (47 ms)

[  PASSED  ] 0 tests.
[  FAILED  ] 1 test, listed below:
[  FAILED  ] RunLoopHangTest.runOnUiThreadRunsTheActionDirectlyOnTheMainThread

1 FAILED TEST

=== 3. ui-test: waitForIdle() with the real wall clock
$ build/bin/macosArm64/debugTest/test.kexe --ktest_filter=RunLoopHangTest.waitForIdle*
[ RUN      ] RunLoopHangTest.waitForIdleReturnsWhenTheWallClockStepsBack
clockstep interposer not loaded: the wall clock is not touched
waitForIdle() returned after 120 frames (clockstep: the clockstep interposer is not loaded)
[       OK ] RunLoopHangTest.waitForIdleReturnsWhenTheWallClockStepsBack (382 ms)

[  PASSED  ] 1 tests.

=== 4. ui-test: waitForIdle() when the wall clock steps back 5 us once
$ env DYLD_INSERT_LIBRARIES=build/clockstep/libclockstep.dylib build/bin/macosArm64/debugTest/test.kexe --ktest_filter=RunLoopHangTest.waitForIdle*
[ RUN      ] RunLoopHangTest.waitForIdleReturnsWhenTheWallClockStepsBack
clockstep interposer loaded: the wall clock steps back 5 us in frame 61
watchdog: no new run of the main run loop for 2 s; the main thread is 2 runMode calls deep.
watchdog: clockstep: stepped the wall clock back 5 us right after a read by -[__NSPlaceholderDate init]; the next main-thread read, by CFAbsoluteTimeGetCurrent, returned a time 4 us before that read
watchdog: main thread stack, innermost first (full sample: /tmp/runloop-hang-sample-13193.txt):
    mach_msg2_trap
    __CFRunLoopServiceMachPort
    __CFRunLoopRun
    -[NSRunLoop(NSRunLoop) runMode:beforeDate:]  <- level 2
    androidx.compose.ui.test.runOnUiThread$1.invoke  Synchronization.darwinMain.kt:40
    androidx.compose.ui.test#runOnUiThread  Synchronization.darwinMain.kt:39
    androidx.compose.ui.test.SkikoComposeUiTest#runOnUiThread  ComposeUiTest.skiko.kt:446
    androidx.compose.ui.test.SkikoComposeUiTest#runOnUiThread  ComposeUiTest.skiko.kt:445
    androidx.compose.ui.test.SkikoComposeUiTest.SkikoComposeUiTest$runTest$1.SkikoComposeUiTest$runTest$1$invoke$$inlined$withRegistry$1.$invokeCOROUTINE$1.invokeSuspend  ComposeUiTest.skiko.kt:303
    kotlinx.coroutines.test.TestCoroutineScheduler#runCurrent  TestCoroutineScheduler.kt:132
    androidx.compose.ui.test.AbstractMainTestClock.AbstractMainTestClock$advanceScheduler$1.invoke  AbstractMainTestClock.kt:105
    androidx.compose.ui.test.runOnUiThread$1.runOnUiThread$1$invoke$$inlined$suspendCoroutine$1.invoke  Synchronization.darwinMain.kt:42
    __CFRUNLOOP_IS_CALLING_OUT_TO_A_BLOCK__
    __CFRunLoopRun
    -[NSRunLoop(NSRunLoop) runMode:beforeDate:]  <- level 1
    androidx.compose.ui.test.runOnUiThread$1.invoke  Synchronization.darwinMain.kt:40
    androidx.compose.ui.test#runOnUiThread  Synchronization.darwinMain.kt:39
    androidx.compose.ui.test.AbstractMainTestClock.advanceScheduler  AbstractMainTestClock.kt:101
    androidx.compose.ui.test.AbstractMainTestClock#advanceTimeByFrame  AbstractMainTestClock.kt:41
    androidx.compose.ui.test.SkikoComposeUiTest.advanceIfNeededAndRenderNextFrame  ComposeUiTest.skiko.kt:352
    androidx.compose.ui.test.SkikoComposeUiTest#waitForIdle  ComposeUiTest.skiko.kt:426
    RunLoopHangTest.RunLoopHangTest$waitForIdleReturnsWhenTheWallClockStepsBack$1.RunLoopHangTest$waitForIdleReturnsWhenTheWallClockStepsBack$1$invoke$4.invoke  RunLoopHangTest.kt:94
watchdog: waking the main run loop once with CFRunLoopWakeUp(CFRunLoopGetMain())
waitForIdle() returned after 120 frames (clockstep: stepped the wall clock back 5 us right after a read by -[__NSPlaceholderDate init]; the next main-thread read, by CFAbsoluteTimeGetCurrent, returned a time 4 us before that read)
kotlin.AssertionError: waitForIdle() blocked the main thread in NSRunLoop.runMode until the watchdog woke the main run loop. Expected <0>, actual <1>.
[  FAILED  ] RunLoopHangTest.waitForIdleReturnsWhenTheWallClockStepsBack (5407 ms)

[  PASSED  ] 0 tests.
[  FAILED  ] 1 test, listed below:
[  FAILED  ] RunLoopHangTest.waitForIdleReturnsWhenTheWallClockStepsBack

1 FAILED TEST

=== Summary
FAIL (1) 1. Plain Kotlin/Native, no Compose: the issue's snippet
FAIL (1) 2. ui-test: runOnUiThread on the main thread
PASS     3. ui-test: waitForIdle() with the real wall clock
FAIL (1) 4. ui-test: waitForIdle() when the wall clock steps back 5 us once
The bug shows.
```

## Why it can block

Every `waitForIdle()` frame nests three `runOnUiThread` calls on the main thread
(line numbers of v1.12.1):

| Level | Caller | What it runs |
|---|---|---|
| 1 | `AbstractMainTestClock.advanceScheduler` (`AbstractMainTestClock.kt:101`) | the test scheduler, which resumes the render loop |
| 2 | `withRenderLoop` (`ComposeUiTest.skiko.kt:303`) | `performFrame`, then `redraw()` |
| 3 | `redraw()` (`ComposeUiTest.skiko.kt:322`) | measure, layout and draw |

Each level is `performBlock` plus one `runMode(NSDefaultRunLoopMode, NSDate.new()!!)`.
`runMode:beforeDate:` turns the date into `seconds = date - CFAbsoluteTimeGetCurrent()`. With
`seconds <= 0` the run is a poll. With `seconds > 0` the run decides once, on entry, to wait with no
timeout, and relies on a one-shot timer that calls `CFRunLoopWakeUp` at the deadline. If that timer
fires before the nested level 3 run inside level 2's block has finished, level 3 takes or drops that
single wake-up. The outer run then waits in `mach_msg` with no timeout. In the hung test process
nothing else woke the main run loop. This is CoreFoundation's long-standing design; the open-source
`CFRunLoop.c` works the same way.

What is observed and what is inferred:

* Observed: in the hung iOS simulator test, all 162 samples of the main thread were the same:
  stuck in level 2's `runMode`, inside level 1's block, in `mach_msg`. The crash report shows that
  this wait had no timeout (receive options without `MACH_RCV_TIMEOUT`, timeout `0xffffffff`). In
  this CoreFoundation that happens only with `seconds > 0`.
* Inferred, not observed in the hung run: `NSDate.new()` (`-[__NSPlaceholderDate init]`) and
  `CFAbsoluteTimeGetCurrent()` compute the time from `clock_gettime(CLOCK_REALTIME)` with the same
  formula. So `seconds > 0` needs the wall clock to read at least 1 µs earlier inside `runMode` than
  in `NSDate.new()` a few µs before. On the Mac that ran the hung simulator (in macOS, not in the
  simulator), a probe that calls `NSDate.new()` and then `CFAbsoluteTimeGetCurrent()` in a loop
  caught this once in about 300 million pairs: the second read was 34 µs earlier. Other runs, about
  590 million pairs, caught none. This repository injects such a read (run 4) to show what follows:
  the same nesting then blocks at level 2, with the same frames as the hung simulator test.

Independent of the hang, `isOnUiThread()` being false on the main thread is wrong by itself:
`SkikoComposeUiTest.setContent` also always takes its "not on the UI thread" branch because of it.

## Fix

Proposed upstream in [compose-multiplatform-core#3682](https://github.com/JetBrains/compose-multiplatform-core/pull/3682). In short:

1. `isOnUiThread()`: `NSThread.isMainThread`, as other Compose Multiplatform iOS code does.
2. Where ui-test wants one pass of the main run loop, pass `NSDate.distantPast` (or call
   `CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.0, true)`). With `seconds <= 0` CoreFoundation polls
   and arms no timer, whatever the wall clock does and however deep the nesting.

Today every `runOnUiThread` on the main thread also runs one main run loop pass, and that pass runs
work queued on the main dispatch queue (where `Dispatchers.Main` sends work). Running the action
directly drops that pass, and `setContent` on the main thread then skips its `waitForIdle()`. If
`waitForIdle` should keep draining main-queue work, it needs an explicit pass as in 2.

## Environment

| | |
|---|---|
| Mac | Apple M5 Pro, macOS 27.2.1 (26B131), Xcode 27.1 (27A9275) |
| Compose Multiplatform | 1.12.1, 1.13.0-rc01 (`org.jetbrains.compose.ui:ui-test`, macosArm64) |
| Kotlin | 2.4.20 |
| Gradle | 9.6.1, JDK 25 |
| First seen | a `runComposeUiTest` test on an iOS 27.1 simulator (arm64), Compose Multiplatform 1.12.1 |

This repository was run on macOS only, not on an iOS simulator; the code it exercises
(`Synchronization.darwinMain.kt`) is the same for both. That file is identical at `v1.12.1`,
`release/1.13` (`81dc27113bb`) and `jb-main` (`4c3d5e41b5b`, 2026-11-30).

## License

MIT, see [LICENSE](LICENSE).
