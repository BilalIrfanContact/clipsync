package dev.biloo.clipsync

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method

/**
 * Bridges Android's hidden IClipboard service via Shizuku so ClipSync can listen to and read
 * clipboard changes (text and images) in the background on Android 10–16 without root.
 */
class ShizukuClipboardBridge(
    private val context: Context,
    private val onClipboardChanged: () -> Unit,
) {
    private var iClipboard: Any? = null
    private var listenerStub: android.content.IOnPrimaryClipChangedListener.Stub? = null
    private var helperService: IShizukuClipHelper? = null
    private var started = false

    private val helperArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuClipHelper::class.java.name))
            .daemon(false)
            .processNameSuffix("cliphelper")
            .debuggable(false)
            .version(1)
    }

    private val helperConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            helperService = IShizukuClipHelper.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            helperService = null
        }
    }

    fun isReady(): Boolean {
        return Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }

    fun start(): Boolean {
        if (started) return true
        if (!isReady()) return false

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            }
            val rawBinder = SystemServiceHelper.getSystemService("clipboard")
                ?: error("clipboard system service not found")
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.content.IClipboard\$Stub")
            val clipboard = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)
                ?: error("IClipboard.asInterface returned null")

            val stub = object : android.content.IOnPrimaryClipChangedListener.Stub() {
                override fun dispatchPrimaryClipChanged() {
                    onClipboardChanged()
                }
            }

            invokeClipboardMethod(clipboard, "addPrimaryClipChangedListener", stub)
            iClipboard = clipboard
            listenerStub = stub
            started = true

            runCatching { Shizuku.bindUserService(helperArgs, helperConnection) }
            Log.i(TAG, "Shizuku background clipboard watcher active")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Shizuku clipboard watcher", t)
            stop()
            false
        }
    }

    fun stop() {
        val clip = iClipboard
        val stub = listenerStub
        if (clip != null && stub != null) {
            runCatching { invokeClipboardMethod(clip, "removePrimaryClipChangedListener", stub) }
        }
        runCatching { Shizuku.unbindUserService(helperArgs, helperConnection, true) }
        iClipboard = null
        listenerStub = null
        helperService = null
        started = false
    }

    /**
     * Read current primary ClipData in the background using shell UID privileges.
     */
    fun getPrimaryClip(): ClipData? {
        val clip = iClipboard ?: return null
        return try {
            invokeClipboardMethod(clip, "getPrimaryClip", null) as? ClipData
        } catch (t: Throwable) {
            Log.e(TAG, "getPrimaryClip failed", t)
            null
        }
    }

    /**
     * Write ClipData via Shizuku as a fallback if Android blocks normal background writes.
     */
    fun setPrimaryClip(data: ClipData): Boolean {
        val clip = iClipboard ?: return false
        return try {
            invokeClipboardMethod(clip, "setPrimaryClip", data)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Shizuku setPrimaryClip failed", t)
            false
        }
    }

    /**
     * Read raw bytes of a protected content:// image URI through the privileged Shizuku helper.
     */
    fun readProtectedUriBytes(uriString: String, maxBytes: Int): ByteArray? {
        val svc = helperService ?: return null
        val pfd = runCatching { svc.readContentUri(uriString) }.getOrNull() ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    /**
     * Match AOSP IClipboard method signatures dynamically across Android 11 through 16.
     */
    private fun invokeClipboardMethod(target: Any, methodName: String, firstArg: Any?): Any? {
        val candidates = target.javaClass.methods.filter { it.name == methodName }
        require(candidates.isNotEmpty()) {
            val available = target.javaClass.methods.map { it.name }.distinct().sorted().joinToString()
            "Method $methodName not found on IClipboard (available: $available)"
        }

        // Prefer the most complete overload (Android 14–17 include userId + deviceId).
        val method: Method = candidates.maxByOrNull { it.parameterCount }!!
        val params = method.parameterTypes
        val args = arrayOfNulls<Any>(params.size)

        var stringIndex = 0
        var intIndex = 0
        for (i in params.indices) {
            val type = params[i]
            args[i] = when {
                firstArg != null && i == 0 -> firstArg
                type == String::class.java -> {
                    // First String is callingPackage (must be com.android.shell for Shizuku UID 2000),
                    // second String (if present) is attributionTag.
                    if (stringIndex++ == 0) "com.android.shell" else null
                }
                type == Int::class.javaPrimitiveType || type == Int::class.java -> {
                    // userId = 0, deviceId = 0 (Context.DEVICE_ID_DEFAULT)
                    intIndex++
                    0
                }
                type == Boolean::class.javaPrimitiveType || type == Boolean::class.java -> false
                else -> null
            }
        }
        Log.d(TAG, "Invoking IClipboard.${method.name}(${params.joinToString { it.simpleName }})")
        return method.invoke(target, *args)
    }

    companion object {
        private const val TAG = "ShizukuClipboard"
    }
}
