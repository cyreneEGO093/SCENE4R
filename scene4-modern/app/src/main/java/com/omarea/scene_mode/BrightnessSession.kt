package com.omarea.scene_mode

/** One serialized owner for both per-app brightness options. Null value = mode only. */
internal class BrightnessSession(private val io: Port) {
    data class Backup(val mode: Int, val value: Int?)
    data class Target(val app: String, val independent: Boolean, val value: Int?)
    interface Port {
        fun load(): Backup?
        fun save(backup: Backup?): Boolean
        fun mode(): Int
        fun value(): Int
        fun setMode(mode: Int): Boolean
        fun setValue(value: Int): Boolean
        fun remember(app: String, value: Int)
    }

    private var active: Target? = null

    fun update(target: Target?): Boolean {
        val old = active
        val same = old != null && target != null &&
            old.app == target.app && old.independent == target.independent
        if (same && io.mode() == 0) return true
        if (old != null && !same && old.independent && io.mode() == 0) {
            val value = io.value()
            if (value >= 0) io.remember(old.app, value)
        }
        active = null

        // A persisted record without an active owner also covers process death.
        val backup = io.load()
        if (backup != null && !same) {
            if (!io.setMode(backup.mode)) return false
            if (backup.value != null && !io.setValue(backup.value)) return false
            if (!io.save(null)) return false
        }
        if (target == null) return true

        if (!same || backup == null) {
            val before = io.mode()
            if (before !in 0..1) return false
            val value = if (before == 0 && target.independent) io.value() else null
            if (value != null && value < 0) return false
            if (!io.save(Backup(before, value))) return false
        }
        if (!io.setMode(0)) return false
        if (target.independent && target.value != null && !io.setValue(target.value)) return false
        active = target
        return true
    }
}
