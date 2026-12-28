package io.github.hyperpill.hook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.hyperpill.model.PillConstants
import io.github.hyperpill.util.HyperLogger

class MainHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != PillConstants.TARGET_PACKAGE) {
            return
        }

        HyperLogger.safeRun("MainHook.handleLoadPackage") {
            HyperLogger.i("Loaded into ${lpparam.packageName} (process=${lpparam.processName})")
            val coordinator = HyperPillCoordinator(lpparam.classLoader)
            coordinator.installAllHooks()
        }
    }
}
