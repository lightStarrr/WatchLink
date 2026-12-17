package io.github.watchlink.xposed;

import android.content.SharedPreferences;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableField;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction22c;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class ClockSymbolResolverTest {
    @Test public void symbolsRoundTripThroughApkSymbolCacheAndInvalidateOnChange() {
        ClockSymbolResolver.Symbols scanned = new ClockSymbolResolver.Symbols(
                "com.oplus.alarmclock.alarmclock.g2",
                "com.oplus.alarmclock.alarmclock.r0",
                "p", "i", "t", "s", "m", "e", "B", "y",
                "g", "R", "notifyUriDirect", "k",
                "D", "I", true, "DEX_SCAN");
        ApkSymbolCache cache = new ApkSymbolCache(new MemoryPrefs());
        cache.write("clock-v2|/apk:100:200", scanned.toMap());

        ClockSymbolResolver.Symbols cached = ClockSymbolResolver.Symbols.fromCache(cache.read("clock-v2|/apk:100:200"));
        assertNotNull(cached);
        assertEquals("CACHE", cached.source());
        assertEquals("com.oplus.alarmclock.alarmclock.g2", cached.occurrenceClass());
        assertEquals("com.oplus.alarmclock.alarmclock.r0", cached.alarmModelClass());
        assertEquals("D", cached.dismissMethod());
        assertEquals("I", cached.snoozeMethod());
        assertTrue(cached.actionContractVerified());

        // Fingerprint mismatch must invalidate cache automatically.
        assertTrue(cache.read("clock-v2|/apk:101:200").isEmpty());
        assertNull(ClockSymbolResolver.Symbols.fromCache(cache.read("clock-v2|/apk:101:200")));
    }

    @Test public void scansRealPulledClockApkWhenAvailableLocally() {
        File clockApk = new File("/tmp/watchlink-apks/clock.apk");
        assumeTrue("Clock 17.6.100 fixture", clockApk.isFile());
        ApkSymbolCache cache = new ApkSymbolCache(new MemoryPrefs());

        ClockSymbolResolver.Symbols first = ClockSymbolResolver.resolve(cache, clockApk.getAbsolutePath());
        assertNotNull(first);
        assertEquals("DEX_SCAN", first.source());
        assertEquals("com.oplus.alarmclock.alarmclock.g2", first.occurrenceClass());
        assertEquals("com.oplus.alarmclock.alarmclock.r0", first.alarmModelClass());
        assertEquals("p", first.scheduleGetter());
        assertEquals("i", first.parentGetter());
        assertEquals("t", first.timeGetter());
        assertEquals("s", first.snoozesGetter());
        assertEquals("m", first.stateGetter());
        assertEquals("e", first.modelGetter());
        assertEquals("B", first.canSnoozeMethod());
        assertEquals("y", first.uuidGetter());
        assertEquals("g", first.serviceInstanceField());
        assertEquals("R", first.serviceAcceptMethod());
        assertEquals("notifyUriDirect", first.providerNotifyMethod());
        assertEquals("k", first.applicationGetter());
        assertEquals("D", first.dismissMethod());
        assertEquals("I", first.snoozeMethod());
        assertTrue(first.actionContractVerified());

        // Second resolve on same APK hits cache without re-scanning DEX.
        ClockSymbolResolver.Symbols second = ClockSymbolResolver.resolve(cache, clockApk.getAbsolutePath());
        assertNotNull(second);
        assertEquals("CACHE", second.source());
        assertEquals(first.dismissMethod(), second.dismissMethod());
        assertEquals(first.snoozeMethod(), second.snoozeMethod());
    }

    @Test public void resolvesInlinedMembersFromOnePlusClock178AndCachesTheirKind() {
        File apk = Clock178RingPathTest.clockApk();
        ApkSymbolCache cache = new ApkSymbolCache(new MemoryPrefs());
        var symbols = ClockSymbolResolver.resolve(cache, apk.getAbsolutePath());
        assertNotNull(symbols);
        assertEquals("DEX_SCAN", symbols.source());
        assertEquals("r7", symbols.occurrenceClass());
        assertEquals("h3", symbols.alarmModelClass());
        assertEquals("field:c", symbols.scheduleGetter());
        assertEquals("field:p", symbols.parentGetter());
        assertEquals("field:j", symbols.timeGetter());
        assertEquals("field:n", symbols.snoozesGetter());
        assertEquals("field:o", symbols.stateGetter());
        assertEquals("field:q", symbols.modelGetter());
        assertEquals("field:C", symbols.uuidGetter());
        assertEquals("f", symbols.canSnoozeMethod());
        assertEquals("g", symbols.serviceInstanceField());
        assertEquals("k", symbols.serviceAcceptMethod());
        assertEquals("notifyUriDirect", symbols.providerNotifyMethod());
        assertEquals("field:d", symbols.applicationGetter());
        assertEquals("q", symbols.dismissMethod());
        assertEquals("u", symbols.snoozeMethod());
        assertTrue(symbols.actionContractVerified());
        var cached = ClockSymbolResolver.resolve(cache, apk.getAbsolutePath());
        assertEquals("CACHE", cached.source());
        assertEquals(symbols.toMap(), cached.toMap());
    }

    @Test public void rescansClock17910AfterUpgradingFromForwardOnlyCache() {
        String[] sources = {Clock178RingPathTest.clock179Apk().getAbsolutePath()};
        var expected = new ClockSymbolResolver.Symbols("t7", "i3", "field:c", "field:p", "field:j",
                "field:n", "field:o", "field:q", "f", "field:C", "g", "k", "notifyUriDirect", "field:d",
                "q", "u", true, "DEX_SCAN");
        var oldSymbols = expected.toMap();
        oldSymbols.put("dismissMethod", "");
        oldSymbols.put("snoozeMethod", "");
        oldSymbols.put("actionContractVerified", "false");
        var cache = new ApkSymbolCache(new MemoryPrefs());
        cache.write(ApkSymbolCache.fingerprint("clock-v4", sources), oldSymbols);

        assertEquals(expected, ClockSymbolResolver.resolve(cache, sources));
        var cached = ClockSymbolResolver.resolve(cache, sources);
        assertEquals("CACHE", cached.source());
        assertEquals(expected.toMap(), cached.toMap());
    }

    @Test public void inlinedReaderRequiresADeclaredPublicInstanceFieldWithTheExactType() {
        var schedule = new ImmutableField("LOccurrence;", "a", "J", 1, null, List.of(), Set.of());
        var privateField = new ImmutableField("LOccurrence;", "b", "J", 2, null, List.of(), Set.of());
        var staticField = new ImmutableField("LOccurrence;", "c", "J", 9, null, List.of(), Set.of());
        var foreign = new ImmutableField("LModel;", "a", "J", 1, null, List.of(), Set.of());
        var type = new ImmutableClassDef("LOccurrence;", 1, "Ljava/lang/Object;", List.of(), null,
                List.of(), List.of(schedule, privateField, staticField), List.of());
        assertEquals("field:a", ClockSymbolResolver.findReader(type, schedule, "J"));
        assertNull(ClockSymbolResolver.findReader(type, schedule, "I"));
        assertNull(ClockSymbolResolver.findReader(type, privateField, "J"));
        assertNull(ClockSymbolResolver.findReader(type, staticField, "J"));
        assertNull(ClockSymbolResolver.findReader(type, foreign, "J"));
    }

    @Test public void prefersALegacyGetterOnlyWhenItReturnsTheLoadedField() {
        var schedule = new ImmutableField("LOccurrence;", "c", "J", 1, null, List.of(), Set.of());
        for (int returned : new int[]{0, 2}) {
            var body = new ImmutableMethodImplementation(5, List.of(
                    new ImmutableInstruction22c(Opcode.IGET_WIDE, 0, 4, schedule),
                    new ImmutableInstruction11x(Opcode.RETURN_WIDE, returned)), List.of(), List.of());
            var getter = new ImmutableMethod("LOccurrence;", "p", List.of(), "J", 1, Set.of(), Set.of(), body);
            var type = new ImmutableClassDef("LOccurrence;", 1, "Ljava/lang/Object;", List.of(), null,
                    List.of(), List.of(schedule), List.of(getter));
            assertEquals(returned == 0 ? "p" : "field:c", ClockSymbolResolver.findReader(type, schedule, "J"));
        }
    }

    static final class MemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) {
            return data.get(key) instanceof String s ? s : defValue;
        }
        @Override public Set<String> getStringSet(String key, Set<String> defValues) { return defValues; }
        @Override public int getInt(String key, int defValue) { return defValue; }
        @Override public long getLong(String key, long defValue) { return defValue; }
        @Override public float getFloat(String key, float defValue) { return defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { return defValue; }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private boolean cleared;
                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { return this; }
                @Override public Editor putInt(String k, int v) { return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { return this; }
                @Override public Editor putBoolean(String k, boolean v) { return this; }
                @Override public Editor remove(String k) { staged.put(k, null); return this; }
                @Override public Editor clear() { cleared = true; staged.clear(); return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (cleared) data.clear();
                    staged.forEach((key, value) -> {
                        if (value == null) data.remove(key);
                        else data.put(key, value);
                    });
                }
            };
        }
    }
}
