package com.omarea.scene_mode

import org.junit.Assert.*
import org.junit.Test

class ModeRequestsTest {
    private val queue = ArrayDeque<Pair<Long, () -> Unit>>()
    private val attempts = mutableListOf<String>()
    private val results = mutableListOf<Boolean>()
    private var ready = true
    private var enabled = true
    private val modes = ModeRequests(
        { ms, work -> queue.addLast(ms to work) },
        { _, _ -> enabled },
        { app, mode -> attempts.add("$app/$mode"); ready },
        { _, _, ok -> results.add(ok) }
    )
    private fun next() = queue.removeFirst().second.invoke()

    @Test fun sameModeNewPackageInvalidatesDelayedTask() {
        modes.submit("A", "performance", 5000)
        modes.submit("B", "performance")
        next()
        next()
        assertEquals(listOf("B/performance"), attempts)
    }

    @Test fun failedWriteRetriesAndCanRecover() {
        ready = false
        modes.submit("A", "performance")
        next()
        assertEquals(1000L, queue.first().first)
        ready = true
        next()
        assertEquals(listOf(false, true), results)
        assertTrue(queue.isEmpty())
    }

    @Test fun retryBudgetIsFinite() {
        ready = false
        modes.submit("A", "performance")
        repeat(4) { next() }
        assertTrue(queue.isEmpty())
        assertEquals(4, attempts.size)
    }

    @Test fun offOrDisabledRejectsWork() {
        modes.submit("A", "performance")
        modes.cancel()
        next()
        modes.submit("B", "performance")
        enabled = false
        next()
        assertTrue(attempts.isEmpty())
    }
}
