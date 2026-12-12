package io.github.watchlink.xposed;

import androidx.annotation.RequiresApi;
import io.github.watchlink.live.LiveWindowPayload;
import io.github.watchlink.live.PantanalFluidParser;
import java.lang.reflect.Method;

/** Read Health's native switches on the PhoneService worker, before claiming the native callback. */
final class HealthLiveAccess {
    private final Method master;
    private final Method application;

    HealthLiveAccess(Method master, Method application) {
        this.master = master;
        this.application = application;
    }

    @RequiresApi(34)
    static HealthLiveAccess resolve(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        HealthWechatSymbols names = HealthWechatSymbols.resolve(symbols);
        if (names == null) return null;
        try {
            Class<?> provider = installer.target(HealthWechatTakeover.PROVIDER);
            return new HealthLiveAccess(installer.staticMethod(provider,names.master(),boolean.class),
                    installer.staticMethod(provider,names.appEnabled(),boolean.class,String.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    boolean allows(LiveWindowPayload card) {
        try {
            if (!Boolean.TRUE.equals(master.invoke(null))) return false;
            String pkg = card.packageName();
            String origin = card.originPackage();
            // UMS itself and its system proxies are not business apps in Health's app list.
            if (PantanalFluidParser.isConcretePackage(pkg) && !Boolean.TRUE.equals(application.invoke(null,pkg)))
                return false;
            return origin.equals(pkg) || !PantanalFluidParser.isConcretePackage(origin)
                    || Boolean.TRUE.equals(application.invoke(null,origin));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }
}
