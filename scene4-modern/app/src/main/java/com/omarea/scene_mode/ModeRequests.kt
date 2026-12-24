package com.omarea.scene_mode

/** Only the latest foreground request can start work, retry or publish a result. */
internal class ModeRequests(
    private val enqueue: (Long, () -> Unit) -> Unit,
    private val valid: (String, String) -> Boolean,
    private val applyMode: (String, String) -> Boolean,
    private val report: (String, String, Boolean) -> Unit
) {
    private class Request(val app: String, val mode: String)
    @Volatile private var current: Request? = null
    private val backoff = longArrayOf(1000, 3000, 8000)

    fun cancel() { current = null }

    fun submit(app: String, mode: String, delayMs: Long = 0) {
        val request = Request(app, mode)
        current = request
        schedule(request, delayMs, 0)
    }

    private fun schedule(r: Request, delay: Long, attempt: Int) {
        enqueue(delay) {
            if (current === r && valid(r.app, r.mode)) {
                val ok = applyMode(r.app, r.mode)
                if (current === r && valid(r.app, r.mode)) {
                    report(r.app, r.mode, ok)
                    if (!ok && attempt < backoff.size) {
                        schedule(r, backoff[attempt], attempt + 1)
                    }
                }
            }
        }
    }
}
