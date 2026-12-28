package io.github.hyperpill.util

import android.os.Looper
import android.os.SystemClock
import java.util.Locale

/**
 * Zero-allocation inline main-thread profiler for HyperPill hot paths.
 * Emits zero logs under 6.0ms; logs a single warning line with sub-step breakdown
 * only when an execution exceeds 6.0ms.
 */
object PerfWatch {
    const val SLOW_THRESHOLD_NS: Long = 6_000_000L
    private const val MAX_DEPTH: Int = 8

    @PublishedApi internal val mainThread: Thread? = runCatching { Looper.getMainLooper()?.thread }.getOrNull()
    @PublishedApi internal var depth: Int = 0
    @PublishedApi internal val collectRowsNs = LongArray(MAX_DEPTH)
    @PublishedApi internal val loadIconNs = LongArray(MAX_DEPTH)
    @PublishedApi internal val extractColorNs = LongArray(MAX_DEPTH)

    @PublishedApi internal fun isMainMeasuring(): Boolean =
        mainThread != null && Thread.currentThread() === mainThread && depth > 0

    @PublishedApi internal fun beginFrame(): Int {
        if (mainThread == null || Thread.currentThread() !== mainThread) return -1
        val idx = depth
        if (idx >= MAX_DEPTH) return -1
        collectRowsNs[idx] = 0L
        loadIconNs[idx] = 0L
        extractColorNs[idx] = 0L
        depth = idx + 1
        return idx
    }

    @PublishedApi internal fun endFrame(name: String, frameIdx: Int, elapsedNs: Long) {
        var cNs = 0L
        var iNs = 0L
        var eNs = 0L
        if (frameIdx >= 0) {
            cNs = collectRowsNs[frameIdx]
            iNs = loadIconNs[frameIdx]
            eNs = extractColorNs[frameIdx]
            depth = frameIdx
            if (frameIdx > 0) {
                val parent = frameIdx - 1
                collectRowsNs[parent] += cNs
                loadIconNs[parent] += iNs
                extractColorNs[parent] += eNs
            }
        }
        if (elapsedNs > SLOW_THRESHOLD_NS) {
            logSlow(name, elapsedNs, cNs, iNs, eNs)
        }
    }

    inline fun <T> measure(name: String, block: () -> T): T {
        val frameIdx = beginFrame()
        val startNs = SystemClock.elapsedRealtimeNanos()
        return try {
            block()
        } finally {
            endFrame(name, frameIdx, SystemClock.elapsedRealtimeNanos() - startNs)
        }
    }

    fun startStep(): Long = if (isMainMeasuring()) SystemClock.elapsedRealtimeNanos() else 0L

    fun currentLoadIconNs(): Long = if (isMainMeasuring()) loadIconNs[depth - 1] else 0L

    fun finishCollectRows(startNs: Long, iconStartNs: Long = -1L) {
        if (startNs == 0L || !isMainMeasuring()) return
        val idx = depth - 1
        var delta = SystemClock.elapsedRealtimeNanos() - startNs
        if (iconStartNs >= 0L) {
            delta -= (loadIconNs[idx] - iconStartNs).coerceAtLeast(0L)
        }
        if (delta > 0L) {
            collectRowsNs[idx] += delta
        }
    }

    inline fun <T> measureLoadIcon(block: () -> T): T {
        val startNs = startStep()
        return try {
            block()
        } finally {
            if (startNs != 0L && isMainMeasuring()) {
                val delta = SystemClock.elapsedRealtimeNanos() - startNs
                if (delta > 0L) {
                    loadIconNs[depth - 1] += delta
                }
            }
        }
    }

    inline fun <T> measureExtractColor(block: () -> T): T {
        val startNs = startStep()
        return try {
            block()
        } finally {
            if (startNs != 0L && isMainMeasuring()) {
                val delta = SystemClock.elapsedRealtimeNanos() - startNs
                if (delta > 0L) {
                    extractColorNs[depth - 1] += delta
                }
            }
        }
    }

    fun logSlow(
        name: String,
        elapsedNs: Long,
        collectNs: Long = 0L,
        iconNs: Long = 0L,
        colorNs: Long = 0L
    ) {
        val ms = elapsedNs / 1_000_000.0
        val collectMs = collectNs / 1_000_000.0
        val iconMs = iconNs / 1_000_000.0
        val colorMs = colorNs / 1_000_000.0
        HyperLogger.w(
            String.format(
                Locale.US,
                "[HyperPill-Perf] slow %s=%.1fms (collectRows=%.1fms, loadIcon=%.1fms, extractColor=%.1fms)",
                name,
                ms,
                collectMs,
                iconMs,
                colorMs
            )
        )
    }
}
