package io.github.watchlink.xposed;

import android.content.BroadcastReceiver;
import io.github.watchlink.timer.TimerRing;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.SenderVerifier;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.mydevices.MyDevicesCardCodec;
import io.github.watchlink.mydevices.MyDevicesWire;
import io.github.watchlink.setup.WatchLinkPrefs;
import io.github.watchlink.validation.DailyAlarmWire;
import io.github.watchlink.validation.HealthHostControl;
import io.github.watchlink.validation.HuaweiReminderService;
import io.github.watchlink.validation.HuaweiReminderService.OpenSnooze;
import io.github.watchlink.validation.PhoneRingWire;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Health :PhoneService bridge.
 * Receives authenticated Clock and Calendar strong-reminder rings and dispatches Huawei's
 * ExternalPhoneService directly under Health's own UID (zero AUTH_STATE_REQ on external apps,
 * zero Magisk, zero WatchLink process after boot).
 */
@RequiresApi(34)
final class HealthAlarmBridge extends BroadcastReceiver {
    private static final int TEST_ID_BASE = 0x60000000;
    private final Context app;
    private final int ownerUid;
    private final HostSettings settings;
    private final String[] sources;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "WatchLink-health-bridge");
        thread.setDaemon(true);
        return thread;
    });
    private final DailyAlarmObservation daily = new DailyAlarmObservation();
    private record PendingDaily(TargetProfile source, Intent intent, DailyOpenTime time) {}
    private final StartupEventBuffer<String, PendingDaily> startupReminders = new StartupEventBuffer<>(32, PhoneRingWire.MAX_AGE);
    private final AtomicInteger testSequence = new AtomicInteger(TEST_ID_BASE);

    private HealthExternalSender sender;
    private HealthCooperativeReadiness readiness;
    private HealthWifiBridge wifiBridge;
    private HealthLiveWindowBridge liveBridge;
    private HealthRawCommandBridge rawCommandBridge;
    private HealthSleepDndBridge sleepDndBridge;
    private HealthDisconnectNotificationBridge disconnectNotifyBridge;
    private HealthBatteryAlertBridge batteryAlertBridge;
    private HealthNotificationRemovalBridge notificationRemovalBridge;
    private HealthWechatTakeover wechatTakeover;
    private HealthWatchStatusCollector watchStatusCollector;
    private HealthDeviceSource healthDeviceSource;
    private HealthWatchImageResolver watchImageResolver;
    private volatile String lastSentIconHash = "";
    private volatile String lastSentIconDeviceId = "";
    private BroadcastReceiver myDevicesPullReceiver;
    private BroadcastReceiver controlReceiver;
    private volatile boolean registered;
    private volatile boolean installed;
    private volatile boolean serviceWitnessReady;
    private volatile boolean sdkObserverReady;
    private volatile String symbolSource = "DEGRADED";

    private ScheduledFuture<?> dailySafetyClose;

    private volatile String lastDispatchMode = "NONE";
    private volatile String lastActionSource = "NONE";

    private TestSession activeTest;
    private volatile String testState = "IDLE";
    private volatile String testDispatchMode = "NONE";
    private volatile String testActionSource = "NONE";

    private static final class TestSession {
        final String run;
        final int reminder;
        final String identifier;
        final String device;
        final CooperativeSessionMatch openMatch, closeMatch;
        final boolean sdkAvailable;
        boolean serviceReceived, directDispatched, outbound, closed;
        String answeredAction;
        boolean sdkAnswered, intentAnswered;
        ScheduledFuture<?> timeout;

        TestSession(String run, int reminder, String identifier, String device, boolean sdkAvailable) {
            this.run = run;
            this.reminder = reminder;
            this.identifier = identifier;
            this.device = device;
            this.sdkAvailable = sdkAvailable && device != null && !device.isEmpty();
            this.openMatch = this.sdkAvailable ? new CooperativeSessionMatch(device, reminder, false) : null;
            this.closeMatch = this.sdkAvailable ? new CooperativeSessionMatch(device, reminder, true) : null;
        }

        boolean dispatched() { return serviceReceived || directDispatched; }
    }

    HealthAlarmBridge(Context app, int ownerUid, HostSettings settings, String[] sources) {
        this.app = app;
        this.ownerUid = ownerUid;
        this.settings = settings;
        this.sources = sources;
        worker.setRemoveOnCancelPolicy(true);
    }

    void install(AlarmObserverInstaller installer, HostStartupCapture early) throws ReflectiveOperationException {
        if (ownerUid < 0) throw new IllegalStateException("HEALTH_BRIDGE_PLATFORM");

        // Mandatory unobfuscated hook on ExternalPhoneService.onStartCommand.
        serviceWitnessReady = installExternalServiceHook(installer);
        if (!serviceWitnessReady) throw new IllegalStateException("EXTERNAL_PHONE_SERVICE_UNAVAILABLE");

        // Receive authenticated OPEN/END while optional DEX resolution is still running.
        IntentFilter filter = new IntentFilter(DailyAlarmWire.OPEN);
        filter.addAction(DailyAlarmWire.END);
        registered = true;
        app.registerReceiver(this, filter, Context.RECEIVER_EXPORTED);
        HealthLiveWindowBridge live = new HealthLiveWindowBridge(app, settings, worker);
        liveBridge = live;
        live.receiveEarly();

        // Resolve optional obfuscated SDK symbols dynamically (cache -> one-time DEX scan -> reflection fallback).
        HealthSymbolResolver.Symbols symbols = HealthSymbolResolver.resolve(
                installer, new ApkSymbolCache(app, "health"), sources);
        sender = new HealthExternalSender(app, installer, symbols);

        // Optional SDK hooks & device catalog: degrade cleanly across future Health updates.
        sdkObserverReady = symbols != null && symbols.completeSdk() && installOptionalSdkHooks(installer, symbols);
        symbolSource = sdkObserverReady && symbols != null ? symbols.source() : "DEGRADED";
        ProbeLog.info("HEALTH_SYMBOLS_RESOLVED source=HEALTH resolver=" + symbolSource);
        ProbeLog.info((sdkObserverReady ? "HEALTH_SDK_OBSERVER_READY" : "HEALTH_SDK_OBSERVER_DEGRADED")
                + " sdk_observer=" + sdkObserverReady);

        settings.onDisabled(() -> worker.execute(() -> cancelActiveDailyFor(TargetProfile.CLOCK, false)));
        settings.onCalendarDisabled(() -> worker.execute(() -> cancelActiveDailyFor(TargetProfile.CALENDAR, false)));

        HealthCooperativeReadiness wifiCatalog = readiness;
        if (wifiCatalog == null) {
            try { wifiCatalog = new HealthCooperativeReadiness(installer, symbols); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                ProbeLog.failure("WIFI_DEVICE_CATALOG_UNAVAILABLE", unavailable);
            }
        }
        HealthWifiBridge wifi = new HealthWifiBridge(app, ownerUid, settings, sender, wifiCatalog, sdkObserverReady, worker);
        wifi.install(installer, symbols);
        wifiBridge = wifi;

        live.install(installer, symbols, readiness);

        HealthRawCommandBridge raw = new HealthRawCommandBridge(app, settings, worker, sender, readiness);
        raw.install(installer, symbols);
        rawCommandBridge = raw;

        HealthSleepDndBridge sleepDnd = new HealthSleepDndBridge(app, settings, worker, readiness);
        sleepDnd.install(installer, symbols, early);
        sleepDndBridge = sleepDnd;
        live.setQuietMode(sleepDnd::holdLiveForQuiet);

        HealthDisconnectNotificationBridge disconnectNotify =
                new HealthDisconnectNotificationBridge(app, settings, worker, readiness, sleepDnd);
        disconnectNotify.install(installer, symbols);
        disconnectNotifyBridge = disconnectNotify;
        wechatTakeover = new HealthWechatTakeover(app, settings, worker, disconnectNotify, sleepDnd);
        wechatTakeover.install(installer, symbols);
        notificationRemovalBridge = new HealthNotificationRemovalBridge(app, settings, worker, readiness, disconnectNotify);
        notificationRemovalBridge.install(installer, symbols);

        HealthBatteryAlertBridge batteryAlert = new HealthBatteryAlertBridge(
                app, settings, worker,
                disconnectNotify::dispatchSyntheticWatchNotification,
                () -> disconnectNotify.isWatchConnected()
                        || (readiness != null && readiness.readWatchDeviceInfo().connected()));
        batteryAlert.install(installer, symbols);
        batteryAlertBridge = batteryAlert;

        watchImageResolver = installer.watchImages(app);
        watchImageResolver.onChanged(()->{try{worker.execute(()->{
            if(installed&&watchStatusCollector!=null)pushWatchStatusToMyDevices(watchStatusCollector.snapshot(),true);
        });}catch(java.util.concurrent.RejectedExecutionException ignored){}});
        HealthWatchStatusCollector watchStatus = new HealthWatchStatusCollector(app, worker, readiness, sender);
        watchStatus.setChangeListener(snap -> {
            pushWatchStatusToMyDevices(snap, false);
            if (liveBridge != null && snap != null) liveBridge.onWatchConnectionObserved(snap.connected());
            HealthDisconnectNotificationBridge stage = disconnectNotifyBridge;
            if (stage != null && snap != null) {
                stage.onWatchConnectionObserved(snap.connected());
                if (wechatTakeover != null) wechatTakeover.onConnectionChanged(snap.connected());
                if (notificationRemovalBridge != null) notificationRemovalBridge.onConnectionChanged(snap.connected());
            }
            HealthBatteryAlertBridge bat = batteryAlertBridge;
            if (bat != null && snap != null) {
                bat.onWatchStatusObserved(snap);
            }
        });
        watchStatus.install(installer, symbols);
        watchStatusCollector = watchStatus;
        healthDeviceSource=new HealthDeviceSource(app,worker,settings,watchStatus,watchImageResolver);healthDeviceSource.install();
        registerMyDevicesPullReceiver();
        settings.onMyDevicesCardChanged(enabled -> worker.execute(() -> {
            if (installed && Boolean.TRUE.equals(enabled) && watchStatusCollector != null) {
                pushWatchStatusToMyDevices(watchStatusCollector.snapshot(), true);
            }
        }));
        settings.onTimerChanged(() -> worker.execute(() -> {
            if (!settings.isTimerEnabled()) cancelActiveDailyFor(TargetProfile.CLOCK, true);
            if (!settings.isTimerEnabled() || !settings.isTimerLiveWindowEnabled()) live.closeGroupLocked(true);
        }));

        controlReceiver = HealthHostControl.register(app, ownerUid, worker, this::handleControl);
        installed = true;
        installer.activate();
        live.startDispatch();
        startupReminders.attach((key, pending) -> worker.execute(() -> {
            try {
                if (installed && (DailyAlarmWire.END.equals(pending.intent().getAction())
                        || !startupReminders.terminated(key))) handleDailyMessage(pending.source(), pending.intent(), pending.time());
            } catch (RuntimeException | LinkageError error) {
                ProbeLog.failure("DAILY_HEALTH_CONTROL_UNAVAILABLE", error);
            }
        }), System.currentTimeMillis(), SystemClock.elapsedRealtime());

        notifyAlertSourcesReady();
    }

    private void notifyAlertSourcesReady() {
        for (TargetProfile target : new TargetProfile[]{TargetProfile.CLOCK, TargetProfile.CALENDAR}) {
            try {
                DailyAlarmWire.send(app, DailyAlarmWire.route(DailyAlarmWire.HEALTH_READY, target.packageName));
            } catch (RuntimeException unavailable) {
                ProbeLog.failure("DAILY_HEALTH_REPORT_UNAVAILABLE", unavailable);
            }
        }
    }

    private void registerMyDevicesPullReceiver() {
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (!installed || intent == null || !MyDevicesWire.ACTION_PULL.equals(intent.getAction())) return;
                    int uid = getSentFromUid();
                    String pkg = getSentFromPackage();
                    if (uid < 0 || !TargetProfile.MY_DEVICES.packageName.equals(pkg)
                            || intent.getComponent() != null
                            || !TargetProfile.HEALTH.packageName.equals(intent.getPackage())
                            || (intent.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY) == 0) {
                        return;
                    }
                    PendingResult pending = goAsync();
                    try {
                        worker.execute(() -> {
                            try {
                                if (installed && SenderVerifier.verifyReminderSender(app, TargetProfile.MY_DEVICES, uid, pkg)
                                        && watchStatusCollector != null) {
                                    boolean refresh = settings.isMyDevicesPullRefreshEnabled() && intent.getBooleanExtra(MyDevicesWire.EXTRA_REFRESH, false);
                                    pushWatchStatusToMyDevices(watchStatusCollector.snapshot(true, refresh), true);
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
            app.registerReceiver(r, new IntentFilter(MyDevicesWire.ACTION_PULL), Context.RECEIVER_EXPORTED);
            myDevicesPullReceiver = r;
        } catch (RuntimeException ignored) {}
    }

    private void pushWatchStatusToMyDevices(HealthWatchStatusCollector.WatchStatusSnapshot snap, boolean includeIcon) {
        if (!installed || snap == null || !settings.isMyDevicesCardEnabled()) return;
        String name = MyDevicesCardCodec.sanitizeDisplayName(snap.watchName());
        String rawMac = snap.rawMac() == null ? "" : snap.rawMac();
        if (!snap.connected() && rawMac.isEmpty() && snap.watchName().isEmpty()) return;
        String deviceId = snap.identity().cardId();
        if (deviceId.isEmpty()) return;
        MyDevicesCardCodec.CardSnapshot card = new MyDevicesCardCodec.CardSnapshot(
                deviceId, name, rawMac, snap.connected(),
                snap.batteryPercent(), snap.charging(),
                snap.updatedAtMs() > 0L ? snap.updatedAtMs() : System.currentTimeMillis());
        byte[] iconPng = null;
        String iconHash = null;
        boolean clearIcon = false;
        HealthWatchImageResolver resolver = watchImageResolver;
        if (resolver != null) {
            HealthWatchImageResolver.WatchIcon icon = resolver.resolveForWatch(
                    snap.productType(), snap.hiLinkDeviceId(), snap.deviceModel(),
                    snap.deviceSubModelId(), snap.watchName());
            if (icon != null && icon.valid() && (includeIcon || !icon.hash().equals(lastSentIconHash)
                    || !deviceId.equals(lastSentIconDeviceId))) {
                iconPng = icon.pngBytes();
                iconHash = icon.hash();
                lastSentIconHash = icon.hash();
                lastSentIconDeviceId = deviceId;
            }
            if(icon==null&&resolver.hasImagePreference()){clearIcon=true;lastSentIconHash="";lastSentIconDeviceId="";}
        }
        try {
            MyDevicesWire.sendSnapshotToMyDevices(app, card, iconPng, iconHash, clearIcon);
        } catch (RuntimeException ignored) {}
    }

    private boolean installExternalServiceHook(AlarmObserverInstaller installer) {
        try {
            ComponentName expected = HuaweiReminderService.serviceComponent();
            ServiceInfo info = app.getPackageManager().getServiceInfo(expected, 0);
            if (!info.exported || !HuaweiReminderService.PERMISSION.equals(info.permission)
                    || !TargetProfile.HEALTH.isReminderProcess(info.processName)) {
                return false;
            }
            Class<?> serviceType = installer.target(HuaweiReminderService.SERVICE);
            if (!android.app.Service.class.isAssignableFrom(serviceType)) return false;
            Method onStart = installer.method(serviceType, "onStartCommand", int.class, false,
                    Intent.class, int.class, int.class);
            installer.observeAround("health.external.start", onStart, chain -> {
                Intent incoming = (Intent) chain.getArg(0);
                if (incoming != null) observeServiceIntent(incoming, expected);
                return null;
            }, (chain, token, result) -> {});
            return true;
        } catch (Exception | LinkageError unavailable) {
            ProbeLog.failure("HEALTH_SERVICE_WITNESS_UNAVAILABLE", unavailable);
            return false;
        }
    }

    private boolean installOptionalSdkHooks(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        try {
            HealthCooperativeReadiness catalog = new HealthCooperativeReadiness(installer, symbols);
            Class<?> device = installer.target("com.huawei.unitedevice.entity.UniteDevice");
            Method key = installer.method(device, "getIdentify", String.class, false);
            Class<?> channel = ReminderMethodShape.implementation(installer::target, List.of(
                    installer.target("com.huawei.unitedevice.api.EngineChannelInterface"),
                    installer.target("com.huawei.unitedevice.api.UniteChannelInterface")),
                    symbols.sendFacadeClass());
            Method submit = ReminderMethodShape.packetMethod(channel, "sendCommand", 1, device, null);
            Method bytes = ReminderMethodShape.packetBytes(submit.getParameterTypes()[1]);
            WatchIngressProbe.installSdk(installer, symbols,
                    () -> anySessionArmed() || (wifiBridge != null && wifiBridge.needsSdkAckFrames()),
                    (mac, frame) -> observeSdk(true, mac, frame),
                    (mac, frame) -> {
                        HealthWatchStatusCollector collector = watchStatusCollector;
                        if (collector != null) collector.observeSdkFrame(mac, frame);
                    });
            installer.observeAround("health.sdk.send", submit, chain -> {
                if (anySessionArmed()) {
                    Object packet = chain.getArg(1);
                    Object target = chain.getArg(0);
                    if (packet != null && target != null) {
                        observeSdk(false, (String) key.invoke(target), (byte[]) bytes.invoke(packet));
                    }
                }
                return null;
            }, (chain, token, result) -> {});
            readiness = catalog;
            return true;
        } catch (Exception | LinkageError degraded) {
            readiness = null;
            return false;
        }
    }

    boolean deferHotReload() {
        HealthWifiBridge wifi = wifiBridge;
        HealthLiveWindowBridge live = liveBridge;
        HealthRawCommandBridge raw = rawCommandBridge;
        return anySessionArmed() || daily.owner() != null
                || (wifi != null && wifi.isBusy())
                || (live != null && live.isBusy())
                || (raw != null && raw.isCapturing())
                || (notificationRemovalBridge != null && notificationRemovalBridge.isAwaitingResponse())
                || (disconnectNotifyBridge != null && !disconnectNotifyBridge.prepareHotReload());
    }

    private boolean anySessionArmed() {
        HealthWifiBridge wifi = wifiBridge;
        HealthRawCommandBridge raw = rawCommandBridge;
        return daily.active(System.currentTimeMillis(), SystemClock.elapsedRealtime())
                || activeTest != null
                || (wifi != null && wifi.isAwaitingAck())
                || (raw != null && raw.isCapturing())
                || (notificationRemovalBridge != null && notificationRemovalBridge.isAwaitingResponse());
    }

    void close() {
        installed = false;
        startupReminders.close();
        settings.onDisabled(null);
        settings.onTimerChanged(null);
        settings.onCalendarDisabled(null);
        settings.onMyDevicesCardChanged(null);
        daily.stop();
        if (myDevicesPullReceiver != null) {
            try { app.unregisterReceiver(myDevicesPullReceiver); } catch (RuntimeException ignored) {}
            myDevicesPullReceiver = null;
        }
        if(healthDeviceSource!=null){healthDeviceSource.close();healthDeviceSource=null;}
        if(watchImageResolver!=null){watchImageResolver.close();watchImageResolver=null;}
        if (watchStatusCollector != null) {
            try { watchStatusCollector.close(); } catch (RuntimeException ignored) {}
            watchStatusCollector = null;
        }
        if (notificationRemovalBridge != null) { notificationRemovalBridge.close(); notificationRemovalBridge = null; }
        if (wechatTakeover != null) { wechatTakeover.close(); wechatTakeover = null; }
        if (sleepDndBridge != null) {
            try { sleepDndBridge.close(); } catch (RuntimeException ignored) {}
            sleepDndBridge = null;
        }
        if (batteryAlertBridge != null) {
            try { batteryAlertBridge.close(); } catch (RuntimeException ignored) {}
            batteryAlertBridge = null;
        }
        if (disconnectNotifyBridge != null) {
            try { disconnectNotifyBridge.close(); } catch (RuntimeException ignored) {}
            disconnectNotifyBridge = null;
        }
        if (rawCommandBridge != null) {
            try { rawCommandBridge.close(); } catch (RuntimeException ignored) {}
            rawCommandBridge = null;
        }
        if (liveBridge != null) {
            try { liveBridge.close(); } catch (RuntimeException ignored) {}
            liveBridge = null;
        }
        if (wifiBridge != null) {
            try { wifiBridge.close(); } catch (RuntimeException ignored) {}
            wifiBridge = null;
        }
        if (registered) {
            try { app.unregisterReceiver(this); } catch (RuntimeException ignored) {}
            registered = false;
        }
        if (controlReceiver != null) {
            try { app.unregisterReceiver(controlReceiver); } catch (RuntimeException ignored) {}
            controlReceiver = null;
        }
        worker.shutdownNow();
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (!registered || intent == null) return;
        String action = intent.getAction();
        if (!DailyAlarmWire.OPEN.equals(action) && !DailyAlarmWire.END.equals(action)) return;
        int uid = getSentFromUid();
        String pkg = getSentFromPackage();
        long receivedAt = System.currentTimeMillis(), receivedElapsed = SystemClock.elapsedRealtime();
        TargetProfile senderProfile = TargetProfile.fromPackage(pkg);
        if (uid < 0 || senderProfile == null || !senderProfile.isAlertSource() || intent.getComponent() != null
                || !TargetProfile.HEALTH.packageName.equals(intent.getPackage())
                || (intent.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY) == 0) {
            return;
        }
        PendingResult pending = goAsync();
        try {
            worker.execute(() -> {
                try {
                    if (registered && SenderVerifier.verifyReminderSender(app, senderProfile, uid, pkg)) {
                        String run = intent.getStringExtra("run");
                        if (!DailyAlarmWire.isRun(run)) return;
                        boolean terminal = DailyAlarmWire.END.equals(action);
                        // Older Timer END messages intentionally have no timestamps. Sender and
                        // run are authenticated; age the startup tombstone from receipt instead.
                        DailyOpenTime time = terminal ? new DailyOpenTime(receivedAt, receivedElapsed)
                                : readOpenTime(intent);
                        if (time.fresh(senderProfile, intent.getIntExtra("reminder", 0),
                                System.currentTimeMillis(), SystemClock.elapsedRealtime()))
                            startupReminders.put(pkg + ":" + run, new PendingDaily(senderProfile, new Intent(intent), time),
                                    time.verifiedAt(), time.verifiedElapsed(), terminal);
                    }
                } catch (RuntimeException | LinkageError error) {
                    ProbeLog.failure("DAILY_HEALTH_CONTROL_UNAVAILABLE", error);
                } finally {
                    pending.finish();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            pending.finish();
        }
    }

    private static DailyOpenTime readOpenTime(Intent intent) {
        long at = intent.getLongExtra("at", 0), start = intent.getLongExtra("elapsed", -1);
        if (!intent.getBooleanExtra("deliveryRetry", false)
                || (!intent.hasExtra(DailyOpenTime.VERIFIED_AT) && !intent.hasExtra(DailyOpenTime.VERIFIED_ELAPSED)))
            return new DailyOpenTime(at, start);
        // A partial stamp must fail validation, even inside the legacy window.
        return new DailyOpenTime(at, start, intent.getLongExtra(DailyOpenTime.VERIFIED_AT, 0),
                intent.getLongExtra(DailyOpenTime.VERIFIED_ELAPSED, -1));
    }

    private void handleDailyMessage(TargetProfile source, Intent intent, DailyOpenTime time) {
        String run = intent.getStringExtra("run");
        int reminder = intent.getIntExtra("reminder", 0);
        long at = time.at(), start = time.start();
        if (!DailyAlarmWire.isRun(run) || reminder <= 0) return;
        boolean timer = TimerRing.TYPE.equals(intent.getStringExtra(TimerRing.TYPE_EXTRA));
        if (timer != TimerRing.timerNotice(reminder) || (timer && source != TargetProfile.CLOCK)) return;

        long wall = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
        if (DailyAlarmWire.END.equals(intent.getAction())) {
            boolean closeWatch = intent.getBooleanExtra("closeWatch", true);
            var owner = daily.owner();
            boolean shouldClose = daily.end(source, run, reminder, wall, elapsed);
            if (owner != null && owner.matches(source, run, reminder)) {
                cancelDailyTimeout();
                if (shouldClose && closeWatch) closeDaily(owner);
            }
            // Keep a terminal run closed even if Health restarts with an older OPEN still pending.
            if (source == TargetProfile.CLOCK && !timer) claimDispatch(run, elapsed, false);
            return;
        }

        if (!time.fresh(source, reminder, wall, elapsed)) return;
        if (!settings.isEnabledFor(source, timer)) {
            dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, "DISABLED", wall, elapsed), "");
            return;
        }

        OpenSnooze snooze = OpenSnooze.forDaily(source, timer, intent.getIntExtra("snoozeMinutes", 0),
                intent.getIntExtra(DailyAlarmWire.WIRE_SNOOZE_MINUTES, 0));
        String identifier = intent.getStringExtra("openIdentifier");
        if (!snooze.identifier(run, reminder).equals(identifier)) {
            dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, "UNAVAILABLE", wall, elapsed), "");
            return;
        }

        // A real phone alarm or calendar strong reminder always preempts a standalone manual test reminder.
        if (activeTest != null) cancelTestLocked(true);

        String title = DailyReminderTitle.forWatch(intent.getStringExtra("title"));
        if (title == null) {
            title = source == TargetProfile.CALENDAR
                    ? HuaweiReminderService.CALENDAR_TITLE : timer ? "倒计时" : HuaweiReminderService.ALARM_TITLE;
        }
        boolean deliveryRetry = source == TargetProfile.CLOCK && !timer && intent.getBooleanExtra("deliveryRetry", false);
        if (deliveryRetry) {
            String status = daily.deliveryStatus(source, run, reminder, at, start, identifier, wall, elapsed);
            if (status != null) {
                dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, status, wall, elapsed), "");
                return;
            }
            if (intent.getBooleanExtra("queryOnly", false)) {
                // Health may have restarted after acknowledging the OPEN. Lost state is not
                // evidence that the watch missed it; querying must never create another alert.
                dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder,
                        "DISPATCH_UNCONFIRMED", wall, elapsed), "");
                return;
            }
        }

        closeExpiredDaily();
        String deviceMac = null;
        if (sdkObserverReady && readiness != null) {
            WatchCheck check = checkWatch();
            if (!check.canSend()) {
                if (deliveryRetry) ProbeLog.info("DAILY_HEALTH_WATCH_CHECK source=CLOCK result=" + check.state());
                dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, "WATCH_UNAVAILABLE", wall, elapsed), "");
                return;
            }
            deviceMac = check.rawDevice();
        }

        wall = System.currentTimeMillis();
        elapsed = SystemClock.elapsedRealtime();
        if (!time.fresh(source, reminder, wall, elapsed)) return;
        String armed = daily.arm(source, run, reminder, time, deviceMac, identifier, wall, elapsed,
                sdkObserverReady && deviceMac != null);
        if (armed == null) return;
        if (!"READY".equals(armed)) {
            dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, armed, wall, elapsed), "");
            return;
        }

        // Commit before entering either dispatch path. A crash can otherwise lose both the
        // in-memory session and its acknowledgement while the watch has already received OPEN.
        if (timer || deliveryRetry) {
            var claim = claimDispatch(run, elapsed, timer);
            if (claim != ReminderDispatchHistory.Claim.RESERVED) {
                daily.abort(run, reminder);
                String result = claim == ReminderDispatchHistory.Claim.DUPLICATE ? "DISPATCH_UNCONFIRMED" : "UNAVAILABLE";
                dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, result, wall, elapsed), "");
                return;
            }
        }
        if (deliveryRetry && !time.fresh(source, reminder, System.currentTimeMillis(), SystemClock.elapsedRealtime())) {
            releaseUnsentAlarm(run, reminder);
            return;
        }

        lastActionSource = "NONE";

        HealthExternalSender.Dispatch dispatch = sender.open(
                run, reminder, at, title, snooze, deviceMac,
                () -> {
                    if (!time.fresh(source, reminder, System.currentTimeMillis(), SystemClock.elapsedRealtime()))
                        throw new IllegalStateException("STALE_OPEN");
                    daily.markDirectDispatched(run, reminder);
                });
        lastDispatchMode = dispatch.mode();
        if (!dispatch.accepted()) {
            if (deliveryRetry && !releaseUnsentAlarm(run, reminder)) {
                // Direct send was entered: an exception does not prove that nothing reached the watch.
                daily.dispatched(run, reminder, "DISPATCH_UNCONFIRMED");
                scheduleDailyTimeout();
                dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder,
                        "DISPATCH_UNCONFIRMED", System.currentTimeMillis(), SystemClock.elapsedRealtime()), dispatch.mode());
                return;
            }
            daily.abort(run, reminder);
            dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, dispatch.error(), wall, elapsed), "");
            return;
        }

        scheduleDailyTimeout();
        String sentKind = dispatch.isDirect() ? "SENT_DIRECT" : "SENT";
        daily.dispatched(run, reminder, sentKind);
        dailyReport(new DailyAlarmObservation.Evidence(source, run, reminder, sentKind,
                System.currentTimeMillis(), SystemClock.elapsedRealtime()), dispatch.mode());
    }

    private static final String ALARM_HISTORY = "watchlink_alarm_dispatch_v1";

    private ReminderDispatchHistory.Claim claimDispatch(String run, long elapsed, boolean timer) {
        String failure = timer ? "TIMER_HISTORY_UNAVAILABLE" : "DAILY_HEALTH_HISTORY_UNAVAILABLE";
        try {
            String name = timer ? "watchlink_timer_dispatch_v1" : ALARM_HISTORY;
            var claim = ReminderDispatchHistory.claim(app.getSharedPreferences(name, Context.MODE_PRIVATE), run, elapsed);
            if (claim == ReminderDispatchHistory.Claim.UNAVAILABLE) ProbeLog.info(failure);
            return claim;
        } catch (RuntimeException unavailable) {
            ProbeLog.failure(failure, unavailable);
            return ReminderDispatchHistory.Claim.UNAVAILABLE;
        }
    }

    private boolean releaseUnsentAlarm(String run, int reminder) {
        if (!daily.releaseUndispatched(run, reminder)) return false;
        try {
            return ReminderDispatchHistory.release(app.getSharedPreferences(ALARM_HISTORY, Context.MODE_PRIVATE), run);
        } catch (RuntimeException unavailable) {
            ProbeLog.failure("DAILY_HEALTH_HISTORY_UNAVAILABLE", unavailable);
            return false;
        }
    }

    private void scheduleDailyTimeout() {
        cancelDailyTimeout();
        var owner = daily.owner();
        if (owner == null) return;
        dailySafetyClose = worker.schedule(() -> {
            if (owner != daily.owner()) return;
            dailySafetyClose = null;
            long now = SystemClock.elapsedRealtime();
            if (owner.remaining(now) > 0) scheduleDailyTimeout();
            else if (daily.claimExpiredClose(owner.source(), owner.run(), owner.reminder(), now)) closeDaily(owner);
        }, owner.remaining(SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
    }

    private void cancelDailyTimeout() {
        if (dailySafetyClose != null) {
            dailySafetyClose.cancel(false);
            dailySafetyClose = null;
        }
    }

    private void cancelActiveDailyFor(TargetProfile source, boolean timer) {
        var owner = daily.owner();
        if (owner == null || source != owner.source() || timer != TimerRing.timerNotice(owner.reminder())) return;
        cancelDailyTimeout();
        if (daily.end(source, owner.run(), owner.reminder(), System.currentTimeMillis(), SystemClock.elapsedRealtime()))
            closeDaily(owner);
    }

    private void closeExpiredDaily() {
        var expired = daily.takeExpired(System.currentTimeMillis(), SystemClock.elapsedRealtime());
        if (expired == null) return;
        cancelDailyTimeout();
        closeDaily(expired);
    }

    private void closeDaily(DailyAlarmObservation.Owner owner) {
        // ExternalPhoneService routes to the current watch. Never send an old ID across a handover.
        if (!owner.matchesRoute(readiness == null ? null : readiness.connectedToken())) {
            ProbeLog.info("HEALTH_DISPATCH_FAILED result=WATCH_UNAVAILABLE");
            return;
        }
        sender.close(owner.run(), owner.reminder(), owner.device());
    }

    private void observeServiceIntent(Intent incoming, ComponentName expected) {
        String action = incoming.getAction();
        long wall = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
        if (HuaweiReminderService.ACTION.equals(action) && expected.equals(incoming.getComponent())) {
            Bundle attributes = incoming.getBundleExtra("attribute");
            if (attributes == null || attributes.getInt("type", -1) != 0) return;
            int id = attributes.getInt("notification_id", 0);
            String identifier = incoming.getIdentifier();
            DailyAlarmObservation.Evidence evidence = daily.serviceReceived(id, identifier, wall, elapsed);
            if (evidence != null) {
                worker.execute(() -> dailyReport(evidence, ""));
                return;
            }
            worker.execute(() -> onTestServiceReceived(id, identifier));
            return;
        }
        if (HuaweiReminderService.DEVICE_ACTION.equals(action)) {
            int id = incoming.getIntExtra("notification_id", 0);
            int code = incoming.getIntExtra("action", 0);
            if (id <= 0 || (code != 1 && code != 2)) return;
            String op = code == 1 ? "SNOOZE" : "DISMISS";
            ProbeLog.info("HEALTH_DEVICE_ACTION_INTENT operation=" + op);
            DailyAlarmObservation.Evidence evidence = daily.serviceAction(id, code, wall, elapsed);
            if (evidence != null) {
                worker.execute(() -> {
                    if ("ACTION_DUAL_CONFIRMED".equals(evidence.kind())) {
                        lastActionSource = "SDK_AND_INTENT";
                        ProbeLog.info("HEALTH_ACTION_DUAL_CONFIRMED operation=" + op);
                    } else {
                        lastActionSource = evidence.actionSource();
                    }
                    dailyReport(evidence, "");
                });
                return;
            }
            worker.execute(() -> onTestAction(id, op, false));
        }
    }

    private synchronized void observeSdk(boolean received, String device, byte[] frame) {
        HealthNotificationRemovalBridge removal = notificationRemovalBridge;
        if (removal != null) removal.observeSdkFrame(received, device, frame);
        HealthRawCommandBridge raw = rawCommandBridge;
        if (raw != null) {
            raw.observeSdkFrame(received, frame);
        }
        HealthWifiBridge wifi = wifiBridge;
        if (wifi != null) {
            wifi.observeSdkFrame(received, device, frame);
        }
        long wall = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
        DailyAlarmObservation.Evidence evidence = daily.observe(received, device, frame, wall, elapsed);
        if (evidence != null) {
            try {
                worker.execute(() -> {
                    if ("SNOOZE".equals(evidence.kind()) || "DISMISS".equals(evidence.kind())) {
                        lastActionSource = evidence.actionSource();
                        ProbeLog.info("HEALTH_SDK_ACTION operation=" + evidence.kind());
                    } else if ("ACTION_DUAL_CONFIRMED".equals(evidence.kind())) {
                        lastActionSource = "SDK_AND_INTENT";
                        ProbeLog.info("HEALTH_ACTION_DUAL_CONFIRMED");
                    }
                    dailyReport(evidence, "");
                });
            } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {}
        }
        TestSession test = activeTest;
        if (test != null && test.sdkAvailable && test.dispatched()) {
            String closeKind = test.closeMatch.observe(received, device, frame);
            if (closeKind != null) {
                test.closed = true;
                worker.execute(() -> finishTestLocked("CLOSED"));
                return;
            }
            if (!test.closed) {
                String kind = test.openMatch.observe(received, device, frame);
                if ("OUTBOUND".equals(kind)) {
                    test.outbound = true;
                    testState = "OUTBOUND";
                    ProbeLog.info("HEALTH_TEST_STATUS result=OUTBOUND");
                } else if ("SNOOZE".equals(kind) || "DISMISS".equals(kind)) {
                    ProbeLog.info("HEALTH_SDK_ACTION operation=" + kind);
                    worker.execute(() -> onTestAction(test.reminder, kind, true));
                }
            }
        }
    }

    private void onTestServiceReceived(int id, String identifier) {
        TestSession test = activeTest;
        if (test == null || test.closed || test.serviceReceived
                || test.reminder != id || !test.identifier.equals(identifier)) return;
        test.serviceReceived = true;
        if (!"OUTBOUND".equals(testState) && !"SNOOZE".equals(testState) && !"DISMISS".equals(testState)) {
            testState = "SERVICE_RECEIVED";
        }
        ProbeLog.info("HEALTH_TEST_STATUS result=SERVICE_RECEIVED");
    }

    private void onTestAction(int id, String op, boolean fromSdk) {
        TestSession test = activeTest;
        if (test == null || test.reminder != id || !test.dispatched()) return;
        if (test.answeredAction != null) {
            if (op.equals(test.answeredAction)) {
                if (fromSdk) test.sdkAnswered = true;
                else test.intentAnswered = true;
                if (test.sdkAnswered && test.intentAnswered) {
                    testActionSource = "SDK_AND_INTENT";
                    lastActionSource = "SDK_AND_INTENT";
                    ProbeLog.info("HEALTH_ACTION_DUAL_CONFIRMED operation=" + op);
                }
            }
            return;
        }
        test.answeredAction = op;
        if (fromSdk) test.sdkAnswered = true;
        else test.intentAnswered = true;
        testActionSource = fromSdk ? "SDK_ONLY" : "INTENT_ONLY";
        lastActionSource = testActionSource;
        testState = op;
        ProbeLog.info("HEALTH_TEST_STATUS result=" + op + " action_source=" + testActionSource);
        // Close the test reminder on watch after a brief grace window so dual-channel confirmation can arrive.
        worker.schedule(() -> {
            if (activeTest == test) {
                sender.close(test.run, test.reminder, test.device);
                finishTestLocked(test.answeredAction);
            }
        }, 400, TimeUnit.MILLISECONDS);
    }

    private void dailyReport(DailyAlarmObservation.Evidence evidence, String dispatchMode) {
        try {
            if (!installed || evidence.source() == null) return;
            Intent status = DailyAlarmWire.route(DailyAlarmWire.STATUS, evidence.source().packageName)
                    .putExtra("run", evidence.run())
                    .putExtra("reminder", evidence.reminder())
                    .putExtra(TimerRing.TYPE_EXTRA, TimerRing.timerNotice(evidence.reminder()) ? TimerRing.TYPE : "ALARM")
                    .putExtra("kind", evidence.kind())
                    .putExtra("at", evidence.wall())
                    .putExtra("elapsed", evidence.elapsed());
            if (dispatchMode != null && !dispatchMode.isEmpty()) status.putExtra("dispatchMode", dispatchMode);
            if (evidence.actionSource() != null && !evidence.actionSource().isEmpty()) {
                status.putExtra("actionSource", evidence.actionSource());
            }
            DailyAlarmWire.send(app, status);
            if (!"ACTION_DUAL_CONFIRMED".equals(evidence.kind())) {
                ProbeLog.info("DAILY_HEALTH_" + evidence.kind() + " source=" + evidence.source());
            }
        } catch (RuntimeException error) {
            ProbeLog.failure("DAILY_HEALTH_REPORT_UNAVAILABLE", error);
        }
    }

    private record WatchCheck(String state, String rawDevice) {
        boolean canSend() {
            return "READY_SUPPORTED_ON".equals(state) || "READY_SUPPORTED_UNSET".equals(state);
        }
    }

    private WatchCheck checkWatch() {
        if (!sdkObserverReady || readiness == null) return new WatchCheck("DEGRADED", null);
        String token = readiness.connectedToken();
        if (token == null) return new WatchCheck("WATCH_DISCONNECTED", null);
        HealthCooperativeReadiness.Result result = readiness.readSingle(app, token);
        if (result == null) return new WatchCheck("UNKNOWN", null);
        return new WatchCheck(result.kind(), result.matchingRawDevice());
    }

    private HealthHostControl.Reply handleControl(String command) {
        switch (command) {
            case HealthHostControl.ENABLE -> settings.setLocalFallback(true);
            case HealthHostControl.DISABLE -> {
                settings.setLocalFallback(false);
                cancelActiveDailyFor(TargetProfile.CLOCK, false);
            }
            case HealthHostControl.ENABLE_CALENDAR -> settings.setLocalCalendarFallback(true);
            case HealthHostControl.DISABLE_CALENDAR -> {
                settings.setLocalCalendarFallback(false);
                cancelActiveDailyFor(TargetProfile.CALENDAR, false);
            }
            case HealthHostControl.ENABLE_WIFI_AUTO -> {
                settings.setLocalWifiAutoSyncFallback(true);
                if (wifiBridge != null) wifiBridge.triggerCurrentWifiSync("SETTING_ENABLED", false);
            }
            case HealthHostControl.DISABLE_WIFI_AUTO -> settings.setLocalWifiAutoSyncFallback(false);
            case HealthHostControl.SYNC_CURRENT_WIFI -> {
                if (wifiBridge != null) wifiBridge.triggerCurrentWifiSync("MANUAL", true);
            }
            case HealthHostControl.ENABLE_LIVE_WINDOW -> {
                settings.setLocalLiveWindowFallback(true);
                if (liveBridge != null) liveBridge.onSettingsFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_LIVE_WINDOW -> {
                settings.setLocalLiveWindowFallback(false);
                if (liveBridge != null) liveBridge.onSettingsFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_GAME_FLASHBACK -> {
                settings.setLocalGameFlashbackFallback(true);
                if (liveBridge != null) liveBridge.onGameFlashbackFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_GAME_FLASHBACK -> {
                settings.setLocalGameFlashbackFallback(false);
                if (liveBridge != null) liveBridge.onGameFlashbackFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_NOTIFY_MUTE_DND -> {
                settings.setLocalNotifyMuteDndFallback(true);
                if (liveBridge != null) liveBridge.onNotifyMuteDndFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_NOTIFY_MUTE_DND -> {
                settings.setLocalNotifyMuteDndFallback(false);
                if (liveBridge != null) liveBridge.onNotifyMuteDndFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_NOTIFY_SILENT_PUSH -> {
                settings.setLocalNotifySilentPushFallback(true);
                if (liveBridge != null) liveBridge.onNotifySilentPushFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_NOTIFY_SILENT_PUSH -> {
                settings.setLocalNotifySilentPushFallback(false);
                if (liveBridge != null) liveBridge.onNotifySilentPushFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_NOTIFY_SILENT_FOCUS -> {
                settings.setLocalNotifySilentFocusFallback(true);
                if (liveBridge != null) liveBridge.onNotifySilentFocusFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_NOTIFY_SILENT_FOCUS -> {
                settings.setLocalNotifySilentFocusFallback(false);
                if (liveBridge != null) liveBridge.onNotifySilentFocusFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_NOTIFY_SILENT_GAME -> {
                settings.setLocalNotifySilentGameFallback(true);
                if (liveBridge != null) liveBridge.onNotifySilentGameFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_NOTIFY_SILENT_GAME -> {
                settings.setLocalNotifySilentGameFallback(false);
                if (liveBridge != null) liveBridge.onNotifySilentGameFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_NOTIFY_DISCONNECT_STAGE -> {
                settings.setLocalNotifyDisconnectStageFallback(true);
                if (disconnectNotifyBridge != null) disconnectNotifyBridge.onSettingsFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_NOTIFY_DISCONNECT_STAGE -> {
                settings.setLocalNotifyDisconnectStageFallback(false);
                if (disconnectNotifyBridge != null) disconnectNotifyBridge.onSettingsFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_NOTIFY_BURST_THROTTLE -> {
                settings.setLocalNotifyBurstThrottleFallback(true);
                if (disconnectNotifyBridge != null) disconnectNotifyBridge.onBurstThrottleFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_NOTIFY_BURST_THROTTLE -> {
                settings.setLocalNotifyBurstThrottleFallback(false);
                if (disconnectNotifyBridge != null) disconnectNotifyBridge.onBurstThrottleFallbackChanged(false);
            }
            case HealthHostControl.ENABLE_BATTERY_PHONE_FULL_WATCH ->
                    settings.setLocalBatteryPhoneFullWatchFallback(true);
            case HealthHostControl.DISABLE_BATTERY_PHONE_FULL_WATCH ->
                    settings.setLocalBatteryPhoneFullWatchFallback(false);
            case HealthHostControl.ENABLE_BATTERY_PHONE_LOW_WATCH ->
                    settings.setLocalBatteryPhoneLowWatchFallback(true);
            case HealthHostControl.DISABLE_BATTERY_PHONE_LOW_WATCH ->
                    settings.setLocalBatteryPhoneLowWatchFallback(false);
            case HealthHostControl.ENABLE_BATTERY_WATCH_FULL_PHONE ->
                    settings.setLocalBatteryWatchFullPhoneFallback(true);
            case HealthHostControl.DISABLE_BATTERY_WATCH_FULL_PHONE ->
                    settings.setLocalBatteryWatchFullPhoneFallback(false);
            case HealthHostControl.ENABLE_BATTERY_WATCH_LOW_PHONE ->
                    settings.setLocalBatteryWatchLowPhoneFallback(true);
            case HealthHostControl.DISABLE_BATTERY_WATCH_LOW_PHONE ->
                    settings.setLocalBatteryWatchLowPhoneFallback(false);
            case HealthHostControl.ENABLE_SLEEP_AUTO_DND -> settings.setLocalSleepAutoDndFallback(true);
            case HealthHostControl.DISABLE_SLEEP_AUTO_DND -> settings.setLocalSleepAutoDndFallback(false);
            case HealthHostControl.ENABLE_WAKE_EXIT_DND -> settings.setLocalWakeExitDndFallback(true);
            case HealthHostControl.DISABLE_WAKE_EXIT_DND -> settings.setLocalWakeExitDndFallback(false);
            case HealthHostControl.ENABLE_SLEEP_PAUSE_MEDIA -> settings.setLocalSleepPauseMediaFallback(true);
            case HealthHostControl.DISABLE_SLEEP_PAUSE_MEDIA -> settings.setLocalSleepPauseMediaFallback(false);
            case HealthHostControl.ENABLE_SLEEP_STOP_VIDEO -> settings.setLocalSleepStopVideoFallback(true);
            case HealthHostControl.DISABLE_SLEEP_STOP_VIDEO -> {
                settings.setLocalSleepStopVideoFallback(false);
                if (sleepDndBridge != null) sleepDndBridge.cancelScreenOff();
            }
            case HealthHostControl.ENABLE_MYDEVICES_CARD -> {
                settings.setLocalMyDevicesCardFallback(true);
                if (watchStatusCollector != null) pushWatchStatusToMyDevices(watchStatusCollector.snapshot(), true);
            }
            case HealthHostControl.DISABLE_MYDEVICES_CARD -> settings.setLocalMyDevicesCardFallback(false);
            case HealthHostControl.SET_MYDEVICES_TAP_HEALTH ->
                    settings.setLocalMyDevicesTapTargetFallback(WatchLinkPrefs.TAP_TARGET_HEALTH);
            case HealthHostControl.SET_MYDEVICES_TAP_WATCHLINK ->
                    settings.setLocalMyDevicesTapTargetFallback(WatchLinkPrefs.TAP_TARGET_WATCHLINK);
            case HealthHostControl.TEST_LIVE_WINDOW -> {
                if (liveBridge != null) liveBridge.startLiveTest();
            }
            case HealthHostControl.CANCEL_LIVE_WINDOW -> {
                if (liveBridge != null) liveBridge.cancelLiveTest();
            }
            case HealthHostControl.ENABLE_RAW_DEBUG -> {
                settings.setLocalRawCommandDebugFallback(true);
                if (rawCommandBridge != null) rawCommandBridge.onSettingsFallbackChanged(true);
            }
            case HealthHostControl.DISABLE_RAW_DEBUG -> {
                settings.setLocalRawCommandDebugFallback(false);
                if (rawCommandBridge != null) rawCommandBridge.onSettingsFallbackChanged(false);
            }
            case HealthHostControl.TEST -> startManualTestLocked();
            case HealthHostControl.CANCEL_TEST -> cancelTestLocked(true);
            default -> {
                int leadSec = HealthHostControl.parseGameFlashbackLeadSecCommand(command);
                if (leadSec >= 0) {
                    settings.setLocalGameFlashbackLeadSecFallback(leadSec);
                    if (liveBridge != null) liveBridge.onGameFlashbackLeadSecChanged(leadSec);
                } else {
                    int burstSec = HealthHostControl.parseNotifyBurstThrottleSecCommand(command);
                    if (burstSec >= 0) {
                        settings.setLocalNotifyBurstThrottleSecFallback(burstSec);
                    } else {
                        int phoneLow = HealthHostControl.parseBatteryPhoneLowThresholdCommand(command);
                        if (phoneLow >= 0) {
                            settings.setLocalBatteryPhoneLowThresholdFallback(phoneLow);
                        } else {
                            int watchLow = HealthHostControl.parseBatteryWatchLowThresholdCommand(command);
                            if (watchLow >= 0) {
                                settings.setLocalBatteryWatchLowThresholdFallback(watchLow);
                            } else {
                                int watchCharge = HealthHostControl.parseBatteryWatchChargeThresholdCommand(command);
                                if (watchCharge >= 0) {
                                    settings.setLocalBatteryWatchChargeThresholdFallback(watchCharge);
                                } else {
                                    String customPkgs = HealthHostControl.parseSleepStopVideoCustomPkgsCommand(command);
                                    if (customPkgs != null) {
                                        settings.setLocalSleepStopVideoCustomPkgsFallback(customPkgs);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        WatchCheck watch = checkWatch();
        HealthWifiBridge.StatusSnapshot wifi = wifiBridge != null
                ? wifiBridge.statusSnapshot()
                : new HealthWifiBridge.StatusSnapshot("UNKNOWN", false, 0, "NONE", "NONE", 0L);
        HealthLiveWindowBridge.StatusSnapshot live = liveBridge != null
                ? liveBridge.statusSnapshot()
                : new HealthLiveWindowBridge.StatusSnapshot("UNKNOWN", 0, "NONE", "NONE", "NONE", "IDLE");
        HealthSleepDndBridge.StatusSnapshot sleep = sleepDndBridge != null
                ? sleepDndBridge.statusSnapshot()
                : new HealthSleepDndBridge.StatusSnapshot("UNKNOWN", false, false, "NONE", 0L, 0L, 0L);
        boolean isStatusQuery = HealthHostControl.QUERY.equals(command);
        boolean isForceRefresh = HealthHostControl.REFRESH_WATCH_STATUS.equals(command);
        HealthWatchStatusCollector.WatchStatusSnapshot watchStatus = watchStatusCollector != null
                ? watchStatusCollector.snapshot(isStatusQuery || isForceRefresh, isForceRefresh)
                : HealthWatchStatusCollector.WatchStatusSnapshot.DISCONNECTED;
        if (isForceRefresh && watchStatus.connected()) {
            pushWatchStatusToMyDevices(watchStatus, false);
        }
        return new HealthHostControl.Reply(
                true,
                settings.isEnabled(),
                settings.isCalendarEnabled(),
                settings.remoteAvailable(),
                serviceWitnessReady,
                sdkObserverReady,
                symbolSource,
                watch.state(),
                lastDispatchMode,
                lastActionSource,
                testState,
                testDispatchMode,
                testActionSource,
                settings.isWifiAutoSyncEnabled(),
                wifi.watchSupport(),
                wifi.ackReady(),
                wifi.syncedCount(),
                wifi.lastResult(),
                wifi.lastSource(),
                wifi.lastAt(),
                settings.isLiveWindowEnabled(),
                live.watchSupport(),
                live.activeCount(),
                live.lastResult(),
                live.lastSource(),
                live.dispatchMode(),
                live.testState(),
                settings.isRawCommandDebugEnabled(),
                settings.isGameFlashbackEnabled(),
                settings.gameFlashbackLeadSec(),
                settings.isNotifyMuteDndEnabled(),
                settings.isSleepAutoDndEnabled(),
                sleep.watchSupport(),
                sleep.hookReady(),
                sleep.dndPolicyAccess(),
                sleep.lastEvent(),
                sleep.lastAt(),
                sleep.lastFallAsleepAt(),
                sleep.lastWakeUpAt(),
                settings.isWakeExitDndEnabled(),
                settings.isNotifySilentPushEnabled(),
                readiness == null ? "UNKNOWN" : readiness.readSilentPushSupport(),
                settings.isNotifySilentFocusEnabled(),
                settings.isNotifySilentGameEnabled(),
                settings.isSleepPauseMediaEnabled(),
                watchStatus.connected(),
                watchStatus.watchName(),
                watchStatus.batteryPercent(),
                watchStatus.charging(),
                watchStatus.updatedAtMs(),
                settings.isMyDevicesCardEnabled(),
                settings.myDevicesTapTarget(),
                settings.isSleepStopVideoEnabled(),
                settings.sleepStopVideoCustomPkgs(),
                sleep.writeSettingsAccess(),
                settings.isNotifyDisconnectStageEnabled(),
                settings.isNotifyBurstThrottleEnabled(),
                settings.notifyBurstThrottleSec(),
                settings.isBatteryPhoneFullWatchEnabled(),
                settings.isBatteryPhoneLowWatchEnabled(),
                settings.batteryPhoneLowThreshold(),
                settings.isBatteryWatchFullPhoneEnabled(),
                settings.isBatteryWatchLowPhoneEnabled(),
                settings.batteryWatchLowThreshold(),
                settings.batteryWatchChargeThreshold());
    }

    private void startManualTestLocked() {
        closeExpiredDaily();
        if (daily.active(System.currentTimeMillis(), SystemClock.elapsedRealtime()) || activeTest != null) {
            testState = "BUSY";
            return;
        }
        WatchCheck watch = checkWatch();
        if (sdkObserverReady && !watch.canSend()) {
            testState = "WATCH_UNAVAILABLE";
            ProbeLog.info("HEALTH_TEST_STATUS result=WATCH_UNAVAILABLE");
            return;
        }
        String run = UUID.randomUUID().toString();
        int reminder = testSequence.incrementAndGet();
        if (reminder <= TEST_ID_BASE || reminder >= 0x6fffffff) {
            testSequence.set(TEST_ID_BASE + 1);
            reminder = TEST_ID_BASE + 1;
        }
        OpenSnooze snooze = new OpenSnooze(HuaweiReminderService.SNOOZE_MINUTES, HuaweiReminderService.SNOOZE_MINUTES);
        String identifier = snooze.identifier(run, reminder);
        TestSession session = new TestSession(run, reminder, identifier, watch.rawDevice(), sdkObserverReady);
        activeTest = session;
        testState = "SENDING";
        testDispatchMode = "NONE";
        testActionSource = "NONE";
        ProbeLog.info("HEALTH_TEST_REQUESTED");

        long now = System.currentTimeMillis();
        HealthExternalSender.Dispatch dispatch = sender.open(
                run, reminder, now, HuaweiReminderService.TEST_TITLE, snooze,
                watch.rawDevice(), () -> session.directDispatched = true);
        testDispatchMode = dispatch.mode();
        lastDispatchMode = dispatch.mode();
        if (!dispatch.accepted()) {
            activeTest = null;
            testState = dispatch.error();
            ProbeLog.info("HEALTH_TEST_FINISHED result=" + dispatch.error());
            return;
        }
        if ("SENDING".equals(testState)) testState = dispatch.isDirect() ? "SENT_DIRECT" : "SENT";
        session.timeout = worker.schedule(() -> {
            if (activeTest == session) cancelTestLocked(true);
        }, DailyAlarmWire.TEST_WINDOW, TimeUnit.MILLISECONDS);
    }

    private void cancelTestLocked(boolean sendClose) {
        TestSession session = activeTest;
        if (session == null) {
            if (!"SNOOZE".equals(testState) && !"DISMISS".equals(testState)) testState = "IDLE";
            return;
        }
        if (sendClose && !session.closed) {
            sender.close(session.run, session.reminder, session.device);
        }
        finishTestLocked("CLOSED");
    }

    private void finishTestLocked(String terminalState) {
        TestSession session = activeTest;
        if (session == null) return;
        if (session.timeout != null) session.timeout.cancel(false);
        session.closed = true;
        activeTest = null;
        if (!"SNOOZE".equals(testState) && !"DISMISS".equals(testState)) {
            testState = terminalState;
        }
        ProbeLog.info("HEALTH_TEST_FINISHED result=" + testState);
    }
}
