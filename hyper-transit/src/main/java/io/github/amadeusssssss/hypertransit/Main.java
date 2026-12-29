package io.github.amadeusssssss.hypertransit;

import io.github.amadeusssssss.hypertransit.transit.AmapFocus;
import io.github.amadeusssssss.hypertransit.transit.AmapHost;
import io.github.amadeusssssss.hypertransit.transit.RideCodeExit;
import io.github.amadeusssssss.hypertransit.transit.SysuiHost;
import io.github.libxposed.api.XposedModule;

/**
 * Module entry point for HyperTransitIsland (libxposed API 102).
 *
 * Transit owns trip sharing and the island for both music engines.
 */
public class Main extends XposedModule {

    private static final String TAG = "HTMain: ";

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        Xp.attach(this);
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        Xp.attach(this);
        String pkg = param.getPackageName();
        ClassLoader cl = param.getDefaultClassLoader();
        if (TransitContract.PKG_SYSUI.equals(pkg)) {
            try {
                AmapFocus.install(cl);
            } catch (Throwable t) {
                Xp.w(TAG + "AmapFocus install failed: " + t);
            }
            try {
                RideCodeExit.INSTANCE.install(cl);
            } catch (Throwable t) {
                Xp.w(TAG + "RideCodeExit install failed: " + t);
            }
            try {
                SysuiHost.INSTANCE.install(cl);
            } catch (Throwable t) {
                Xp.w(TAG + "SysuiHost install failed: " + t);
            }
        } else if (TransitContract.PKG_AMAP.equals(pkg)) {
            try {
                AmapHost.INSTANCE.handle(cl);
            } catch (Throwable t) {
                Xp.w(TAG + "AmapHost handle failed: " + t);
            }
        }
    }
}
