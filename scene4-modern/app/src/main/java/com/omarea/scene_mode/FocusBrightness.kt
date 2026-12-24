package com.omarea.scene_mode

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import com.omarea.common.shell.KeepShellPublic
import com.omarea.library.basic.ScreenState
import com.omarea.store.SceneConfigStore
import com.omarea.store.SpfConfig

/** Resolve input focus independently of the large-window heuristic for CPU scheduling. */
internal class FocusBrightness(private val service: AccessibilityService) : BrightnessSession.Port {
    companion object {
        // Serialize service teardown and reconnect as well as window events.
        private val worker = Handler(HandlerThread("SceneBrightness").apply { start() }.looper)
        private const val MODE = Settings.System.SCREEN_BRIGHTNESS_MODE
        private const val LEVEL = Settings.System.SCREEN_BRIGHTNESS
    }

    private val context = service.applicationContext
    private val prefs = context.getSharedPreferences("scene_brightness_restore", Context.MODE_PRIVATE)
    private val excluded = context.getSharedPreferences(SpfConfig.SCENE_BLACK_LIST, Context.MODE_PRIVATE)
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val screen = ScreenState(context)
    private val store = SceneConfigStore(context)
    private val session = BrightnessSession(this)
    @Volatile private var suspended = false
    @Volatile private var closed = false
    @Volatile private var generation = 0L

    @Synchronized fun refresh(delay: Long = 120L) {
        if (closed) return
        generation++
        worker.removeCallbacksAndMessages(this)
        schedule(generation, if (suspended) 0L else delay, 0)
    }

    fun screen(on: Boolean) {
        suspended = !on
        refresh(0)
    }

    private fun schedule(id: Long, delay: Long, attempt: Int) {
        worker.postAtTime({
            if (closed || generation != id) return@postAtTime
            var unknown = false
            val target = try {
                if (suspended || !power.isInteractive || screen.isScreenLocked()) null
                else {
                    val focus = service.windows.firstOrNull { it.isFocused }
                    val pkg = if (focus?.type == AccessibilityWindowInfo.TYPE_APPLICATION)
                        focus.root?.packageName?.toString() else null
                    unknown = focus == null || (focus.type == AccessibilityWindowInfo.TYPE_APPLICATION && pkg == null)
                    if (pkg == null || pkg == context.packageName || excluded.contains(pkg)) null
                    else store.getAppConfig(pkg).let { cfg ->
                        if (cfg.aloneLight || cfg.disAutoLight)
                            BrightnessSession.Target(pkg, cfg.aloneLight, cfg.aloneLightValue.takeIf { it >= 0 })
                        else null
                    }
                }
            } catch (e: Exception) {
                unknown = true
                Log.w("Scene", "Window focus unavailable", e)
                null
            }
            if (closed || generation != id) return@postAtTime
            val ok = runCatching { session.update(target) }.getOrDefault(false)
            if ((!ok || unknown) && attempt < 3 && generation == id && !closed) {
                schedule(id, 300L shl attempt, attempt + 1)
            } else if (!ok) Log.w("Scene", "Brightness change unconfirmed; retaining restore record")
        }, this, android.os.SystemClock.uptimeMillis() + delay)
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        worker.removeCallbacksAndMessages(this)
        worker.post {
            if (!runCatching { session.update(null) }.getOrDefault(false))
                Log.w("Scene", "Brightness restore pending on next connection")
            store.close()
        }
    }

    override fun load(): BrightnessSession.Backup? {
        val mode = prefs.getInt("mode", -1)
        if (mode !in 0..1) return null
        return BrightnessSession.Backup(mode, prefs.getInt("level", -1).takeIf { it >= 0 })
    }

    override fun save(backup: BrightnessSession.Backup?): Boolean {
        val editor = prefs.edit().clear()
        if (backup != null) editor.putInt("mode", backup.mode).putInt("level", backup.value ?: -1)
        return editor.commit()
    }

    private fun read(key: String) = Settings.System.getInt(context.contentResolver, key, -1)

    private fun write(key: String, value: Int): Boolean {
        if (read(key) == value) return true
        runCatching { Settings.System.putInt(context.contentResolver, key, value) }
        if (read(key) == value) return true
        KeepShellPublic.doCmdSync("settings --user current put system $key $value")
        return read(key) == value
    }

    override fun mode() = read(MODE)
    override fun value() = read(LEVEL)
    override fun setMode(mode: Int) = write(MODE, mode)
    override fun setValue(value: Int) = write(LEVEL, value)
    override fun remember(app: String, value: Int) {
        // Update only the slider. A newer checkbox edit must not be reverted.
        store.writableDatabase.execSQL(
            "UPDATE scene_config3 SET light = ? WHERE id = ? AND alone_light = 1",
            arrayOf<Any>(value, app)
        )
    }
}
