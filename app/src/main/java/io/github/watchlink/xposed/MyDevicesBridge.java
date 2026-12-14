package io.github.watchlink.xposed;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.compat.HostContract;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.SenderVerifier;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.mydevices.MyDevicesCardCodec;
import io.github.watchlink.mydevices.MyDevicesControlCenterRoute;
import io.github.watchlink.mydevices.MyDevicesIconCache;
import io.github.watchlink.mydevices.MyDevicesWire;
import io.github.watchlink.setup.WatchLinkPrefs;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Pure zero-WatchLink-process bridge inside ColorOS MyDevices main process (com.heytap.mydevices 17.25.15+).
 * Installs core hooks synchronously during onPackageReady BEFORE DeviceApplication.attachBaseContext()/onCreate()
 * runs Koin initialization, so DeviceAppConfigManager, ConfigurationManager, AppAgentManager,
 * DeviceAppProviderQuery, and DeviceIconConverter see WatchLink's virtual watch device and official
 * Huawei Health watch PNG immediately on cold start without racing.
 */
@RequiresApi(34)
final class MyDevicesBridge {
    private static final String VIRTUAL_PKG = BuildConfig.APPLICATION_ID;
    private static final String CACHE_PREFS = BuildConfig.APPLICATION_ID + ".mydevices_card_cache_v1";

    private static final String DEVICE_APP_CONFIG_MGR = "com.heytap.mydevices.core.config.DeviceAppConfigManager";
    private static final String CONFIGURATION_MGR = "com.heytap.mydevices.core.config.ConfigurationManager";
    private static final String APP_AGENT_MGR = "com.heytap.mydevices.core.agent.AppAgentManager";
    private static final String DEVICE_APP_SCANNER = "com.heytap.mydevices.core.device.DeviceAppScannerImpl";
    private static final String DEVICE_APP_CLASS = "com.oplus.mydevices.domain.entities.config.DeviceApp";
    private static final String DEL_DEVICE_METHOD_CLASS = "com.oplus.mydevices.domain.entities.config.DelDeviceMethod";
    private static final String DEVICE_APP_CONFIG_CLASS = "com.oplus.mydevices.domain.entities.config.DeviceAppConfig";
    private static final String CARD_CONFIG_CLASS = "com.oplus.mydevices.domain.entities.config.CardConfig";
    private static final String DEVICE_APP_OBSERVER_CLASS = "com.oplus.mydevices.domain.ports.scanner.IDeviceAppObserver";
    private static final String DEVICE_INFO_KT_CLASS = "com.oplus.mydevices.domain.entities.device.DeviceInfoKt";
    private static final String DEVICE_ICON_CONVERTER_CLASS = "com.heytap.mydevices.core.converter.product.DeviceIconConverter";
    private static final String IDEVICE_CLASS = "com.oplus.mydevices.domain.ports.device.IDevice";
    private static final String ICON_CACHE_SUBDIR = "device_image";
    private static final String FILE_PROVIDER_URI_PREFIX = "content://com.oplus.mydevices.fileprovider/deviceIcon/";
    private static final String ICON_FILE_PREFIX = "watchlink_watch_icon_";

    private final XposedInterface module;
    private final ClassLoader loader;
    private final SharedPreferences earlyRemotePrefs;
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "WatchLink-mydevices");
        t.setDaemon(true);
        return t;
    });

    private MyDevicesControlCenter controlCenter;
    private volatile Context app;
    private volatile HostSettings settings;
    private volatile SharedPreferences cachePrefs;
    private BroadcastReceiver syncReceiver;
    private volatile boolean active = true;
    private volatile boolean supportHookReady;
    private volatile boolean configHookReady;
    private volatile boolean observerHookReady;
    private volatile boolean queryHookReady;

    private volatile MyDevicesCardCodec.CardSnapshot latestSnapshot;
    private record CachedIcon(String deviceId, String hash, File file) {
        boolean availableOnWorker() { return file.isFile() && file.length() > 64; }
    }
    private volatile CachedIcon customIcon;
    private final ObserverSlot observers;
    private long lastRecoveryMs = -30_000L;
    private volatile Object capturedConfigManager;
    private volatile Field configManagerMapField;
    private volatile Object virtualDeviceApp;
    private volatile Object virtualDeviceAppConfig;
    private volatile long lastQueryLogElapsedMs;
    private volatile long lastIconCheckElapsedMs;
    private Method observerOnAdd;
    private Method observerOnUpdated;
    private Method observerOnRemoved;

    private MyDevicesBridge(XposedInterface module, ClassLoader loader, SharedPreferences earlyRemotePrefs,
                            boolean reloading) {
        this.observers = new ObserverSlot(reloading);
        this.module = module;
        this.loader = loader;
        this.earlyRemotePrefs = earlyRemotePrefs;
    }

    /**
     * Installs all core MyDevices hooks synchronously during onPackageReady before
     * DeviceApplication.attachBaseContext()/onCreate() initializes Koin & ConfigurationManager.
     */
    static MyDevicesBridge installEarlyHook(XposedInterface module, ClassLoader loader, SharedPreferences remotePrefs) {
        MyDevicesBridge bridge = new MyDevicesBridge(module, loader, remotePrefs, false);
        bridge.installEarlyHooksSync();
        return bridge;
    }

    static MyDevicesBridge installReloadHooks(XposedInterface module, ClassLoader loader, SharedPreferences remotePrefs) {
        MyDevicesBridge bridge = new MyDevicesBridge(module, loader, remotePrefs, true);
        bridge.installEarlyHooksSync();
        return bridge;
    }

    boolean isEarlyHookReady() {
        return supportHookReady && configHookReady && observerHookReady;
    }

    private void installEarlyHooksSync() {
        supportHookReady = installSupportHooks();
        configHookReady = installConfigHooks();
        observerHookReady = installObserverHooks();
        Class<?> queryCls = resolveProviderQueryByReflection();
        if (queryCls != null) {
            queryHookReady = installProviderQueryHooks(queryCls);
        }
        installCardEventHook();
        installIconHooks();
        ProbeLog.info("MYDEVICES_EARLY_HOOK source=MY_DEVICES result="
                + (supportHookReady && configHookReady && observerHookReady && queryHookReady ? "APPLIED" : "UNAVAILABLE"));
    }

    void attachContext(Context hostContext, HostSettings hostSettings,
                       AlarmObserverInstaller installer, String[] sources) {
        if (!active) return;
        this.app = hostContext.getApplicationContext();
        this.settings = hostSettings;
        installControlCenterRoute();
        this.cachePrefs = this.app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE);
        if (cachePrefs.contains("mac")) cachePrefs.edit().remove("mac").apply();
        restoreCachedIconFile();
        if (latestSnapshot == null) {
            latestSnapshot = readCachedSnapshot();
        }

        if (!queryHookReady && installer != null && sources != null) {
            MyDevicesSymbolResolver.Symbols symbols = MyDevicesSymbolResolver.resolve(
                    installer, new ApkSymbolCache(this.app, "mydevices"), sources);
            ProbeLog.info("MYDEVICES_SYMBOLS_RESOLVED source=MY_DEVICES resolver="
                    + (symbols != null && symbols.ready() ? symbols.source() : "UNAVAILABLE"));
            if (symbols != null && symbols.ready()) {
                try {
                    queryHookReady = installProviderQueryHooks(loadClass(symbols.providerQueryClass()));
                } catch (Throwable ignored) {}
            }
        } else {
            ProbeLog.info("MYDEVICES_SYMBOLS_RESOLVED source=MY_DEVICES resolver=FAST_PATH");
        }

        controlCenter = new MyDevicesControlCenter(module, this.app, loader, earlyRemotePrefs, worker,
                this::isCardEnabled, () -> { var snap=latestSnapshot; return snap!=null&&snap.valid()?snap.deviceId():null; }, this::pushObserverStateLocked);
        controlCenter.install(sources);
        registerSyncReceiver();
        hostSettings.onMyDevicesCardChanged(enabled -> worker.execute(() -> {
            if (!active) return;
            syncConfigMap(Boolean.TRUE.equals(enabled));
            if (Boolean.TRUE.equals(enabled)) {
                requestPullSafe();
                pushObserverStateLocked();
            } else {
                removeFromObserverLocked();
            }
        }));

        hostSettings.onHealthNativePanelChanged(enabled -> {
            try { worker.execute(() -> { if (active && isCardEnabled()) pushObserverStateLocked(); }); }
            catch (java.util.concurrent.RejectedExecutionException ignored) {}
        });
        boolean ready = supportHookReady && configHookReady && observerHookReady && queryHookReady;
        ProbeLog.info((ready ? "MYDEVICES_CARD_READY" : "MYDEVICES_CARD_DEGRADED") + " source=MY_DEVICES");

        if (isCardEnabled()) {
            syncConfigMap(true);
            worker.schedule(() -> {
                if (active && isCardEnabled()) {
                    requestPullSafe();
                    pushObserverStateLocked();
                }
            }, 600L, TimeUnit.MILLISECONDS);
        }
    }

    void close() {
        active = false;
        if (controlCenter != null) controlCenter.close();
        HostSettings s = settings;
        if (s != null) { s.onMyDevicesCardChanged(null); s.onHealthNativePanelChanged(null); }
        observers.remove();
        capturedConfigManager = null;
        Context ctx = app;
        if (syncReceiver != null && ctx != null) {
            try { ctx.unregisterReceiver(syncReceiver); } catch (RuntimeException ignored) {}
            syncReceiver = null;
        }
        synchronized (handles) {
            for (XposedInterface.HookHandle h : handles) {
                try { h.unhook(); } catch (RuntimeException ignored) {}
            }
            handles.clear();
        }
        worker.shutdownNow();
    }

    /** 17.25.15 classes.dex, main process, PackageReady loader: Ag.e -> Bg.buildDetailPanelClickEvent.
     * The OEM producer targets IDevice.getDeviceAppPackage(), which is WatchLink for our virtual
     * watch. Only its activity event must instead target the existing :cards host panel.
     */
    private void installControlCenterRoute() {
        try {
            Class<?> device = loadClass(IDEVICE_CLASS);
            DeviceIdentity identity = DeviceIdentity.resolve(device);
            MyDevicesControlCenterRoute route = new MyDevicesControlCenterRoute(
                    loadClass("com.oplus.mydevices.domain.entities.plugin.ClickEvent"),
                    loadClass("com.oplus.mydevices.domain.entities.plugin.ClickParam"));
            Method build = HostContract.declaredInstance(loadClass("aa.Bg"),
                    "buildDetailPanelClickEvent", List.class, device);
            Method caller = HostContract.declaredInstance(loadClass("aa.Ag"), "e",
                    loadClass("com.oplus.mydevices.domain.entities.plugin.PanelDevice"), device, boolean.class);
            if (build.getDeclaringClass().getClassLoader() != loader
                    || caller.getDeclaringClass().getClassLoader() != loader) {
                throw new NoSuchMethodException("Click event defining loader changed");
            }
            // No host-version gate: validate the observed native ABI before registering a hook.
            module.deoptimize(caller);
            XposedInterface.HookBuilder builder = module.hook(build);
            if (module.getApiVersion() >= XposedInterface.API_102) builder.setId("mydevices.control.center.route");
            XposedInterface.HookHandle handle = builder.intercept(chain -> {
                Object result = chain.proceed();
                if (!active || !isCardEnabled() || !(result instanceof List<?> events)
                        || chain.getArg(0) == null) return result;
                try {
                    Object value = chain.getArg(0);
                    List<?> redirected = route.redirect((String) identity.id().invoke(value),
                            (String) identity.pkg().invoke(value), VIRTUAL_PKG, isNativePanelRouteActive()
                                    ? io.github.watchlink.healthsync.HealthSyncConfig.OHEALTH : MyDevicesControlCenterRoute.HOST_PACKAGE, events);
                    if (redirected != events) ProbeLog.info("MYDEVICES_CONTROL_CENTER_ROUTE_APPLIED");
                    return redirected;
                } catch (ReflectiveOperationException | RuntimeException error) {
                    ProbeLog.failure("MYDEVICES_CONTROL_CENTER_ROUTE_FAILED", error);
                    return result;
                }
            });
            synchronized (handles) { handles.add(handle); }
            ProbeLog.info("MYDEVICES_CONTROL_CENTER_HOOK_READY");
        } catch (Throwable error) {
            ProbeLog.failure("MYDEVICES_CONTROL_CENTER_HOOK_FAILED", error);
        }
    }

    private boolean isNativePanelRouteActive() {
        try {
            boolean enabled = settings != null ? settings.isHealthNativePanelEnabled()
                    : earlyRemotePrefs != null && earlyRemotePrefs.getBoolean(io.github.watchlink.healthsync.HealthSyncConfig.NATIVE_PANEL, false);
            if (!enabled || app == null) return false;
            app.getPackageManager().getApplicationInfo(io.github.watchlink.healthsync.HealthSyncConfig.OHEALTH, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException unavailable) { return false; }
    }

    private boolean isCardEnabled() {
        HostSettings s = settings;
        if (s != null) return s.isMyDevicesCardEnabled();
        if (earlyRemotePrefs != null) {
            try {
                return earlyRemotePrefs.getBoolean(WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED, false);
            } catch (RuntimeException ignored) {}
        }
        return false;
    }

    private boolean installSupportHooks() {
        try {
            Class<?> mgrCls = loadClass(DEVICE_APP_CONFIG_MGR);
            Class<?> deviceAppCls = loadClass(DEVICE_APP_CLASS);
            Class<?> delMethodCls = loadClass(DEL_DEVICE_METHOD_CLASS);
            Object delNone = Enum.valueOf(delMethodCls.asSubclass(Enum.class), "NONE");
            Constructor<?> ctor = deviceAppCls.getDeclaredConstructor(
                    String.class, String.class, long.class, int.class,
                    boolean.class, boolean.class, Boolean.class, delMethodCls);
            ctor.setAccessible(true);
            virtualDeviceApp = ctor.newInstance(
                    "WatchLink", VIRTUAL_PKG, 1L, 0, false, false, Boolean.FALSE, delNone);

            Method getPkg = deviceAppCls.getMethod("getPackageName");
            Method cacheListMethod = findCacheListMethod(mgrCls);
            boolean hookedCache = false;
            if (cacheListMethod != null) {
                hook("mydevices.support.cache", cacheListMethod, chain -> {
                    Object result = chain.proceed();
                    if (!active || !isCardEnabled() || !(result instanceof List<?> list)) {
                        return result;
                    }
                    for (Object item : list) {
                        if (item != null && VIRTUAL_PKG.equals(safeInvoke(getPkg, item))) {
                            return result;
                        }
                    }
                    if (result instanceof CopyOnWriteArrayList<?>) {
                        CopyOnWriteArrayList<Object> copy = new CopyOnWriteArrayList<>(list);
                        copy.add(virtualDeviceApp);
                        return copy;
                    }
                    List<Object> copy = new ArrayList<>(list);
                    copy.add(virtualDeviceApp);
                    return copy;
                });
                hookedCache = true;
            }

            try {
                Method isSupport = mgrCls.getDeclaredMethod("isSupport", String.class);
                hook("mydevices.is.support", isSupport, chain -> {
                    if (active && isCardEnabled() && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                });
                hookedCache = true;
            } catch (NoSuchMethodException ignored) {}

            try {
                Method getDeviceApp = mgrCls.getDeclaredMethod("getDeviceApp", String.class);
                hook("mydevices.get.device.app", getDeviceApp, chain -> {
                    if (active && isCardEnabled() && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        return virtualDeviceApp;
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}

            return hookedCache;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private boolean installConfigHooks() {
        try {
            Class<?> cfgMgrCls = loadClass(CONFIGURATION_MGR);
            Class<?> appCfgCls = loadClass(DEVICE_APP_CONFIG_CLASS);
            Class<?> cardCfgCls = loadClass(CARD_CONFIG_CLASS);
            Constructor<?> cardCtor = cardCfgCls.getDeclaredConstructor(
                    String.class, long.class, int.class, int.class);
            cardCtor.setAccessible(true);
            Object cardCfg = cardCtor.newInstance(VIRTUAL_PKG, 1L, 0, 1);

            Constructor<?> appCfgCtor = appCfgCls.getDeclaredConstructor(
                    String.class, long.class, String.class, cardCfgCls, int.class, String.class, String.class);
            appCfgCtor.setAccessible(true);
            virtualDeviceAppConfig = appCfgCtor.newInstance(
                    VIRTUAL_PKG, (long) BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
                    cardCfg, -1, MyDevicesCardCodec.VIRTUAL_AUTHORITY, MyDevicesCardCodec.VIRTUAL_TABLE);

            configManagerMapField = findMapField(cfgMgrCls);

            Method getPkg = appCfgCls.getMethod("getPackageName");
            Method getConfigs = cfgMgrCls.getDeclaredMethod("getAppConfigurations");
            hook("mydevices.app.configs", getConfigs, chain -> {
                capturedConfigManager = chain.getThisObject();
                Object result = chain.proceed();
                if (!active || !isCardEnabled() || !(result instanceof List<?> list)) {
                    return result;
                }
                for (Object item : list) {
                    if (item != null && VIRTUAL_PKG.equals(safeInvoke(getPkg, item))) {
                        return result;
                    }
                }
                List<Object> copy = new ArrayList<>(list);
                copy.add(virtualDeviceAppConfig);
                return copy;
            });

            try {
                Method getOrParse = cfgMgrCls.getDeclaredMethod("getOrParseCardXmlConfig", String.class);
                hook("mydevices.app.config.pkg", getOrParse, chain -> {
                    capturedConfigManager = chain.getThisObject();
                    if (active && isCardEnabled() && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        return virtualDeviceAppConfig;
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}

            try {
                Method queryAppConfig = cfgMgrCls.getDeclaredMethod("queryAppConfig");
                hook("mydevices.app.config.query", queryAppConfig, chain -> {
                    Object mgr = chain.getThisObject();
                    capturedConfigManager = mgr;
                    if (active && isCardEnabled()) {
                        putInConfigMap(mgr, true);
                    }
                    Object res = chain.proceed();
                    if (active && isCardEnabled()) {
                        putInConfigMap(mgr, true);
                    }
                    return res;
                });
            } catch (NoSuchMethodException ignored) {}

            return true;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private boolean installObserverHooks() {
        try {
            Class<?> agentCls = loadClass(APP_AGENT_MGR);
            Class<?> obsCls = loadClass(DEVICE_APP_OBSERVER_CLASS);
            observerOnAdd = obsCls.getMethod("onDeviceAdd", String.class);
            observerOnUpdated = obsCls.getMethod("onDeviceUpdated", String.class);
            observerOnRemoved = obsCls.getMethod("onDeviceRemoved", String.class, boolean.class, String.class);

            Method addObs = agentCls.getDeclaredMethod("addDeviceObserver", String.class, obsCls);
            hook("mydevices.observer.add", addObs, chain -> {
                Object res = chain.proceed();
                if (active && VIRTUAL_PKG.equals(chain.getArg(0)) && obsCls.isInstance(chain.getArg(1))) {
                    var binding = observers.register(chain.getArg(1));
                    if (binding == null) return res;
                    ProbeLog.info("MYDEVICES_OBSERVER_CAPTURED source=MY_DEVICES");
                    try {
                        worker.execute(() -> {
                            if (active && observers.current() == binding && binding.announcedId == null && isCardEnabled()) {
                                requestPullSafe();
                                pushObserverStateLocked();
                            }
                        });
                    } catch (java.util.concurrent.RejectedExecutionException closed) { /* tearing down */ }
                }
                return res;
            });

            try {
                Method removeObs = agentCls.getDeclaredMethod("removeDeviceObserver", String.class);
                hook("mydevices.observer.remove", removeObs, chain -> {
                    if (active && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        observers.remove();
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}
            return true;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private Class<?> resolveProviderQueryByReflection() {
        try {
            Class<?> scannerCls = loadClass(DEVICE_APP_SCANNER);
            for (Method m : scannerCls.getDeclaredMethods()) {
                Class<?> ret = m.getReturnType();
                if (ret == null || ret.isPrimitive() || ret == Object.class || ret.getName().startsWith("java.")) {
                    continue;
                }
                try {
                    Method qa = ret.getDeclaredMethod("queryAllDevices", String.class);
                    Method qb = ret.getDeclaredMethod("queryDeviceById", String.class, String.class);
                    if (List.class.isAssignableFrom(qa.getReturnType()) && qb.getReturnType() == String.class) {
                        return ret;
                    }
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean installProviderQueryHooks(Class<?> queryCls) {
        try {
            Method queryAll = queryCls.getDeclaredMethod("queryAllDevices", String.class);
            Method queryById = queryCls.getDeclaredMethod("queryDeviceById", String.class, String.class);
            hook("mydevices.provider.all", queryAll, chain -> {
                Object rawUri = chain.getArg(0);
                if (active && isVirtualUri(rawUri)) {
                    if (!isCardEnabled()) return Collections.emptyList();
                    String json = currentDeviceJson(ensureSnapshot());
                    if (json.isEmpty()) {
                        worker.execute(this::requestPullSafe);
                        return Collections.emptyList();
                    }
                    logQueryServedThrottled();
                    return Collections.singletonList(json);
                }
                return chain.proceed();
            });
            hook("mydevices.provider.byid", queryById, chain -> {
                Object rawUri = chain.getArg(0);
                if (active && isVirtualUri(rawUri)) {
                    if (!isCardEnabled()) return "";
                    MyDevicesCardCodec.CardSnapshot snap = ensureSnapshot();
                    Object requestedId = chain.getArg(1);
                    if (snap != null && snap.valid() && snap.deviceId().equals(requestedId)) {
                        logQueryServedThrottled();
                        return currentDeviceJson(snap);
                    }
                    worker.execute(this::requestPullSafe);
                    return "";
                }
                return chain.proceed();
            });
            return true;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    /** The control center and icon converters both receive IDevice. */
    record DeviceIdentity(Method pkg, Method id) {
        static DeviceIdentity resolve(Class<?> device) throws NoSuchMethodException {
            return new DeviceIdentity(HostContract.instance(device, "getDeviceAppPackage", String.class),
                    HostContract.instance(device, "getMyDeviceId", String.class));
        }

        boolean matches(Object device, MyDevicesCardCodec.CardSnapshot watch) {
            if (device == null || watch == null || !watch.valid()) return false;
            try {
                return VIRTUAL_PKG.equals(pkg.invoke(device)) && watch.deviceId().equals(id.invoke(device));
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return false;
            }
        }
    }

    /** 17.25.30 classes.dex. CardsProxyManager.d dispatches show, hide and refresh events
     * to AppDeviceService.notifyEvent, which would open our in-memory authority as a provider.
     * The separate scanner callbacks and native device events must still run. */
    private void installCardEventHook() {
        try {
            Class<?> device = loadHostClass(IDEVICE_CLASS);
            Class<?> info = loadHostClass("com.oplus.mydevices.domain.entities.device.DeviceInfo");
            Class<?> cards = loadHostClass("aa.Pf");
            if (!device.isAssignableFrom(info) || !loadHostClass(MyDevicesControlSymbols.CARDS).isAssignableFrom(cards))
                throw new NoSuchMethodException("Card event contract changed");
            var identity = DeviceIdentity.resolve(device);
            Method dispatch = HostContract.declaredInstance(info, "isCardShouldDispatchShowEvent", boolean.class);
            module.deoptimize(HostContract.declaredInstance(cards, "d", void.class, int.class, List.class));
            hook("mydevices.card.dispatch", dispatch, chain -> {
                if (active && isCardEnabled() && identity.matches(chain.getThisObject(), latestSnapshot)) return false;
                return chain.proceed();
            });
            ProbeLog.info("MYDEVICES_CARD_HOOK_READY source=MY_DEVICES operation=CARD_EVENT");
        } catch (Throwable error) {
            ProbeLog.failure("MYDEVICES_CARD_HOOK_FAILED source=MY_DEVICES operation=CARD_EVENT", error);
        }
    }

    /** MyDevices 17.25.30 classes.dex, main process, onPackageReady loader. */
    private void installIconHooks() {
        Class<?> device;
        DeviceIdentity identity;
        try {
            device = loadHostClass(IDEVICE_CLASS);
            identity = DeviceIdentity.resolve(device);
        } catch (Throwable error) {
            ProbeLog.failure("MYDEVICES_CARD_HOOK_FAILED source=MY_DEVICES operation=ICON_IDENTITY", error);
            return;
        }
        try {
            Method lookup = loadHostClass(DEVICE_INFO_KT_CLASS).getDeclaredMethod("getPluginLookupPackage", device);
            if (!Modifier.isStatic(lookup.getModifiers()) || lookup.getReturnType() != String.class)
                throw new NoSuchMethodException("Unexpected plugin lookup contract");
            hook("mydevices.icon.plugin.pkg", lookup, chain -> {
                if (active && isCardEnabled() && identity.matches(chain.getArg(0), latestSnapshot)) {
                    return TargetProfile.MY_DEVICES.packageName;
                }
                return chain.proceed();
            });
        } catch (Throwable error) {
            ProbeLog.failure("MYDEVICES_CARD_HOOK_FAILED source=MY_DEVICES operation=ICON_PLUGIN", error);
        }
        try {
            Class<?> converter = loadHostClass(DEVICE_ICON_CONVERTER_CLASS);
            Method file = HostContract.declaredInstance(converter, "getIconFileByRawUri", File.class, device);
            Method uri = HostContract.declaredInstance(converter, "convertIconUri", String.class, device);
            hook("mydevices.icon.file", file, chain -> {
                File icon = iconForDevice(identity, chain.getArg(0));
                return icon != null ? icon : chain.proceed();
            });
            hook("mydevices.icon.uri", uri, chain -> {
                File icon = iconForDevice(identity, chain.getArg(0));
                return icon != null ? customIconContentUri(icon) : chain.proceed();
            });
            // The OEM bitmap method calls getIconFileByRawUri and decodes at the requested size.
            // Keep the original decoder and avoid file reads and bitmap allocations in our hooks.
            module.deoptimize(HostContract.declaredInstance(converter, "getDeviceBitmapIcon",
                    Bitmap.class, device, int.class));
            ProbeLog.info("MYDEVICES_CARD_HOOK_READY source=MY_DEVICES operation=ICON_CONVERTER");
        } catch (Throwable error) {
            ProbeLog.failure("MYDEVICES_CARD_HOOK_FAILED source=MY_DEVICES operation=ICON_CONVERTER", error);
        }
    }

    private Class<?> loadHostClass(String name) throws ClassNotFoundException {
        Class<?> cls = loadClass(name);
        if (cls.getClassLoader() != loader) throw new ClassNotFoundException(name);
        return cls;
    }

    private File iconForDevice(DeviceIdentity identity, Object device) {
        var watch = latestSnapshot;
        File file = currentCustomIconFile(watch);
        return active && file != null && isCardEnabled() && identity.matches(device, watch) ? file : null;
    }

    private File currentCustomIconFile(MyDevicesCardCodec.CardSnapshot watch) {
        CachedIcon icon = customIcon;
        return watch != null && icon != null && icon.deviceId().equals(watch.deviceId()) ? icon.file() : null;
    }

    private void clearCachedIcon() {
        customIcon = null;
        SharedPreferences prefs = cachePrefs;
        if (prefs != null) prefs.edit().remove("iconHash").remove("iconFileName").remove("iconDeviceId").apply();
    }

    // The system may evict cache/device_image while MyDevices is alive. Keep file I/O off its query hooks.
    private void checkIconOnWorker() {
        if (!active || !isCardEnabled()) return;
        CachedIcon icon = customIcon;
        if (icon != null && !icon.availableOnWorker()) clearCachedIcon();
        if (currentCustomIconFile(latestSnapshot) == null) requestPullSafe();
    }

    /**
     * Exact FileProvider content URI matching res/xml/file_paths.xml in MyDevices 17.25.15:
     * <cache-path name="deviceIcon" path="device_image/" /> -> content://com.oplus.mydevices.fileprovider/deviceIcon/<file>.
     * Required by QuickCardDeviceDataConverter.b() (which checks content:// + cacheDir/device_image/<file>).
     */
    private static String customIconContentUri(File icon) {
        return FILE_PROVIDER_URI_PREFIX + icon.getName();
    }

    private File iconCacheDir(Context ctx) {
        File base = ctx.getCacheDir();
        if (base == null) return null;
        File dir = new File(base, ICON_CACHE_SUBDIR);
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        return dir;
    }

    private static String detectIconExtension(byte[] bytes) {
        if (bytes != null && bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return ".webp";
        }
        return ".png";
    }

    private void persistCustomIcon(String deviceId, byte[] pngBytes, String hash) {
        Context ctx = app;
        if (ctx == null || pngBytes == null || pngBytes.length <= 64 || pngBytes.length > 220 * 1024
                || hash == null || hash.isEmpty() || !hash.matches("[A-Za-z0-9_-]{4,32}")) {
            return;
        }
        CachedIcon previous = customIcon;
        if (previous != null && hash.equals(previous.hash()) && deviceId.equals(previous.deviceId())
                && previous.availableOnWorker()) return;
        File dir = iconCacheDir(ctx);
        if (dir == null || !dir.isDirectory()) return;
        String ext = detectIconExtension(pngBytes);
        String fileName = MyDevicesIconCache.fileName(deviceId, hash, ".webp".equals(ext));
        if (fileName == null) return;
        File target = new File(dir, fileName);
        File tmp = new File(dir, ICON_FILE_PREFIX + hash + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(pngBytes);
            out.flush();
        } catch (Exception ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            return;
        }
        File[] existing = dir.listFiles();
        if (existing != null) {
            for (File old : existing) {
                if (old.isFile() && old.getName().startsWith(ICON_FILE_PREFIX)
                        && !old.getName().equals(target.getName())) {
                    old.delete();
                }
            }
        }
        customIcon = new CachedIcon(deviceId, hash, target);
        ProbeLog.info("MYDEVICES_ICON_SAVED source=MY_DEVICES");
        SharedPreferences prefs = cachePrefs;
        if (prefs != null) {
            try {
                prefs.edit()
                        .putString("iconHash", hash)
                        .putString("iconFileName", fileName)
                        .putString("iconDeviceId", deviceId)
                        .apply();
            } catch (RuntimeException ignored) {}
        }
    }

    private void restoreCachedIconFile() {
        Context ctx = app;
        SharedPreferences prefs = cachePrefs;
        if (ctx == null || prefs == null) return;
        try {
            String hash = prefs.getString("iconHash", "");
            if (hash == null || !hash.matches("[A-Za-z0-9_-]{4,32}")) return;
            File dir = iconCacheDir(ctx);
            if (dir == null) return;
            String savedName = prefs.getString("iconFileName", "");
            String deviceId = prefs.getString("iconDeviceId", "");
            // Legacy unscoped files have no trustworthy device association; refresh via Health.
            if (!MyDevicesIconCache.belongsTo(deviceId, savedName)) return;
            File f = new File(dir, savedName);
            if (f.isFile() && f.length() > 64) {
                customIcon = new CachedIcon(deviceId, hash, f);
            }
        } catch (RuntimeException ignored) {}
    }

    private void registerSyncReceiver() {
        Context ctx = app;
        if (ctx == null) return;
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (!active || intent == null || !MyDevicesWire.ACTION_SYNC.equals(intent.getAction())) return;
                    int uid = getSentFromUid();
                    String pkg = getSentFromPackage();
                    if (uid < 0 || !TargetProfile.HEALTH.packageName.equals(pkg)
                            || intent.getComponent() != null
                            || !TargetProfile.MY_DEVICES.packageName.equals(intent.getPackage())
                            || (intent.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY) == 0) {
                        return;
                    }
                    PendingResult pending = goAsync();
                    try {
                        worker.execute(() -> {
                            try {
                                if (!active || !SenderVerifier.verifyReminderSender(ctx, TargetProfile.HEALTH, uid, pkg)) {
                                    return;
                                }
                                MyDevicesCardCodec.CardSnapshot snap = MyDevicesWire.fromSyncIntent(intent);
                                if (snap == null) return;
                                var previous = latestSnapshot;
                                CachedIcon previousIcon = customIcon;
                                latestSnapshot = snap;
                                byte[] iconPng = intent.getByteArrayExtra(MyDevicesWire.EXTRA_ICON_PNG);
                                String iconHash = intent.getStringExtra(MyDevicesWire.EXTRA_ICON_HASH);
                                if (iconPng != null && iconHash != null) {
                                    persistCustomIcon(snap.deviceId(), iconPng, iconHash);
                                } else if (intent.getBooleanExtra(MyDevicesWire.EXTRA_ICON_CLEAR, false)
                                        || previousIcon != null && !previousIcon.availableOnWorker()) {
                                    clearCachedIcon();
                                }
                                writeCachedSnapshot(snap);
                                if (isCardEnabled()) {
                                    syncConfigMap(true);
                                    pushObserverStateLocked();
                                    if (controlCenter != null && (previous == null || !previous.deviceId().equals(snap.deviceId())
                                            || previous.batteryPercent()!=snap.batteryPercent() || previous.charging()!=snap.charging()
                                            || previous.connected()!=snap.connected() || !previous.watchName().equals(snap.watchName())
                                            || previousIcon != customIcon)) controlCenter.snapshotChanged();
                                    ProbeLog.info("MYDEVICES_CARD_UPDATED source=MY_DEVICES");
                                }
                            } catch (RuntimeException ignored) {
                            } finally {
                                pending.finish();
                            }
                        });
                    } catch (RuntimeException shuttingDown) {
                        pending.finish();
                    }
                }
            };
            ctx.registerReceiver(r, new IntentFilter(MyDevicesWire.ACTION_SYNC), Context.RECEIVER_EXPORTED);
            syncReceiver = r;
        } catch (RuntimeException ignored) {}
    }

    private void syncConfigMap(boolean enabled) {
        Object mgr = capturedConfigManager;
        if (mgr != null) putInConfigMap(mgr, enabled);
    }

    @SuppressWarnings("unchecked")
    private void putInConfigMap(Object mgr, boolean enabled) {
        Field f = configManagerMapField;
        if (mgr == null || f == null || virtualDeviceAppConfig == null) return;
        try {
            Object raw = f.get(mgr);
            if (raw instanceof Map<?, ?> map) {
                Map<Object, Object> m = (Map<Object, Object>) map;
                if (enabled) m.put(VIRTUAL_PKG, virtualDeviceAppConfig);
                else m.remove(VIRTUAL_PKG);
            }
        } catch (Throwable ignored) {}
    }

    private void requestPullSafe() {
        Context ctx = app;
        if (ctx != null && active && isCardEnabled()) {
            try { MyDevicesWire.requestPullFromHealth(ctx); } catch (RuntimeException ignored) {}
        }
    }

    /** Hot reload loses the module's observer reference while the host retains its registration.
     * A new registration or removal always wins over a recovery already running on the worker. */
    static final class ObserverSlot {
        static final class Binding {
            final Object receiver;
            String announcedId; // Worker only, never carried over to a replacement registration.
            Binding(Object receiver) { this.receiver = receiver; }

            // The host indexes incremental events by device ID. Commit each transition
            // only after its callback returns, so a failure can be retried independently.
            void publish(String next, Method add, Method update, Method remove,
                         java.util.function.BooleanSupplier stillCurrent) throws ReflectiveOperationException {
                if (announcedId != null && !announcedId.equals(next)) {
                    remove.invoke(receiver, announcedId, false, VIRTUAL_PKG);
                    announcedId = null;
                }
                if (next == null || !stillCurrent.getAsBoolean()) return;
                if (next.equals(announcedId)) {
                    update.invoke(receiver, next);
                } else {
                    add.invoke(receiver, next);
                    announcedId = next;
                }
            }
        }

        private boolean pending;
        private volatile Binding current;
        ObserverSlot(boolean reload) { pending = reload; }
        Binding current() { return current; }
        synchronized boolean pending() { return pending; }
        synchronized Binding register(Object observer) {
            if (observer == null || current != null && current.receiver == observer) return null;
            pending = false;
            current = new Binding(observer);
            return current;
        }
        synchronized boolean restore(Object observer) {
            return pending && register(observer) != null;
        }
        synchronized void remove() { pending = false; current = null; }
    }

    private void recoverObserverOnWorker() {
        if (!observers.pending() || !queryHookReady || !isEarlyHookReady()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastRecoveryMs < 30_000L) return;
        lastRecoveryMs = now;
        try {
            var recovery = new MyDevicesObserverRecovery(loader, loadHostClass(CONFIGURATION_MGR));
            Object registered = recovery.registered(loadHostClass(APP_AGENT_MGR), loadHostClass(DEVICE_APP_OBSERVER_CLASS));
            if (!active || !isCardEnabled() || !observers.pending()) return;
            capturedConfigManager = recovery.configuration;
            syncConfigMap(true);
            if (registered != null) {
                if (observers.restore(registered))
                    ProbeLog.info("MYDEVICES_OBSERVER_CAPTURED source=MY_DEVICES operation=OBSERVER_RECOVERY");
            } else if (observers.pending()) {
                // An absent scanner registers via addDeviceObserver. A cached scanner re-queries
                // our virtual package directly. No polling or retries without a new snapshot.
                recovery.rescan();
                ProbeLog.info("MYDEVICES_EARLY_HOOK source=MY_DEVICES operation=OBSERVER_RESCAN result=SUBMITTED");
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED source=MY_DEVICES operation=OBSERVER_RECOVERY", unavailable);
        }
    }

    private void pushObserverStateLocked() {
        if (!active || !isCardEnabled()) return;
        MyDevicesCardCodec.CardSnapshot snap = ensureSnapshot();
        if (snap == null || !snap.valid()) return;
        if (observers.current() == null) recoverObserverOnWorker();
        var binding = observers.current();
        if (binding == null || !active || !isCardEnabled()) return;
        publishObserverLocked(binding, snap.deviceId(), true);
    }

    private void removeFromObserverLocked() {
        var binding = observers.current();
        if (binding == null || binding.announcedId == null) return;
        publishObserverLocked(binding, null, true);
    }

    private void publishObserverLocked(ObserverSlot.Binding binding, String next, boolean retry) {
        try {
            binding.publish(next, observerOnAdd, observerOnUpdated, observerOnRemoved,
                    () -> active && observers.current() == binding && isCardEnabled());
        } catch (ReflectiveOperationException | RuntimeException error) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED source=MY_DEVICES operation=OBSERVER_UPDATE", error);
            if (!retry || !active) return;
            try {
                worker.schedule(() -> {
                    if (!active || observers.current() != binding || isCardEnabled() != (next != null)) return;
                    if (next != null && (latestSnapshot == null || !next.equals(latestSnapshot.deviceId()))) return;
                    publishObserverLocked(binding, next, false);
                }, 500L, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException closed) { /* tearing down */ }
        }
    }

    private MyDevicesCardCodec.CardSnapshot ensureSnapshot() {
        MyDevicesCardCodec.CardSnapshot snap = latestSnapshot;
        if (snap == null && cachePrefs != null) {
            snap = readCachedSnapshot();
            if (snap != null) latestSnapshot = snap;
        }
        return snap;
    }

    private String currentDeviceJson(MyDevicesCardCodec.CardSnapshot snap) {
        if (snap == null || !snap.valid()) return "";
        File icon = currentCustomIconFile(snap);
        long now = SystemClock.elapsedRealtime();
        if (now - lastIconCheckElapsedMs >= 10_000L) {
            lastIconCheckElapsedMs = now;
            try { worker.execute(this::checkIconOnWorker); } catch (java.util.concurrent.RejectedExecutionException ignored) {}
        }
        String iconUri = icon != null ? customIconContentUri(icon) : null;
        return MyDevicesCardCodec.toDeviceDataJson(snap, VIRTUAL_PKG, iconUri);
    }

    private void logQueryServedThrottled() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastQueryLogElapsedMs >= 5_000L) {
            lastQueryLogElapsedMs = now;
            ProbeLog.info("MYDEVICES_QUERY_SERVED source=MY_DEVICES");
        }
    }

    private void hook(String id, Method method, XposedInterface.Hooker hooker) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) {
            builder.setId(id);
        }
        XposedInterface.HookHandle handle = builder.intercept(hooker);
        synchronized (handles) {
            handles.add(handle);
        }
    }

    private Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    private static Method findCacheListMethod(Class<?> mgrCls) {
        Method found = null;
        for (Method m : mgrCls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isStatic(mod) || m.isSynthetic()) continue;
            if (m.getParameterCount() != 0) continue;
            if (CopyOnWriteArrayList.class.isAssignableFrom(m.getReturnType())) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    private static Field findMapField(Class<?> cfgMgrCls) {
        for (Field f : cfgMgrCls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && Map.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    static boolean isVirtualUri(Object rawUri) {
        return MyDevicesCardCodec.VIRTUAL_URI.equals(rawUri);
    }

    private static Object safeInvoke(Method m, Object target) {
        try { return m.invoke(target); } catch (Throwable ignored) { return null; }
    }

    private MyDevicesCardCodec.CardSnapshot readCachedSnapshot() {
        SharedPreferences prefs = cachePrefs;
        if (prefs == null) return null;
        try {
            String id = prefs.getString("deviceId", "");
            String name = prefs.getString("watchName", "");
            if (id == null || id.isEmpty() || name == null || name.isEmpty()) return null;
            MyDevicesCardCodec.CardSnapshot snap = new MyDevicesCardCodec.CardSnapshot(
                    id, name, "",
                    false, prefs.getInt("battery", -1), false,
                    prefs.getLong("updatedAt", 0L));
            return snap.valid() ? snap : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void writeCachedSnapshot(MyDevicesCardCodec.CardSnapshot snap) {
        SharedPreferences prefs = cachePrefs;
        if (prefs == null) return;
        try {
            prefs.edit()
                    .putString("deviceId", snap.deviceId())
                    .putString("watchName", snap.watchName())
                    .remove("mac")
                    .putInt("battery", snap.batteryPercent())
                    .putLong("updatedAt", snap.updatedAtMs())
                    .apply();
        } catch (RuntimeException ignored) {}
    }
}
