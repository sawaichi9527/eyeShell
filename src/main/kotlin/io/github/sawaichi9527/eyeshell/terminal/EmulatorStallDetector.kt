package io.github.sawaichi9527.eyeshell.terminal

import java.util.logging.Level
import java.util.logging.Logger

/** Outcome of one watchdog sample. */
internal enum class StallSample {
    /** Healthy: idle poll loop, a runnable thread, or fewer repeated samples than the threshold. */
    NONE,

    /** A non-idle blocked stack repeated for the first time; worth recording even if it recovers. */
    SUSPECTED,

    /** The threshold was reached: treat the terminal as failed. */
    STALLED,
}

/**
 * Decides whether the terminal emulator thread has stopped making progress.
 *
 * The normal quiet state is a short poll loop that sleeps between `ready()` checks, so a repeated
 * `Thread.sleep` under `SessionTtyConnector.readLoop` is **not** a stall. A thread that repeats any
 * other stack while blocked or waiting is: that is a reader stuck on a lock, a channel read, or a
 * synchronized-output block, and the tab will never update again.
 *
 * A runnable thread is never reported, because a busy emulator is still making progress (even a long
 * parse shows a moving stack only at coarse resolution, so treating it as a stall would disconnect
 * healthy sessions).
 *
 * The first repeated observation is reported as [StallSample.SUSPECTED] so a user who closes the tab
 * early still leaves a stack trace in the log; the confirmed [StallSample.STALLED] follows after
 * [requiredSamples] identical samples.
 */
internal class EmulatorStallDetector(
    internal val requiredSamples: Int = 3,
) {
    private var signature: String? = null
    private var repeats = 0
    private var lastProgress: Long = Long.MIN_VALUE
    private var reportState = ReportState.NONE

    private enum class ReportState { NONE, SUSPECTED, STALLED }

    /**
     * [progress] is a monotonic counter of characters the emulator has consumed. A thread that is
     * blocked in a native channel read often reports `RUNNABLE` on Windows, so the state alone
     * cannot distinguish "busy" from "stuck"; only actual progress can.
     */
    fun sample(state: Thread.State, frames: List<String>, progress: Long): StallSample {
        if (state == Thread.State.NEW || isIdle(frames)) {
            reset(progress)
            return StallSample.NONE
        }
        val current = frames.joinToString("\n")
        val progressed = progress != lastProgress
        if (signature == null || progressed) {
            // First observation, or the emulator consumed something since the last sample: healthy.
            lastProgress = progress
            signature = current
            repeats = 1
            reportState = ReportState.NONE
            return StallSample.NONE
        }
        if (current == signature) {
            repeats += 1
        } else {
            signature = current
            repeats = 1
            // A different blocked stack is a new episode worth reporting, but a confirmed stall
            // stays confirmed for this session.
            if (reportState == ReportState.SUSPECTED) reportState = ReportState.NONE
        }
        if (repeats >= requiredSamples && reportState != ReportState.STALLED) {
            reportState = ReportState.STALLED
            return StallSample.STALLED
        }
        if (repeats == 2 && reportState == ReportState.NONE) {
            reportState = ReportState.SUSPECTED
            return StallSample.SUSPECTED
        }
        return StallSample.NONE
    }

    fun reset(progress: Long = lastProgress) {
        signature = null
        repeats = 0
        reportState = ReportState.NONE
        lastProgress = progress
    }

    internal companion object {
        private const val SLEEP_FRAME = "java.lang.Thread.sleep"
        private const val READ_LOOP_FRAME = "SessionTtyConnector.readLoop"

        /** The healthy idle state: polling in `readLoop`, asleep between ready() checks. */
        fun isIdle(frames: List<String>): Boolean {
            val top = frames.firstOrNull() ?: return false
            return top.startsWith(SLEEP_FRAME) && frames.any { it.contains(READ_LOOP_FRAME) }
        }
    }
}

/**
 * Samples the emulator thread from outside, so a thread that is blocked cannot be the one that
 * reports its own stall. [thread] returns the emulator thread once the connector has seen it.
 */
internal class EmulatorWatchdog(
    private val thread: () -> Thread?,
    /** Monotonic count of consumed characters, so a native read that reports RUNNABLE is still caught. */
    private val progress: () -> Long = { 0 },
    private val intervalMillis: Long = SAMPLE_INTERVAL_MILLIS,
    private val detector: EmulatorStallDetector = EmulatorStallDetector(),
    private val onStall: (List<String>) -> Unit,
) {
    private val running = java.util.concurrent.atomic.AtomicBoolean()
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread.ofVirtual().name("eyeshell-emulator-watchdog").start {
            while (running.get()) {
                try {
                    Thread.sleep(intervalMillis)
                } catch (_: InterruptedException) {
                    return@start
                }
                val sampled = thread() ?: continue
                if (!sampled.isAlive) {
                    detector.reset()
                    continue
                }
                val frames = sampled.stackTrace.map { "${it.className}.${it.methodName}" }
                when (detector.sample(sampled.state, frames, progress())) {
                    StallSample.SUSPECTED -> logger.log(
                        Level.WARNING,
                        buildString {
                            append("Terminal emulator thread ")
                            append(sampled.name)
                            append(" has made no progress for ${intervalMillis / 1000}s (")
                            append(sampled.state)
                            append("); sampling again, stack:")
                            frames.forEach { frame -> append("\n    at ").append(frame) }
                        },
                    )

                    StallSample.STALLED -> {
                        onStall(frames)
                    }

                    StallSample.NONE -> Unit
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    private companion object {
        const val SAMPLE_INTERVAL_MILLIS = 5_000L
        val logger: Logger = Logger.getLogger(EmulatorWatchdog::class.java.name)
    }
}

/** One render sample: characters handed to the emulator and paints the panel performed. */
internal data class RepaintSample(val consumedCharacters: Long, val paints: Long)

/**
 * Detects a channel that has exhausted its flow-control credit in both directions: nothing arrives,
 * our input is queued, and the peer is blocked on us while we are blocked on it. Sampling uses the
 * channel windows rather than thread state, because both threads are "healthy" (idle) in that state.
 *
 * The caller decides how to recover; eyeShell closes the session and marks the tab `Failed`, which
 * keeps the scrollback and lets Enter reconnect in place.
 */
internal class FlowControlWatchdog(
    private val sample: () -> io.github.sawaichi9527.eyeshell.terminal.TerminalFlowControl?,
    private val intervalMillis: Long = SAMPLE_INTERVAL_MILLIS,
    private val requiredSamples: Int = REQUIRED_SAMPLES,
    private val onStuck: (io.github.sawaichi9527.eyeshell.terminal.TerminalFlowControl) -> Unit,
) {
    private val running = java.util.concurrent.atomic.AtomicBoolean()
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread.ofVirtual().name("eyeshell-flow-watchdog").start {
            var stuckSamples = 0
            var reported = false
            while (running.get()) {
                try {
                    Thread.sleep(intervalMillis)
                } catch (_: InterruptedException) {
                    return@start
                }
                val flow = sample()
                if (flow == null || !isExhausted(flow)) {
                    stuckSamples = 0
                    reported = false
                    continue
                }
                stuckSamples += 1
                if (stuckSamples >= requiredSamples && !reported) {
                    reported = true
                    onStuck(flow)
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    internal companion object {
        const val SAMPLE_INTERVAL_MILLIS = 5_000L
        const val REQUIRED_SAMPLES = 12

        /** The peer cannot send (local credit gone) or we cannot send (remote credit gone). */
        fun isExhausted(flow: io.github.sawaichi9527.eyeshell.terminal.TerminalFlowControl): Boolean =
            flow.localWindow <= 0 || flow.remoteWindow <= 0
    }
}

/** State of the terminal's scrolling region. */
internal data class ScrollRegionSample(
    val top: Int,
    val bottom: Int,
    val height: Int,
    val alternateScreen: Boolean,
    /** One-based cursor row, used to tell a region the program still owns from an abandoned one. */
    val cursorY: Int = top,
    val originMode: Boolean = false,
) {
    /** A program that exited mid-screen leaves a region that does not cover the whole screen. */
    val isShortened: Boolean
        get() = !alternateScreen && (top > 1 || bottom < height)

    /** True when the cursor sits outside the region, where a line feed can no longer scroll. */
    val cursorOutsideRegion: Boolean
        get() = cursorY > bottom || cursorY < top
}

/**
 * Watches for a shortened scroll region that survives its program. Everything written afterwards is
 * confined to the region's bottom row, so the tab looks frozen while the session is perfectly
 * healthy — and a reconnect into the same widget used to inherit the state.
 */
internal class ScrollRegionWatchdog(
    private val sample: () -> ScrollRegionSample?,
    private val intervalMillis: Long = SAMPLE_INTERVAL_MILLIS,
    private val requiredSamples: Int = REQUIRED_SAMPLES,
    /**
     * A cursor outside the region can never scroll again, so the state is certainly broken; a
     * program that still owns its region keeps the cursor inside it.
     */
    private val requiredSamplesOutsideRegion: Int = REQUIRED_SAMPLES_OUTSIDE_REGION,
    private val onShortened: (ScrollRegionSample) -> Unit,
) {
    private val running = java.util.concurrent.atomic.AtomicBoolean()
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread.ofVirtual().name("eyeshell-scroll-region-watchdog").start {
            var samples = 0
            var reported = false
            while (running.get()) {
                try {
                    Thread.sleep(intervalMillis)
                } catch (_: InterruptedException) {
                    return@start
                }
                val current = sample()
                if (current == null || !current.isShortened) {
                    samples = 0
                    reported = false
                    continue
                }
                samples += 1
                val required = if (current.cursorOutsideRegion) {
                    requiredSamplesOutsideRegion
                } else {
                    requiredSamples
                }
                if (samples >= required && !reported) {
                    reported = true
                    onShortened(current)
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    internal companion object {
        const val SAMPLE_INTERVAL_MILLIS = 5_000L

        /** 30 s is long enough that no interactive program is mid-screen by accident. */
        const val REQUIRED_SAMPLES = 6

        /**
         * 10 s when the cursor already sits outside the region: no line feed can scroll there, so the
         * only program that could still own it is one that is about to rewrite its own margins.
         */
        const val REQUIRED_SAMPLES_OUTSIDE_REGION = 2
    }
}

/**
 * Detects the "consumed but never painted" state: output keeps arriving and the emulator keeps
 * parsing it, yet the panel does not repaint, so the user sees a frozen screen while the tab still
 * says Connected and the rest of the window works.
 */
internal class RepaintWatchdog(
    private val sample: () -> RepaintSample?,
    private val intervalMillis: Long = SAMPLE_INTERVAL_MILLIS,
    private val onStuck: (RepaintSample) -> Unit,
) {
    private val running = java.util.concurrent.atomic.AtomicBoolean()
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread.ofVirtual().name("eyeshell-repaint-watchdog").start {
            var last: RepaintSample? = null
            while (running.get()) {
                try {
                    Thread.sleep(intervalMillis)
                } catch (_: InterruptedException) {
                    return@start
                }
                val current = sample() ?: run {
                    // Not on screen (hidden, minimized, occluded): no paint is expected, and the
                    // numbers before the window disappeared must not be compared with the ones after
                    // it returns. A hidden window used to look exactly like a stalled renderer.
                    last = null
                    continue
                }
                val previous = last
                last = current
                if (previous == null) continue
                val consumedGrew = current.consumedCharacters > previous.consumedCharacters
                val painted = current.paints > previous.paints
                if (consumedGrew && !painted) {
                    onStuck(current)
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    private companion object {
        const val SAMPLE_INTERVAL_MILLIS = 5_000L
    }
}
