package com.example.gemini.data.vscreen

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Application
import android.app.Instrumentation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.lang.reflect.Method

/**
 * Hidden Android APIs the virtual screen helper needs, by reflection (the same calls scrcpy makes from its shell
 * process). Only used inside the helper process ([VScreenService]), which runs as the shell user or root and isn't
 * subject to the hidden-API limits of apps. Everything fails softly with an exception message the app can show.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi", "NewApi")
internal object VScreenHidden {
    private const val TAG = "VScreenHelper"
    const val SHELL_PACKAGE = "com.android.shell"

    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* (some hidden), see docs/vscreen/01-android-apis.md
    const val FLAG_PUBLIC = 1
    const val FLAG_PRESENTATION = 1 shl 1
    const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
    const val FLAG_SUPPORTS_TOUCH = 1 shl 6
    const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
    const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val FLAG_TRUSTED = 1 shl 10
    const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
    const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val FLAG_OWN_FOCUS = 1 shl 14
    const val FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15
    /** Android 15+: using the display doesn't take the top focus from the phone's screen (keyboard, keys stay there). */
    const val FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    private const val IME_POLICY_HIDE = 2
    private const val INJECT_ASYNC = 0

    // ---------------- a system context ----------------

    private val activityThreadClass by lazy { Class.forName("android.app.ActivityThread") }
    /** True when this process had no ActivityThread and got a fake one (ADB / root mode). */
    private var fakeThread = false

    /**
     * The process's ActivityThread: Shizuku's user service starter already made one (systemMain); a bare app_process
     * (ADB / root mode) gets a fake one, like scrcpy does.
     */
    private val activityThread: Any by lazy {
        val current = runCatching { activityThreadClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
        current ?: run {
            val ctor = activityThreadClass.getDeclaredConstructor().apply { isAccessible = true }
            val thread = ctor.newInstance()
            activityThreadClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            activityThreadClass.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
            fillWorkarounds(thread)
            fakeThread = true
            thread
        }
    }

    private fun fillWorkarounds(thread: Any) {
        if (Build.VERSION.SDK_INT >= 31) runCatching {
            val ctor = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")).apply { isAccessible = true }
            activityThreadClass.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, ctor.newInstance(thread))
        }
        runCatching {
            val bindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val data = bindDataClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            bindDataClass.getDeclaredField("appInfo").apply { isAccessible = true }.set(data, ApplicationInfo().apply { packageName = SHELL_PACKAGE })
            activityThreadClass.getDeclaredField("mBoundApplication").apply { isAccessible = true }.set(thread, data)
        }
    }

    private val systemContext: Context by lazy {
        activityThreadClass.getMethod("getSystemContext").invoke(activityThread) as Context
    }

    /** A context that says it is the shell package (root has no package; Android accepts the shell's for it). */
    val context: Context by lazy {
        val c = ShellContext(systemContext)
        if (fakeThread) runCatching {
            val app = Instrumentation.newApplication(Application::class.java, c)
            activityThreadClass.getDeclaredField("mInitialApplication").apply { isAccessible = true }.let { f ->
                if (f.get(activityThread) == null) f.set(activityThread, app)
            }
        }
        c
    }

    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PACKAGE
        override fun getOpPackageName(): String = SHELL_PACKAGE
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(if (Process.myUid() == 2000) SHELL_PACKAGE else null).build()
        override fun getSystemService(name: String): Any? {
            val service = super.getSystemService(name) ?: return null
            // ActivityManager & co. pass their context's package on: make it ours
            if (name == ACTIVITY_SERVICE) runCatching {
                service.javaClass.getDeclaredField("mContext").apply { isAccessible = true }.set(service, this)
            }
            return service
        }
    }

    /** Builds the context and input manager now: must run on the helper's main (Looper) thread. */
    fun warmUp() {
        context
        runCatching { inputManager }
    }

    // ---------------- services ----------------

    private fun service(name: String, iface: String): IInterface {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name) as IBinder?
            ?: throw IllegalStateException("system service $name not found")
        return Class.forName("$iface\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder) as IInterface
    }

    private val activityManager: IInterface by lazy { service(Context.ACTIVITY_SERVICE, "android.app.IActivityManager") }
    private val activityTaskManager: IInterface by lazy { service("activity_task", "android.app.IActivityTaskManager") }
    private val windowManager: IInterface by lazy { service(Context.WINDOW_SERVICE, "android.view.IWindowManager") }
    private val inputManager: InputManager by lazy { context.getSystemService(Context.INPUT_SERVICE) as InputManager }

    // ---------------- display ----------------

    /** The flags for this Android version (scrcpy's set for --new-display, without system decorations). */
    fun displayFlags(trusted: Boolean): Int {
        var f = FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
            FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL
        if (trusted) f = f or FLAG_TRUSTED
        if (Build.VERSION.SDK_INT >= 31) f = f or FLAG_OWN_DISPLAY_GROUP
        if (Build.VERSION.SDK_INT >= 33) f = f or FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED
        if (Build.VERSION.SDK_INT >= 34) f = f or FLAG_OWN_FOCUS or FLAG_DEVICE_DISPLAY_GROUP
        if (Build.VERSION.SDK_INT >= 35 && trusted) f = f or FLAG_STEAL_TOP_FOCUS_DISABLED
        return f
    }

    fun createDisplay(name: String, width: Int, height: Int, dpi: Int, surface: Surface, flags: Int): VirtualDisplay {
        val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
        val dm = ctor.newInstance(context) as DisplayManager
        return dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
            ?: throw IllegalStateException("Android returned no virtual display")
    }

    /** No keyboard for the display (Android 12+): typing goes through accessibility, nothing pops up on the phone. */
    fun hideIme(displayId: Int): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            windowManager.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(windowManager, displayId, IME_POLICY_HIDE)
            true
        }.onFailure { Log.w(TAG, "setDisplayImePolicy: ${it.cause ?: it}") }.getOrDefault(false)
    }

    /**
     * Keeps the display's own power group awake (Android 12+, FLAG_OWN_DISPLAY_GROUP): without it, that group sleeps
     * after the phone's screen timeout because nobody touches it, and apps there stop drawing. Only this display; the
     * phone's own screen still turns off as usual. Null when Android has no per-display wake lock.
     */
    @Suppress("DEPRECATION")
    fun displayWakeLock(displayId: Int): android.os.PowerManager.WakeLock? {
        if (Build.VERSION.SDK_INT < 31) return null
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val m = android.os.PowerManager::class.java.getMethod("newWakeLock", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
            val flags = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP
            (m.invoke(pm, flags, "AntiGem:vscreen", displayId) as android.os.PowerManager.WakeLock).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(TAG, "display wake lock: ${it.cause ?: it}") }.getOrNull()
    }

    // ---------------- activities and tasks ----------------

    private val startActivityMethod: Method by lazy {
        val appThread = Class.forName("android.app.IApplicationThread")
        val profiler = Class.forName("android.app.ProfilerInfo")
        val i = Int::class.javaPrimitiveType
        activityManager.javaClass.getMethod("startActivityAsUser", appThread, String::class.java, Intent::class.java, String::class.java,
            IBinder::class.java, String::class.java, i, i, profiler, Bundle::class.java, i)
    }

    /** Starts [intent] on [displayId]; Android's start result (0 = started, 2 = brought to front, < 0 = error). */
    fun startActivity(intent: Intent, displayId: Int): Int {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        return try {
            startActivityMethod.invoke(activityManager, null, SHELL_PACKAGE, intent, null, null, null, 0, 0, null, options, -2 /* USER_CURRENT */) as Int
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw IllegalStateException(e.cause?.message ?: "startActivity failed")
        }
    }

    class Task(val taskId: Int, val displayId: Int, val pkg: String, val activity: String, val visible: Boolean)

    /** Running tasks on every display, top first. */
    @Suppress("DEPRECATION")
    fun tasks(): List<Task> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val displayField = runCatching { Class.forName("android.app.TaskInfo").getField("displayId") }.getOrNull()
        val visibleField = runCatching { Class.forName("android.app.TaskInfo").getDeclaredField("isVisible").apply { isAccessible = true } }.getOrNull()
        return am.getRunningTasks(100).map { t ->
            val top = t.topActivity ?: t.baseActivity
            Task(
                taskId = t.taskId,
                displayId = displayField?.getInt(t) ?: -1,
                pkg = top?.packageName ?: t.baseActivity?.packageName.orEmpty(),
                activity = top?.className.orEmpty(),
                visible = visibleField?.getBoolean(t) ?: true
            )
        }
    }

    /** Moves a task (its root task) to [displayId], on top there. */
    fun moveTask(taskId: Int, displayId: Int): Boolean {
        val i = Int::class.javaPrimitiveType
        val ok = runCatching {
            val name = if (Build.VERSION.SDK_INT >= 31) "moveRootTaskToDisplay" else "moveStackToDisplay"
            activityTaskManager.javaClass.getMethod(name, i, i).invoke(activityTaskManager, taskId, displayId)
            true
        }.onFailure { Log.w(TAG, "moveRootTaskToDisplay: ${it.cause ?: it}") }.getOrDefault(false)
        if (ok) return true
        // the same through the shell command
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("/system/bin/am", "display", "move-stack", "$taskId", "$displayId")).waitFor() == 0
        }.getOrDefault(false)
    }

    // ---------------- input ----------------

    private val injectMethod: Method by lazy {
        InputManager::class.java.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }
    private val setDisplayIdMethod: Method by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }

    private fun inject(event: InputEvent, displayId: Int): Boolean {
        setDisplayIdMethod.invoke(event, displayId)
        return try {
            injectMethod.invoke(inputManager, event, INJECT_ASYNC) as Boolean
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw IllegalStateException(e.cause?.message ?: "injectInputEvent failed")
        }
    }

    fun motion(displayId: Int, action: Int, x: Float, y: Float, downTime: Long, eventTime: Long = SystemClock.uptimeMillis()): Boolean {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y; pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f; size = 1f
        })
        val event = MotionEvent.obtain(downTime, eventTime, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        return try { inject(event, displayId) } finally { event.recycle() }
    }

    fun key(displayId: Int, keyCode: Int, longPress: Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        fun ev(action: Int, repeat: Int, flags: Int = 0) = KeyEvent(now, SystemClock.uptimeMillis(), action, keyCode, repeat, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags or KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD)
        var ok = inject(ev(KeyEvent.ACTION_DOWN, 0), displayId)
        if (longPress) {
            Thread.sleep(500)
            ok = inject(ev(KeyEvent.ACTION_DOWN, 1, KeyEvent.FLAG_LONG_PRESS), displayId) && ok
        }
        return inject(ev(KeyEvent.ACTION_UP, 0), displayId) && ok
    }

    // ---------------- handing the binder to the app (ADB / root mode) ----------------

    /**
     * Calls the app's provider [authority] (as shell or root, like Shizuku hands its binder to apps):
     * `call(method, arg, extras)` through `IActivityManager.getContentProviderExternal`.
     */
    fun callProvider(authority: String, userId: Int, method: String, arg: String?, extras: Bundle): Bundle? {
        val token = Binder()
        val am = activityManager
        val holder = try {
            am.javaClass.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
                .invoke(am, authority, userId, token, authority)
        } catch (_: NoSuchMethodException) {
            am.javaClass.getMethod("getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType, IBinder::class.java)
                .invoke(am, authority, userId, token)
        } ?: throw IllegalStateException("provider $authority not found")
        val provider = holder.javaClass.getDeclaredField("provider").apply { isAccessible = true }.get(holder)
            ?: throw IllegalStateException("provider $authority has no binder")
        try {
            val s = String::class.java
            val b = Bundle::class.java
            return if (Build.VERSION.SDK_INT >= 31) {
                val source = AttributionSource.Builder(Process.myUid()).setPackageName(if (Process.myUid() == 2000) SHELL_PACKAGE else null).build()
                provider.javaClass.getMethod("call", AttributionSource::class.java, s, s, s, b).invoke(provider, source, authority, method, arg, extras) as Bundle?
            } else {
                // Android 11
                provider.javaClass.getMethod("call", s, s, s, s, s, b).invoke(provider, SHELL_PACKAGE, null, authority, method, arg, extras) as Bundle?
            }
        } finally {
            runCatching { am.javaClass.getMethod("removeContentProviderExternal", String::class.java, IBinder::class.java).invoke(am, authority, token) }
        }
    }
}
