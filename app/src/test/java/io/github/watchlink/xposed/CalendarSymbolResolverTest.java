package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import java.io.BufferedInputStream;
import java.io.File;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipFile;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class CalendarSymbolResolverTest {
    private static final String PULLED_CALENDAR_APK = "/tmp/watchlink-apks/calendar.apk";

    @Test public void cacheRoundTripPreservesResolvedContractAndRejectsIncompleteEntries() {
        CalendarSymbolResolver.Symbols original = new CalendarSymbolResolver.Symbols(
                "t", "m9.k", "t", "w", "v", "m9.c", "l", "k", "m9.k$c", "m9.d",
                "c", "b", "S", "z", "m9.o", "w", "x", "R", "t", true, "DEX_SCAN", null);
        Map<String, String> encoded = original.toMap();
        CalendarSymbolResolver.Symbols restored = CalendarSymbolResolver.Symbols.fromCache(encoded);
        assertNotNull(restored);
        assertEquals("CACHE", restored.source());
        assertTrue(restored.actionContractVerified());
        assertEquals("m9.k", restored.controllerClass());
        assertEquals("S", restored.lockScreenDismissMethod());
        assertEquals("z", restored.lockScreenSnoozeMethod());
        assertEquals("R", restored.topWindowDismissMethod());
        assertEquals("t", restored.topWindowSnoozeMethod());

        encoded.put("lockScreenDismissMethod", "");
        CalendarSymbolResolver.Symbols degraded = CalendarSymbolResolver.Symbols.fromCache(encoded);
        assertNotNull(degraded);
        assertFalse(degraded.actionContractVerified());
        assertEquals("", degraded.lockScreenDismissMethod());

        encoded.remove("controllerClass");
        assertNull(CalendarSymbolResolver.Symbols.fromCache(encoded));
    }

    private static CalendarSymbolResolver.Symbols inlined1790() {
        return new CalendarSymbolResolver.Symbols("", "vu2", "onStartCommand", "f", "",
                "ju2", "getTitle", "getTargetId", "", "ku2", "c", "b", "k", "f",
                "pm6", "u", "v", "i", "a", true, "DEX_SCAN",
                new CalendarSymbolResolver.ServiceBinding("b", "f", "pu2", "b"));
    }

    @Test public void inlinedCacheRequiresPostedRecordAndFailsClosedForIncompleteActions() {
        var encoded = inlined1790().toMap();
        var cached = CalendarSymbolResolver.Symbols.fromCache(encoded);
        assertNotNull(cached);
        assertEquals("CACHE", cached.source());
        assertEquals(encoded, cached.toMap());
        encoded.remove("topWindowSnoozeMethod");
        assertFalse(CalendarSymbolResolver.Symbols.fromCache(encoded).actionContractVerified());
        encoded.remove("recordInfo");
        assertNull(CalendarSymbolResolver.Symbols.fromCache(encoded));
    }

    @Test public void inlinedLockMustStopWithFalseInTheActualArgumentRegister() {
        var stop = new ImmutableMethodReference("LController;", "stop", List.of("Z"), "V");
        var call = new ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 2, 0, 0, 0, 0, stop);
        assertTrue(CalendarSymbolResolver.passesFalse(new ImmutableInstruction11n(Opcode.CONST_4, 2, 0), call));
        assertFalse(CalendarSymbolResolver.passesFalse(new ImmutableInstruction11n(Opcode.CONST_4, 2, 1), call));
        assertFalse(CalendarSymbolResolver.passesFalse(new ImmutableInstruction11n(Opcode.CONST_4, 1, 0), call));
    }

    @Test public void resolvesColorOsCalendar17630Or1790StructurallyFromUnobfuscatedAnchors() {
        File apk = calendarApk();

        CalendarSymbolResolver.Symbols resolved = CalendarSymbolResolver.scanApk(apk.getAbsolutePath());
        assertNotNull(resolved);
        assertEquals("DEX_SCAN", resolved.source());
        if (resolved.service() != null) {
            assertEquals(inlined1790(), resolved);
            return;
        }
        assertEquals("t", resolved.applicationGetter());
        assertEquals("m9.k", resolved.controllerClass());
        assertEquals("t", resolved.showUiMethod());
        assertEquals("w", resolved.stopRingMethod());
        assertEquals("v", resolved.stopRingNoArgMethod());
        assertEquals("m9.c", resolved.dataBeanClass());
        assertEquals("l", resolved.titleGetter());
        assertEquals("k", resolved.targetIdGetter());
        assertEquals("m9.k$c", resolved.fluidCheckInterface());
        assertEquals("m9.d", resolved.listenerInterface());
        assertEquals("c", resolved.listenerDismissMethod());
        assertEquals("b", resolved.listenerSnoozeMethod());
        assertEquals("S", resolved.lockScreenDismissMethod());
        assertEquals("z", resolved.lockScreenSnoozeMethod());
        assertEquals("m9.o", resolved.topWindowClass());
        assertEquals("w", resolved.topWindowInstanceField());
        assertEquals("x", resolved.topWindowShowingField());
        assertEquals("R", resolved.topWindowDismissMethod());
        assertEquals("t", resolved.topWindowSnoozeMethod());
        assertTrue(resolved.actionContractVerified());
    }

    private static File calendarApk() {
        File apk = new File(System.getenv().getOrDefault("WATCHLINK_CALENDAR_APK", PULLED_CALENDAR_APK));
        assumeTrue("Calendar APK missing at " + apk, apk.isFile());
        return apk;
    }

    @Test public void calendarCardsExposeTheNativeOccurrenceUsedForSnooze() throws Exception {
        String fluid = "Lcom/android/calendar/seedling/notificationfluidcard/";
        String info = "Lcom/android/calendar/alerts/INotificationInfo;";
        String seed = "Lcom/oplus/pantanal/seedling/bean/SeedlingCard;";
        String model = fluid + "entity/FluidSeedingModel;";
        String proxy = fluid + "card/FluidSeedingCardProxy;";
        String delegate = proxy + "->$$delegate_0:" + fluid + "card/IFluidSeedingCard;";
        Set<String> owners = Set.of(fluid + "card/ForceReminderCard;", model, info, proxy);
        Set<String> proxyDelegation = new HashSet<>();
        Set<String> references = new HashSet<>();
        Set<String> methods = new HashSet<>();
        try (ZipFile zip = new ZipFile(calendarApk())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
                try (var input = new BufferedInputStream(zip.getInputStream(entry))) {
                    for (ClassDef type : DexBackedDexFile.fromInputStream(null, input).getClasses()) {
                        String owner = type.getType();
                        if (!owners.contains(owner)) continue;
                        for (var method : type.getMethods()) {
                            methods.add(method.toString());
                            if (owner.equals(proxy) && method.getImplementation() != null) {
                                for (var instruction : method.getImplementation().getInstructions()) {
                                    if (instruction.getOpcode() == Opcode.IGET_OBJECT
                                            && instruction instanceof ReferenceInstruction ref
                                            && delegate.equals(ref.getReference().toString()))
                                        proxyDelegation.add(method.getName());
                                }
                            }
                            if (!owner.equals(fluid + "card/ForceReminderCard;")
                                    || !method.getName().equals("laterReminder")) continue;
                            for (var instruction : method.getImplementation().getInstructions()) {
                                if (instruction instanceof ReferenceInstruction ref
                                        && ref.getReference() instanceof MethodReference call)
                                    references.add(call.toString());
                            }
                        }
                    }
                }
            }
        }
        assertTrue(references.contains(fluid + "card/AbsFluidSeedingCard;->getNowCard()" + seed));
        assertTrue(references.contains(seed + "->getServiceInstanceId()Ljava/lang/String;"));
        assertTrue(references.contains(fluid + "FluidSeedingManager;->getFluidSeedingModel(Ljava/lang/String;)" + model));
        assertTrue(methods.contains(model + "->toNotificationInfo()" + info));
        assertTrue(methods.contains(info + "->getTargetId()J"));
        assertTrue(methods.contains(info + "->getAlarmTime()J"));
        if (CalendarSymbolResolver.scanApk(calendarApk().getAbsolutePath()).service() != null) {
            assertTrue(proxyDelegation.containsAll(Set.of("laterReminder", "closeFluidCard", "isForceAlter")));
            assertTrue(methods.contains(info + "->getTitle()Ljava/lang/String;"));
            assertTrue(methods.contains(info + "->isForceAlert()Z"));
        }
    }
}
