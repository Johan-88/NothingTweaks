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

            XposedBridge.hookAllMethods(helper, "addCommand", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // Todas las variantes acaban en la de 3 argumentos
                    if (param.args.size != 3) return
                    if ((param.args[0] as? Enum<*>)?.name != "TOGGLE") {
                        // Otra orden (p. ej. inicio) anula la apertura pendiente
                        handler.removeCallbacksAndMessages(null)
                        return
                    }
                    if (!prefs.getBoolean(PREF_FIX_RECENTS_FREEZE, false)) return
                    val wait = lastFinish + RECENTS_SETTLE_MS - SystemClock.uptimeMillis()
                    if (wait <= 0) return

                    val method = param.method
                    val target = param.thisObject
                    val args = param.args.copyOf()
                    handler.postDelayed({
                        try {
                            XposedBridge.invokeOriginalMethod(method, target, args)
                        } catch (t: Throwable) {
                            XposedBridge.log("$TAG Failed to open delayed recents: ${t.message}")
                        }
                    }, wait)
                    XposedBridge.log("$TAG Recents delayed $wait ms")
                    // El original también devuelve null cuando no encola la orden
                    param.result = null
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Failed to hook recents: ${t.message}")
        }
    }
}
