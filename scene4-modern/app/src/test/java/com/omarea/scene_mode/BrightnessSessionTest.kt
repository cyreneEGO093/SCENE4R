package com.omarea.scene_mode

import org.junit.Assert.*
import org.junit.Test

internal class BrightnessSessionTest : BrightnessSession.Port {
    private var backup: BrightnessSession.Backup? = null
    private var systemMode = 1
    private var level = 80
    private var writable = true
    private var canSave = true
    private var remembered = -1
    private val game = BrightnessSession.Target("A", false, null)
    private val session = BrightnessSession(this)

    override fun load() = backup
    override fun save(backup: BrightnessSession.Backup?): Boolean {
        if (canSave) this.backup = backup
        return canSave
    }
    override fun mode() = systemMode
    override fun value() = level
    override fun setMode(mode: Int): Boolean {
        if (writable) systemMode = mode
        return writable
    }
    override fun setValue(value: Int): Boolean { level = value; return true }
    override fun remember(app: String, value: Int) { remembered = value }

    @Test fun focusRoundTripAndRepeatedEvents() {
        for (initial in 0..1) {
            systemMode = initial
            repeat(2) {
                assertTrue(session.update(game))
                assertTrue(session.update(game))
                assertEquals(0, systemMode)
                assertTrue(session.update(null))
                assertEquals(initial, systemMode)
                assertNull(backup)
            }
        }
    }

    @Test fun modeOnlyPreservesSlider() {
        systemMode = 0
        session.update(game)
        level = 150
        session.update(null)
        assertEquals(150, level)
        assertEquals(0, systemMode)
    }

    @Test fun failureKeepsBackupAcrossRestart() {
        session.update(game)
        writable = false
        assertFalse(session.update(null))
        assertEquals(1, backup?.mode)
        writable = true
        assertTrue(BrightnessSession(this).update(null))
        assertEquals(1, systemMode)
        assertNull(backup)
    }

    @Test fun noWriteWithoutBackup() {
        canSave = false
        assertFalse(session.update(game))
        assertEquals(1, systemMode)
    }

    @Test fun independentLevelIsRememberedAndRestored() {
        systemMode = 0
        val other = BrightnessSession.Target("B", true, 110)
        session.update(other)
        assertEquals(110, level)
        level = 125
        session.update(other)
        session.update(game)
        assertEquals(125, remembered)
        assertEquals(80, level)
        session.update(null)
        assertEquals(0, systemMode)
    }
}
