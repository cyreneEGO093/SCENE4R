package com.omarea.scene_mode

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.os.Looper
import android.widget.Toast
import com.omarea.Scene
import com.omarea.data.EventBus
import com.omarea.data.EventType
import com.omarea.data.GlobalStatus
import com.omarea.data.IEventReceiver
import com.omarea.library.basic.InputMethodApp
import com.omarea.library.basic.ScreenState
import com.omarea.store.SceneConfigStore
import com.omarea.store.SpfConfig
import com.omarea.vtools.AccessibilityScenceMode
import com.omarea.vtools.R
import java.util.*
import kotlin.collections.ArrayList

/**
 *
 * Created by helloklf on 2016/10/1.
 */
class AppSwitchHandler(private var context: AccessibilityScenceMode, override val isAsync: Boolean = false) : ModeSwitcher(), IEventReceiver {
    @Volatile private var lastPackage: String? = null
    @Volatile private var closed = false
    private var spfPowercfg = context.getSharedPreferences(SpfConfig.POWER_CONFIG_SPF, Context.MODE_PRIVATE)
    private var sceneBlackList = context.getSharedPreferences(SpfConfig.SCENE_BLACK_LIST, Context.MODE_PRIVATE)
    private val spfGlobal: SharedPreferences
        get() {
            return Scene.globalConfig
        }
    private var ignoredList = ArrayList<String>()
    private val dynamicCore: Boolean
        get() {
            return spfGlobal.getBoolean(SpfConfig.GLOBAL_SPF_DYNAMIC_CONTROL, SpfConfig.GLOBAL_SPF_DYNAMIC_CONTROL_DEFAULT)
        }
    @Volatile private var firstMode = spfGlobal.getString(SpfConfig.GLOBAL_SPF_POWERCFG_FIRST_MODE, BALANCE)
    @Volatile private var screenOn = false
    @Volatile private var lastScreenOnOff: Long = 0

    //屏幕关闭后切换网络延迟（ms）
    private val SCREEN_OFF_SWITCH_NETWORK_DELAY: Long = 25000
    private var handler = Handler(Looper.getMainLooper())
    private var notifyHelper = AlwaysNotification(context, true)
    private val sceneMode = SceneMode.getNewInstance(context, SceneConfigStore(context))!!
    private var timer: Timer? = null
    private var sceneAppChanged: BroadcastReceiver? = null
    private var screenState = ScreenState(context)

    /**
     * 更新设置
     */
    private fun updateConfig() {
        requests.cancel()
        worker.post { clearInitedState() }
        firstMode = spfGlobal.getString(SpfConfig.GLOBAL_SPF_POWERCFG_FIRST_MODE, BALANCE)

        initConfig()
        // Scene's own window may have been ignored, so no new APP_SWITCH is guaranteed.
        lastPackage?.let { autoToggleMode(it, immediate = true) }
        EventBus.publish(EventType.STATE_RESUME)
        worker.post { if (!closed && screenOn) notifyHelper.setNotify(true) }
        stopTimer()
        startTimer()
    }

    private fun startTimer() {
        if (timer == null && screenOn && screenState.isScreenOn()) {
            if (screenOn) {
                timer = Timer(true).apply {
                    val interval = 6
                    scheduleAtFixedRate(object : TimerTask() {
                        private var ticks = 0
                        override fun run() {
                            updateModeNoitfy(true) // 耗电统计 定时更新通知显示

                            ticks += interval
                            ticks %= 60
                            if (ticks == 0) {
                                sceneMode.clearFreezeAppTimeLimit()
                            }
                        }
                    }, 0, interval * 1000L)
                }
            }
        }
    }

    private fun stopTimer() {
        try {
            if (timer != null) {
                timer!!.cancel()
                timer!!.purge()
                timer = null
            }
        } catch (ex: Exception) {
        }
    }

    /**
     * 屏幕关闭时执行
     */
    private fun onScreenOff() {
        if (!screenOn)
            return

        requests.cancel()
        screenOn = false
        lastScreenOnOff = System.currentTimeMillis()
        sceneMode.onScreenOff()
        val offAt = lastScreenOnOff

        handler.postDelayed({
            onScreenOffCloseNetwork()
        }, SCREEN_OFF_SWITCH_NETWORK_DELAY + 1000)

        handler.postDelayed({
            if (!screenOn && lastScreenOnOff == offAt) {
                notifyHelper.hideNotify()
                stopTimer()
                setDelayFreezeApps()

                // 息屏后自动切换为省电模式
                if (dynamicCore) {
                    val sleepMode = spfGlobal.getString(SpfConfig.GLOBAL_SPF_POWERCFG_SLEEP_MODE, POWERSAVE)
                    if (sleepMode != null && sleepMode != IGONED) {
                        worker.post {
                            if (!closed && !screenOn && offAt == lastScreenOnOff && dynamicCore)
                                executeMode(sleepMode, "")
                        }
                    }
                }
            }
        }, 10000)
    }

    /**
     * 屏幕关闭后 - 关闭网络
     */
    private fun onScreenOffCloseNetwork() {
        if (!screenOn) {
            if (System.currentTimeMillis() - lastScreenOnOff >= SCREEN_OFF_SWITCH_NETWORK_DELAY) {
                sceneMode.onScreenOffDelay()
                System.gc()
            }
        }
    }

    /**
     * 点亮屏幕且解锁后执行
     */
    private fun onScreenOn() {
        lastScreenOnOff = System.currentTimeMillis()
        requests.cancel()
        lastPackage = null

        handler.postDelayed({
            if (screenOn) {
                if (dynamicCore) {
                    sceneMode.cancelFreezeAppThread()
                }
                EventBus.publish(EventType.STATE_RESUME)
                if (lastPackage == null && !screenState.isScreenLocked() && GlobalStatus.lastPackageName.isNotEmpty()) {
                    onFocusedAppChanged(GlobalStatus.lastPackageName)
                }
            }
        }, 1000)
        sceneMode.onScreenOn()

        if (!screenOn) {
            screenOn = true
            startTimer() // 屏幕开启后开始定时更新通知
            worker.post { if (!closed) updateModeNoitfy() }
        }
    }

    private fun setDelayFreezeApps() {
        val delay = spfGlobal.getInt(SpfConfig.GLOBAL_SPF_FREEZE_DELAY, 0)
        SceneMode.FreezeAppThread(context.applicationContext, true, if (delay > 0) (delay * 60) else 0).start()
    }

    /**
     * 更新通知
     */
    private fun updateModeNoitfy(saveLog: Boolean = false) {
        if (screenOn) {
            notifyHelper.notify(saveLog)
        }
    }

    private val modeThread = HandlerThread("SceneModes").apply { start() }
    private val worker = Handler(modeThread.looper)
    private fun desired(app: String) = spfPowercfg.getString(app, firstMode) ?: BALANCE

    private val requests = ModeRequests(
        enqueue = { ms, work -> worker.postDelayed({ work() }, ms) },
        valid = { app, mode ->
            !closed && screenOn && lastPackage == app && dynamicCore &&
                !sceneBlackList.contains(app) && desired(app) == mode && screenState.isScreenOn()
        },
        applyMode = { app, mode ->
            try {
                modeConfigCompleted() && executeMode(mode, app)
            } catch (e: Exception) {
                Log.e("Scene", "Mode request failed: $app -> $mode", e)
                false
            }
        },
        report = { app, mode, ok ->
            if (!ok) Log.w("Scene", "Mode not confirmed: $app -> $mode")
            updateModeNoitfy()
        }
    )

    private fun autoToggleMode(app: String, immediate: Boolean = false) {
        requests.cancel()
        if (!screenOn || sceneBlackList.contains(app)) return
        worker.post {
            if (!closed && screenOn && lastPackage == app) setCurrentPowercfgApp(app)
        }
        val mode = desired(app)
        if (dynamicCore && mode != IGONED) {
            val delayed = !immediate && spfGlobal.getBoolean(SpfConfig.GLOBAL_SPF_DYNAMIC_CONTROL_DELAY, false)
            requests.submit(app, mode, if (delayed) 5000L else 0L)
        }
        worker.post { if (!closed && lastPackage == app) updateModeNoitfy() }
    }

    override fun onReceive(eventType: EventType, data: HashMap<String, Any>?) {
        if (closed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onReceive(eventType, data) }
            return
        }
        when (eventType) {
            EventType.APP_SWITCH ->
                onFocusedAppChanged(GlobalStatus.lastPackageName)
            EventType.SCREEN_ON -> {
                onScreenOn()
            }
            EventType.SCREEN_OFF -> {
                onScreenOff()
            }
            EventType.SCENE_CONFIG -> {
                updateConfig()
                Scene.toast("性能调节配置已更新", Toast.LENGTH_SHORT)
            }
            EventType.SCENE_APP_CONFIG -> {
                data?.run {
                    if (containsKey("app")) {
                        val app = get("app")?.toString()
                        if (app != null && app == lastPackage && containsKey("mode")) {
                            autoToggleMode(app, immediate = true)
                        }
                        if (app != null && (app == lastPackage || lastPackage == null || lastPackage == "com.android.systemui")) {
                            sceneMode.onAppEnter(app, true)
                        } else {
                            sceneMode.updateAppConfig()
                        }
                    }
                }
            }
            else -> return
        }
    }

    override fun eventFilter(eventType: EventType): Boolean {
        return when (eventType) {
            EventType.APP_SWITCH, EventType.SCREEN_OFF, EventType.SCREEN_ON, EventType.SCENE_CONFIG, EventType.SCENE_APP_CONFIG -> true
            else -> false
        }
    }

    override fun onSubscribe() {

    }

    override fun onUnsubscribe() {
        closed = true
        requests.cancel()
        handler.removeCallbacksAndMessages(null)
        worker.removeCallbacksAndMessages(null)
        modeThread.quitSafely()
        sceneMode.clearState()
        notifyHelper.hideNotify()
        stopTimer()
        if (sceneAppChanged != null) {
            context.unregisterReceiver(sceneAppChanged)
            sceneAppChanged = null
        }
        EventBus.unsubscribe(notifyHelper)
        EventBus.unsubscribe(this)
    }

    /**
     * 焦点应用改变
     */
    private fun onFocusedAppChanged(packageName: String) {
        if (!screenOn && screenState.isScreenOn()) {
            onScreenOn() // 如果切换应用时发现屏幕出于开启状态 而记录的状态是关闭，通知开启
        }

        if (!screenOn || packageName.isBlank() || packageName == context.packageName ||
            ignoredList.contains(packageName)) return
        if (sceneBlackList.contains(packageName)) {
            requests.cancel()
            lastPackage = null
            return
        }
        if (lastPackage == packageName) return
        lastPackage = packageName

        autoToggleMode(packageName)
        sceneMode.onAppEnter(packageName)
    }

    @SuppressLint("ApplySharedPref")
    private fun initConfig() {
        ignoredList.clear()
        // 添加强制忽略列表
        ignoredList.addAll(context.resources.getStringArray(R.array.powercfg_force_igoned))
        // 添加输入法到忽略列表
        ignoredList.addAll(InputMethodApp(context).getInputMethods())

        if (spfPowercfg.all.isEmpty()) {
            for (item in context.resources.getStringArray(R.array.powercfg_igoned)) {
                spfPowercfg.edit().putString(item, IGONED).apply()
            }
            for (item in context.resources.getStringArray(R.array.powercfg_fast)) {
                spfPowercfg.edit().putString(item, FAST).apply()
            }
            for (item in context.resources.getStringArray(R.array.powercfg_game)) {
                spfPowercfg.edit().putString(item, PERFORMANCE).apply()
            }
            for (item in context.resources.getStringArray(R.array.powercfg_powersave)) {
                spfPowercfg.edit().putString(item, POWERSAVE).apply()
            }
        }

        worker.post {
            if (closed || !dynamicCore) return@post
            // A transient Root failure must not silently disable dynamic mode.
            if (modeConfigCompleted()) {
                val installer = CpuConfigInstaller()
                if (installer.outsideConfigInstalled()) {
                    installer.configCodeVerify()
                }
                initPowerCfg()
            }
            spfGlobal.edit().putString(SpfConfig.GLOBAL_SPF_POWERCFG, "").commit()
        }
    }

    init {
        screenState = ScreenState(context)

        updateModeNoitfy() // 服务启动后 更新通知

        initConfig()

        EventBus.subscribe(notifyHelper)
        EventBus.subscribe(this)
        handler.post { if (!closed) EventBus.publish(EventType.STATE_RESUME) }
    }
}
