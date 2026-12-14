package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import io.github.watchlink.BuildConfig;
import java.io.BufferedInputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeNotNull;

public class MyDevicesObserverRecoveryTest {
    static class Manager {
        public final ConcurrentHashMap<String, Object> agents = new ConcurrentHashMap<>();
        public final ConcurrentHashMap<String, Object> observers = new ConcurrentHashMap<>();
        public final ConcurrentHashMap<String, Object> latches = new ConcurrentHashMap<>();
    }

    @Test public void onlyExactVirtualProviderAndPathAreHandled() {
        String uri = "content://watchlink.virtual.devices/device_info_table_new";
        assertTrue(MyDevicesBridge.isVirtualUri(uri));
        assertFalse(MyDevicesBridge.isVirtualUri("content://other.app/" + uri));
        assertFalse(MyDevicesBridge.isVirtualUri(uri + "/other"));
        assertFalse(MyDevicesBridge.isVirtualUri(null));
    }

    @Test public void onlyOurRegisteredObserverCanBeRecovered() throws Exception {
        assertThrows(NoSuchFieldException.class,
                () -> MyDevicesObserverRecovery.findObserver(new Object(), Runnable.class));
        var manager = new Manager();
        Runnable current = () -> {};
        manager.observers.put("other.app", (Runnable) () -> {});
        manager.latches.put(BuildConfig.APPLICATION_ID, new Object());
        assertNull(MyDevicesObserverRecovery.findObserver(manager, Runnable.class));
        manager.observers.put(BuildConfig.APPLICATION_ID, current);
        assertSame(current, MyDevicesObserverRecovery.findObserver(manager, Runnable.class));
        manager.agents.put(BuildConfig.APPLICATION_ID, (Runnable) () -> {});
        assertThrows(NoSuchFieldException.class,
                () -> MyDevicesObserverRecovery.findObserver(manager, Runnable.class));
    }

    @Test public void coldStartAndRemovedObserversCannotBeRestored() {
        var cold = new MyDevicesBridge.ObserverSlot(false);
        assertFalse(cold.pending());
        assertFalse(cold.restore(new Object()));
        var hot = new MyDevicesBridge.ObserverSlot(true);
        assertTrue(hot.pending());
        assertFalse(hot.restore(null));
        assertTrue(hot.pending());
        hot.remove();
        assertFalse(hot.restore(new Object()));
        assertNull(hot.current());
    }

    @Test public void liveRegistrationBeatsStaleRecoveryAndDuplicateDoesNotResetState() {
        var hot = new MyDevicesBridge.ObserverSlot(true);
        Object old = new Object(), replacement = new Object();
        assertTrue(hot.restore(old));
        var initial = hot.current();
        initial.announcedId = "watchlink_watch_123";
        assertNull(hot.register(old));
        assertSame(initial, hot.current());
        assertEquals("watchlink_watch_123", hot.current().announcedId);
        var next = hot.register(replacement);
        assertFalse(hot.restore(old));
        assertSame(next, hot.current());
        assertSame(replacement, next.receiver);
        assertNull(next.announcedId);
        hot.remove();
        assertNull(hot.current());
        assertFalse(hot.restore(replacement));
        assertNotNull(hot.register(old));
    }

    public static class CardEvents {
        final java.util.List<String> events = new java.util.ArrayList<>();
        boolean failRemove;
        public void add(String id) { events.add("add " + id); }
        public void update(String id) { events.add("update " + id); }
        public void remove(String id, boolean permanent, String pkg) {
            assertFalse(permanent);
            assertEquals(BuildConfig.APPLICATION_ID, pkg);
            if (failRemove) throw new IllegalStateException();
            events.add("remove " + id);
        }
    }

    @Test public void switchingWatchRetiresOldIdBeforeAddAndKeepsFailedRemovalRetryable() throws Exception {
        var events = new CardEvents();
        var slot = new MyDevicesBridge.ObserverSlot(false);
        var binding = slot.register(events);
        var add = CardEvents.class.getMethod("add", String.class);
        var update = CardEvents.class.getMethod("update", String.class);
        var remove = CardEvents.class.getMethod("remove", String.class, boolean.class, String.class);
        java.util.function.BooleanSupplier current = () -> slot.current() == binding;
        binding.publish("A", add, update, remove, current);
        binding.publish("A", add, update, remove, current);
        events.failRemove = true;
        assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> binding.publish("B", add, update, remove, current));
        assertEquals("A", binding.announcedId);
        events.failRemove = false;
        binding.publish("B", add, update, remove, current);
        binding.publish(null, add, update, remove, current);
        slot.remove();
        binding.publish("C", add, update, remove, current);
        assertNull(binding.announcedId);
        assertEquals(java.util.List.of("add A", "update A", "remove A", "add B", "remove B"), events.events);
    }

    private static final String CORE = "Lcom/heytap/mydevices/core/";
    private static final String PORTS = "Lcom/oplus/mydevices/domain/ports/";
    private static final String STRING = "Ljava/lang/String;";
    private static final String DEVICE = PORTS + "device/IDevice;";
    private static final String OBSERVER = PORTS + "scanner/IDeviceAppObserver;";
    private static final String SCANNER = CORE + "device/DeviceAppScannerImpl;";
    private final Map<String, ClassDef> types = new HashMap<>();

    private void loadApk() throws Exception {
        String apk = System.getenv("WATCHLINK_MYDEVICES_APK");
        assumeNotNull(apk);
        try (ZipFile zip = new ZipFile(apk);
             var input = new BufferedInputStream(zip.getInputStream(zip.getEntry("classes.dex")))) {
            for (var cls : DexBackedDexFile.fromInputStream(null, input).getClasses()) types.put(cls.getType(), cls);
        }
    }

    @Test public void myDevices172530DispatchesCardEventsThroughASeparateProviderCall() throws Exception {
        loadApk();
        String info = "Lcom/oplus/mydevices/domain/entities/device/DeviceInfo;";
        String service = CORE + "connect/AppDeviceService;";
        String gate = "isCardShouldDispatchShowEvent()Z";
        assertTrue(types.get(info).getInterfaces().contains(DEVICE));
        assertTrue(types.get("Laa/Pf;").getInterfaces().contains(PORTS + "cards/ICardsProxyManager;"));
        assertTrue(refs(info, gate).contains(info + "->isConnected()Z"));
        assertTrue(refs("Laa/Pf;", "refreshCard(" + STRING + ")V").contains("Laa/Pf;->d(ILjava/util/List;)V"));
        Set<String> events = refs("Laa/Pf;", "d(ILjava/util/List;)V");
        assertTrue(events.contains(DEVICE + "->" + gate));
        assertTrue(events.contains(service + "->notifyEvent(I)V"));
        assertTrue(refs(service, "notifyEvent(I)V").containsAll(Set.of("card_show", "card_hide")));
        assertTrue(refs(CORE + "connect/AppDeviceService$notifyEvent$1;", "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;")
                .stream().anyMatch(ref -> ref.startsWith(service + "->d(")));
        assertTrue(refs(service, "h(" + STRING + "Landroid/os/Bundle;Laa/Rj;)Ljava/lang/Object;")
                .contains("Landroid/content/ContentResolver;->acquireUnstableContentProviderClient(Landroid/net/Uri;)Landroid/content/ContentProviderClient;"));
    }

    @Test public void scannerBuildsTheVirtualUriFromTheConfiguredAuthorityAndPath() throws Exception {
        loadApk();
        String config = "Lcom/oplus/mydevices/domain/entities/config/DeviceAppConfig;";
        String uri = "Landroid/net/Uri;";
        String builder = "Landroid/net/Uri$Builder;";
        String make = "a(" + STRING + STRING + ")" + uri;
        Set<String> assembly = Set.of(config + "->getAuthority()" + STRING,
                config + "->getPath()" + STRING, "Laa/bi;->" + make);
        assertTrue(refs(SCANNER, "q()V").containsAll(assembly));
        var one = refs(SCANNER, "k(" + config + STRING + ")Lcom/oplus/mydevices/domain/entities/device/DeviceInfo;");
        assertTrue(one.containsAll(assembly));
        assertTrue(one.contains("Laa/bn;->queryDeviceById(" + STRING + STRING + ")" + STRING));
        assertTrue(refs("Laa/bi;", make, true).containsAll(Set.of("content://", uri + "->buildUpon()" + builder,
                builder + "->appendPath(" + STRING + ")" + builder, builder + "->build()" + uri)));
    }

    @Test public void myDevices172530RetainsObserverByPackageAndSupportsTargetedRescan() throws Exception {
        loadApk();
        String factory = descriptor(MyDevicesObserverRecovery.FACTORY);
        String config = CORE + "config/ConfigurationManager;";
        String manager = CORE + "agent/AppAgentManager;";
        String devices = CORE + "device/DevicesManager;";
        String scan = "scanDeviceApp(" + STRING + "Z)V";
        requireField(factory, factory, true);
        requireField(config, descriptor(MyDevicesObserverRecovery.AGENT), false);
        assertTrue(types.get(config).getInterfaces().contains(descriptor(MyDevicesObserverRecovery.CONFIG)));
        assertTrue(types.get(manager).getInterfaces().contains(descriptor(MyDevicesObserverRecovery.AGENT)));
        assertTrue(types.get(devices).getInterfaces().contains(descriptor(MyDevicesObserverRecovery.DEVICES)));
        refs(factory, "d()" + descriptor(MyDevicesObserverRecovery.CONFIG));
        refs(factory, "f()" + descriptor(MyDevicesObserverRecovery.DEVICES));
        String map = manager + "->c:Ljava/util/concurrent/ConcurrentHashMap;";
        assertTrue(refs(manager, "addDeviceObserver(" + STRING + OBSERVER + ")V").contains(map));
        assertTrue(refs(manager, "removeDeviceObserver(" + STRING + ")V").contains(map));
        assertTrue(refs(manager, "getDeviceAppObserver(" + STRING + ")" + OBSERVER).contains(map));
        assertTrue(refs(devices, scan).contains(CORE + "device/DevicesManager$scanDeviceApp$1;"));
        String obtain = "v(" + STRING + ")" + PORTS + "scanner/IDeviceAppScanner;";
        assertTrue(refs(CORE + "device/DevicesManager$scanDeviceApp$1;", "invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;")
                .containsAll(Set.of(devices + "->" + obtain, PORTS + "plugin/IScanPolicy;->startScan()V")));
        String register = "registerObserver(" + PORTS + "scanner/IDeviceObserver;" + PORTS + "scanner/IScanResult;)V";
        assertTrue(refs(devices, obtain).contains(SCANNER + "->" + register));
        assertTrue(refs(SCANNER, register).contains(descriptor(MyDevicesObserverRecovery.AGENT)
                + "->addDeviceObserver(" + STRING + OBSERVER + ")V"));
        assertTrue(refs(SCANNER, "startScan()V").contains(SCANNER + "->queryProviders()V"));
    }

    private static String descriptor(String name) { return "L" + name.replace('.', '/') + ";"; }

    private void requireField(String owner, String type, boolean isStatic) {
        int count = 0;
        for (var field : types.get(owner).getFields()) {
            int flags = field.getAccessFlags();
            if (field.getType().equals(type) && AccessFlags.STATIC.isSet(flags) == isStatic
                    && AccessFlags.FINAL.isSet(flags) && AccessFlags.PUBLIC.isSet(flags)) count++;
        }
        assertEquals(owner, 1, count);
    }

    private Set<String> refs(String owner, String signature) {
        return refs(owner, signature, false);
    }

    private Set<String> refs(String owner, String signature, boolean isStatic) {
        String target = owner + "->" + signature;
        for (var method : types.get(owner).getMethods()) {
            if (!method.toString().equals(target)) continue;
            assertEquals(target, isStatic, AccessFlags.STATIC.isSet(method.getAccessFlags()));
            assertNotNull(target, method.getImplementation());
            Set<String> found = new HashSet<>();
            for (var instruction : method.getImplementation().getInstructions()) {
                if (instruction instanceof ReferenceInstruction ref) found.add(ref.getReference().toString());
            }
            return found;
        }
        throw new AssertionError(target);
    }
}
