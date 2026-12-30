package com.multidock.app.modules

import android.annotation.SuppressLint
import android.os.IBinder
import java.lang.reflect.Method

/**
 * Invoked by PC MultiDock via `adb shell app_process` (UID shell) when Developer Mode + ADB is active:
 *   CLASSPATH=$(pm path com.multidock.app | head -n1 | cut -d: -f2) \
 *     app_process / com.multidock.app.modules.ScreenPowerHelper off|on
 *
 * Uses SurfaceControl / DisplayControl API (shell UID only) to turn off the physical panel
 * (POWER_MODE_OFF = 0) while MediaProjection continues streaming at 60 FPS.
 */
@SuppressLint("BlockedPrivateApi", "DiscouragedPrivateApi", "PrivateApi")
object ScreenPowerHelper {
    private const val POWER_MODE_OFF = 0
    private const val POWER_MODE_NORMAL = 2

    @JvmStatic
    fun main(args: Array<String>) {
        val turnOff = args.firstOrNull()?.equals("off", ignoreCase = true) == true
        val mode = if (turnOff) POWER_MODE_OFF else POWER_MODE_NORMAL
        try {
            val scClass = Class.forName("android.view.SurfaceControl")
            val setPower: Method = scClass.getMethod(
                "setDisplayPowerMode",
                IBinder::class.java,
                Int::class.javaPrimitiveType,
            )
            val token = resolvePrimaryDisplayToken(scClass)
            if (token == null) {
                System.err.println("ERR: no display token")
                kotlin.system.exitProcess(2)
            }
            setPower.invoke(null, token, mode)
            println("OK:$mode")
            // Skip ART native destructor teardown for libandroid_servers.so to exit cleanly (rc=0)
            Runtime.getRuntime().halt(0)
        } catch (t: Throwable) {
            System.err.println("ERR: ${t.javaClass.simpleName}: ${t.message}")
            kotlin.system.exitProcess(1)
        }
    }

    private fun resolvePrimaryDisplayToken(scClass: Class<*>): IBinder? {
        // 1) Android 10 - 13: SurfaceControl.getInternalDisplayToken()
        runCatching {
            val m = scClass.getMethod("getInternalDisplayToken")
            val tok = m.invoke(null) as? IBinder
            if (tok != null) return tok
        }

        // 2) Android 10 - 13: SurfaceControl.getPhysicalDisplayIds() + getPhysicalDisplayToken(long)
        runCatching {
            val getIds = scClass.getMethod("getPhysicalDisplayIds")
            val ids = getIds.invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val getTok = scClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                val tok = getTok.invoke(null, ids[0]) as? IBinder
                if (tok != null) return tok
            }
        }

        // 3) Android 14 - 15 (API 34+): com.android.server.display.DisplayControl + libandroid_servers.so
        runCatching {
            val clf = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val createCl = clf.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
            )
            val loader = createCl.invoke(
                null,
                "/system/framework/services.jar",
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null,
            ) as ClassLoader
            val dcClass = loader.loadClass("com.android.server.display.DisplayControl")
            val loadLib0 = Runtime::class.java.getDeclaredMethod(
                "loadLibrary0",
                Class::class.java,
                String::class.java,
            )
            loadLib0.isAccessible = true
            loadLib0.invoke(Runtime.getRuntime(), dcClass, "android_servers")

            val getIds = dcClass.getMethod("getPhysicalDisplayIds")
            val ids = getIds.invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val getTok = dcClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                val tok = getTok.invoke(null, ids[0]) as? IBinder
                if (tok != null) return tok
            }
        }

        // 4) Legacy fallback: SurfaceControl.getBuiltInDisplay(0)
        runCatching {
            val m = scClass.getMethod("getBuiltInDisplay", Int::class.javaPrimitiveType)
            val tok = m.invoke(null, 0) as? IBinder
            if (tok != null) return tok
        }

        return null
    }
}
