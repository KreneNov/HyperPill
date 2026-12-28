package io.github.hyperpill.util

import android.util.Log
import de.robv.android.xposed.XposedBridge

object HyperLogger {
    const val TAG = "[HyperPill]"
    const val VERBOSE_DIAGNOSTIC_LOG = false

    private val hasXposedBridge: Boolean by lazy {
        runCatching {
            Class.forName("de.robv.android.xposed.XposedBridge")
            true
        }.getOrDefault(false)
    }

    private object XposedLogSink {
        fun log(line: String) {
            runCatching { XposedBridge.log(line) }
        }
    }

    inline fun d(lazyMessage: () -> String) {
        if (!VERBOSE_DIAGNOSTIC_LOG) return
        i(lazyMessage())
    }

    fun i(message: String) {
        runCatching { Log.i(TAG, message) }
        if (hasXposedBridge) {
            XposedLogSink.log("$TAG $message")
        }
    }

    fun w(message: String, throwable: Throwable? = null) {
        runCatching {
            if (throwable != null) {
                Log.w(TAG, message, throwable)
                if (hasXposedBridge) {
                    XposedLogSink.log("$TAG WARN: $message | ${throwable.javaClass.simpleName}: ${throwable.message}")
                }
            } else {
                Log.w(TAG, message)
                if (hasXposedBridge) {
                    XposedLogSink.log("$TAG WARN: $message")
                }
            }
        }
    }

    fun e(message: String, throwable: Throwable? = null) {
        runCatching {
            if (throwable != null) {
                Log.e(TAG, message, throwable)
                if (hasXposedBridge) {
                    XposedLogSink.log("$TAG ERROR: $message | ${Log.getStackTraceString(throwable)}")
                }
            } else {
                Log.e(TAG, message)
                if (hasXposedBridge) {
                    XposedLogSink.log("$TAG ERROR: $message")
                }
            }
        }
    }

    inline fun <T> safeRun(context: String, block: () -> T): T? {
        return runCatching(block)
            .onFailure { e("Failure in $context", it) }
            .getOrNull()
    }
}
