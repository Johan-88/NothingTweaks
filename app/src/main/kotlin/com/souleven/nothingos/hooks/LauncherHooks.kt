package com.souleven.nothingos.hooks

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

class LauncherHooks : HookModule {

    companion object {
        const val TAG = "NothingTweaks:Launcher"
        const val PREF_SKIP_HIDDEN_APPS_AUTH = "pref_skip_hidden_apps_auth"
        const val PREF_FIX_RECENTS_FREEZE = "pref_fix_recents_freeze"
        // Margen tras cerrar recientes durante el que se retrasa su reapertura
        private const val RECENTS_SETTLE_MS = 150L
        // Si el launcher no responde en este tiempo, se desbloquea la cola
        private const val RECENTS_TIMEOUT_MS = 1000L
        private const val KEY_CALLBACK = "nt_recents_callback"
        private const val CLASS_RECENTS_VIEW = "com.android.quickstep.views.RecentsView"
        private const val CLASS_COMMAND_HELPER = "com.android.quickstep.OverviewCommandHelper"
        private const val CLASS_SMART_FULL_SHEET = "com.nothing.launcher.allapps.smart.SmartFullSheet"
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam, prefs: Prefs) {
        if (lpparam.packageName != "com.nothing.launcher") return
        val classLoader = lpparam.classLoader

        hookRecentsFreeze(classLoader, prefs)

        val sheetClass = XposedHelpers.findClassIfExists(CLASS_SMART_FULL_SHEET, classLoader) ?: return

        try {
            XposedBridge.hookAllMethods(sheetClass, "isNeedAuthenticate", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (prefs.getBoolean(PREF_SKIP_HIDDEN_APPS_AUTH, false)) {
                        param.result = false
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Failed to hook isNeedAuthenticate: ${t.message}")
        }
    }

    /**
     * Con un launcher de terceros, reabrir recientes justo al terminar de entrar en una app
     * deja la pantalla congelada. Se retrasa esa apertura hasta que haya terminado de salir.
     */
    private fun hookRecentsFreeze(classLoader: ClassLoader, prefs: Prefs) {
        val recentsView = XposedHelpers.findClassIfExists(CLASS_RECENTS_VIEW, classLoader) ?: return
        val helper = XposedHelpers.findClassIfExists(CLASS_COMMAND_HELPER, classLoader) ?: return
        val handler = Handler(Looper.getMainLooper())
        // Último momento en que se cerró recientes o terminó una orden de recientes
        var lastSettle = 0L

        fun commandName(command: Any, getter: String): String? =
            (XposedHelpers.callMethod(command, getter) as? Enum<*>)?.name

        // El launcher falla si el aviso llega dos veces: se deja pasar solo el primero
        fun onlyOnce(callback: Any): Any? {
            val type = callback.javaClass.interfaces.firstOrNull { face ->
                face.methods.any { it.name == "invoke" && it.parameterTypes.isEmpty() }
            } ?: return null
            val called = AtomicBoolean(false)
            return Proxy.newProxyInstance(callback.javaClass.classLoader, arrayOf(type)) { proxy, method, args ->
                when {
                    method.name == "equals" -> proxy === args?.get(0)
                    method.name == "hashCode" -> System.identityHashCode(proxy)
                    method.name == "toString" -> callback.toString()
                    method.name == "invoke" && !called.compareAndSet(false, true) -> null
                    else -> {
                        method.isAccessible = true
                        method.invoke(callback, *(args ?: emptyArray()))
                    }
                }
            }
        }

        fun watchCommand(command: Any, callback: Any) {
            handler.postDelayed({
                try {
                    if (commandName(command, "getStatus") == "PROCESSING") {
                        XposedBridge.log("$TAG Recents did not answer, unblocking")
                        XposedHelpers.callMethod(callback, "invoke")
                    }
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG Failed to unblock recents: ${t.message}")
                }
            }, RECENTS_TIMEOUT_MS)
        }

        try {
            XposedBridge.hookAllMethods(recentsView, "finishRecentsAnimation", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // Primer argumento: toRecents. false = se está entrando en una app
                    if (param.args.getOrNull(0) == false) {
                        lastSettle = SystemClock.uptimeMillis()
                    }
                }
            })

            // Aquí el launcher lanza la siguiente orden de la cola, p. ej. al abrir desde Inicio
            XposedBridge.hookAllMethods(helper, "onCommandFinished", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val command = param.args.getOrNull(0) ?: return
                    if (commandName(command, "getType") == "TOGGLE") {
                        lastSettle = SystemClock.uptimeMillis()
                    }
                }
            })

            // Se actúa al ejecutar la orden, no al encolarla: puede haber llegado antes de cerrar
            XposedBridge.hookAllMethods(helper, "executeCommand", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args.size != 2) return
                    val command = param.args[0] ?: return
                    val original = param.args[1] ?: return
                    if (commandName(command, "getType") != "TOGGLE") return

                    val enabled = prefs.getBoolean(PREF_FIX_RECENTS_FREEZE, false)
                    val wait = lastSettle + RECENTS_SETTLE_MS - SystemClock.uptimeMillis()
                    XposedBridge.log("$TAG Recents toggle: enabled=$enabled wait=${wait.coerceAtLeast(0)}")
                    if (!enabled) return

                    val callback = onlyOnce(original) ?: return
                    param.args[1] = callback
                    if (wait <= 0) {
                        param.setObjectExtra(KEY_CALLBACK, callback)
                        return
                    }

                    val method = param.method
                    val target = param.thisObject
                    val args = param.args.copyOf()
                    handler.postDelayed({
                        try {
                            // true = terminada al momento; hay que avisar como haría el original
                            if (XposedBridge.invokeOriginalMethod(method, target, args) == true) {
                                XposedHelpers.callMethod(callback, "invoke")
                            } else {
                                watchCommand(command, callback)
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log("$TAG Failed to open delayed recents: ${t.message}")
                            // Se libera la cola para que recientes no quede bloqueado
                            runCatching { XposedHelpers.callMethod(callback, "invoke") }
                        }
                    }, wait)
                    // false = el launcher espera al callback antes de seguir con la cola
                    param.result = false
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    // Solo las órdenes no retrasadas que quedan esperando respuesta
                    val callback = param.getObjectExtra(KEY_CALLBACK) ?: return
                    if (param.result == false) {
                        watchCommand(param.args[0] ?: return, callback)
                    }
                }
            })
            XposedBridge.log("$TAG Recents freeze hook loaded")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Failed to hook recents: ${t.message}")
        }
    }
}
