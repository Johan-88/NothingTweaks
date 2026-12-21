package com.souleven.nothingos.hooks

import android.content.Context
import android.provider.Settings
import android.util.TypedValue
import com.souleven.nothingos.MainHook.Companion.TAG
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * Keeps the side back gestures working while 3-button navigation is active.
 * The bottom (home/recents) gesture is not touched.
 */
class EdgeBackWithButtonsHooks : HookModule {

    companion object {
        const val KEY = "pref_edge_back_with_buttons"
        private const val HANDLER = "com.android.systemui.navigationbar.gestural.EdgeBackGestureHandler"
        private const val OBSERVER = "com.android.internal.policy.GestureNavigationSettingsObserver"
        private const val DEFAULT_INSET_DP = 24f
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam, prefs: Prefs) {
        val cl = lpparam.classLoader
        val handlerClass = XposedHelpers.findClassIfExists(HANDLER, cl) ?: run {
            XposedBridge.log("$TAG EdgeBackWithButtons: handler class not found")
            return
        }

        fun forceIfButtons(handler: Any): Boolean {
            if (!prefs.getBoolean(KEY, false)) return false
            val threeButton = try { XposedHelpers.getBooleanField(handler, "mUsingThreeButtonNav") } catch (_: Throwable) { false }
            val alreadyForced = XposedHelpers.getAdditionalInstanceField(handler, "ntForced") == true
            if (!threeButton && !alreadyForced) return false
            XposedHelpers.setBooleanField(handler, "mUsingThreeButtonNav", false)
            XposedHelpers.setBooleanField(handler, "mInGestureNavMode", true)
            XposedHelpers.setAdditionalInstanceField(handler, "ntForced", true)
            return true
        }

        // after the nav mode is read, pretend gesture mode for the back handler only
        try {
            XposedBridge.hookAllMethods(handlerClass, "onNavigationModeChanged", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val mode = param.args.getOrNull(0) as? Int ?: return
                    // mode 0 = 3 buttons, 2 = gestures
                    if (mode != 0) {
                        XposedHelpers.removeAdditionalInstanceField(param.thisObject, "ntForced")
                        return
                    }
                    if (forceIfButtons(param.thisObject)) {
                        XposedHelpers.callMethod(param.thisObject, "updateIsEnabled")
                        XposedHelpers.callMethod(param.thisObject, "updateCurrentUserResources")
                        XposedBridge.log("$TAG EdgeBackWithButtons: side back gesture enabled with 3-button nav")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG EdgeBackWithButtons: hook onNavigationModeChanged failed: ${t.message}")
        }

        // in button mode the gesture inset resource is 0, give the edges a real width
        val observerClass = XposedHelpers.findClassIfExists(OBSERVER, cl)
        if (observerClass != null) {
            val widthHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!prefs.getBoolean(KEY, false)) return
                    val current = param.result as? Int ?: return
                    if (current > 0) return
                    val ctx = try { XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context } catch (_: Throwable) { null } ?: return
                    val left = param.method.name == "getLeftSensitivity"
                    val scale = try {
                        Settings.Secure.getFloat(ctx.contentResolver,
                            if (left) "back_gesture_inset_scale_left" else "back_gesture_inset_scale_right", 1f)
                    } catch (_: Throwable) { 1f }
                    val res = param.args.getOrNull(0) as? android.content.res.Resources ?: ctx.resources
                    param.result = (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, DEFAULT_INSET_DP, res.displayMetrics) * scale).toInt()
                }
            }
            try {
                XposedBridge.hookAllMethods(observerClass, "getLeftSensitivity", widthHook)
                XposedBridge.hookAllMethods(observerClass, "getRightSensitivity", widthHook)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG EdgeBackWithButtons: width hook failed: ${t.message}")
            }
        }
    }
}
