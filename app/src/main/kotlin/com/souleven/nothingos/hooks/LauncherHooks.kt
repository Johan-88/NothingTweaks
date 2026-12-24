package com.souleven.nothingos.hooks

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

class LauncherHooks : HookModule {

    companion object {
        const val TAG = "NothingTweaks:Launcher"
        const val PREF_SKIP_HIDDEN_APPS_AUTH = "pref_skip_hidden_apps_auth"
        const val PREF_FIX_RECENTS_FREEZE = "pref_fix_recents_freeze"
        // Margen tras cerrar recientes durante el que se retrasa su reapertura
        private const val RECENTS_SETTLE_MS = 150L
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
        var lastFinish = 0L

        try {
            XposedBridge.hookAllMethods(recentsView, "finishRecentsAnimation", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // Primer argumento: toRecents. false = se está entrando en una app
                    if (param.args.getOrNull(0) == false) {
                        lastFinish = SystemClock.uptimeMillis()
                    }
                }
            })

            // Se actúa al ejecutar la orden, no al encolarla: puede haber llegado antes de cerrar
            XposedBridge.hookAllMethods(helper, "executeCommand", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args.size != 2) return
                    val command = param.args[0] ?: return
                    val callback = param.args[1] ?: return
                    val type = XposedHelpers.callMethod(command, "getType") as? Enum<*>
                    if (type?.name != "TOGGLE") return

                    val enabled = prefs.getBoolean(PREF_FIX_RECENTS_FREEZE, false)
                    val wait = lastFinish + RECENTS_SETTLE_MS - SystemClock.uptimeMillis()
                    XposedBridge.log("$TAG Recents toggle: enabled=$enabled wait=${wait.coerceAtLeast(0)}")
                    if (!enabled || wait <= 0) return

                    val method = param.method
                    val target = param.thisObject
                    val args = param.args.copyOf()
                    handler.postDelayed({
                        try {
                            // true = terminada al momento; hay que avisar como haría el original
                            if (XposedBridge.invokeOriginalMethod(method, target, args) == true) {
                                XposedHelpers.callMethod(callback, "invoke")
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
            })
            XposedBridge.log("$TAG Recents freeze hook loaded")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Failed to hook recents: ${t.message}")
        }
    }
}
