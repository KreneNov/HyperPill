package io.github.hyperpill.anim

/**
 * Fits the native lockscreen clock above the cover. HyperOS shortens the clock itself first; this only
 * scales what is still too tall, around the top centre, and lifts it to the status bar.
 */
class ImmersiveClockTransform {
    private var endScale = 1f
    private var endY = 0f
    var scale = 1f
        private set
    var translationY = 0f
        private set

    /** The clock at its shortest, and the free area above the cover. False if there is nothing to fit. */
    fun fit(contentTop: Float, contentBottom: Float, regionTop: Float, regionBottom: Float): Boolean {
        reset()
        val height = contentBottom - contentTop
        val room = regionBottom - regionTop
        // Written so that NaN is rejected too.
        if (!(height > 0f && room > 0f)) return false
        endScale = (room / height).coerceAtMost(1f)
        endY = regionTop - contentTop * endScale
        return true
    }

    fun update(progress: Float) {
        val p = if (progress > 0f) progress.coerceAtMost(1f) else 0f
        scale = 1f + (endScale - 1f) * p
        translationY = endY * p
    }

    fun reset() {
        endScale = 1f
        endY = 0f
        update(0f)
    }
}
