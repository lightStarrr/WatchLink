package io.github.watchlink.xposed;

import io.github.watchlink.healthsync.UnstagedNap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.Assume;
import static org.junit.Assert.*;

public class OHealthNapSymbolsTest {
    private static final Map<String, String> EXPECTED = Map.of("callback", "j60.k0#m", "start", "f60.n#b",
            "end", "f60.n#a", "visible", "j60.t0#y", "style", "j60.t0#n");

    @Test public void verifiesObfuscatedNativeContractFromRealApkAndReplacesStaleCache() {
        String apk = System.getenv("WATCHLINK_OHEALTH_APK");
        Assume.assumeNotNull(apk);
        var cache = new ApkSymbolCache(new ClockSymbolResolverTest.MemoryPrefs());
        String[] sources = {apk};
        var stale = new HashMap<>(EXPECTED);
        stale.put("end", "f60.n#b");
        cache.write(ApkSymbolCache.fingerprint("nap-v2", sources), stale);
        assertEquals(EXPECTED, OHealthNapSymbols.resolve(cache, sources));
        assertEquals(EXPECTED, cache.read(ApkSymbolCache.fingerprint("nap-v2", sources)));
        assertEquals(EXPECTED, OHealthNapSymbols.resolve(cache, sources));
    }

    @Test public void missingHostAndMismatchedOwnersFailClosed() {
        assertTrue(OHealthNapSymbols.scan("/missing.apk").isEmpty());
        var invalid = new HashMap<>(EXPECTED);
        invalid.put("start", "some.other.Type#b");
        assertFalse(OHealthNapSymbols.valid(invalid));
        invalid.putAll(EXPECTED);
        invalid.put("style", "another.Type#n");
        assertFalse(OHealthNapSymbols.valid(invalid));
        invalid.putAll(EXPECTED);
        invalid.put("visible", "broken");
        assertFalse(OHealthNapSymbols.valid(invalid));
    }

    @Test public void delegatedHostMustStillResolveToTheExactDefiningClass() throws Exception {
        ClassLoader defining = Day.class.getClassLoader();
        ClassLoader wrapper = new ClassLoader(defining) {};
        String name = Day.class.getName();
        assertSame(Day.class, OHealthNapSymbols.hostType(name, defining, defining));
        assertSame(Day.class, OHealthNapSymbols.hostType(name, wrapper, defining));
        assertThrows(ClassNotFoundException.class, () -> OHealthNapSymbols.hostType(name, wrapper, wrapper));
        assertThrows(ClassNotFoundException.class,
                () -> OHealthNapSymbols.hostType(String.class.getName(), wrapper, defining));
    }

    public record Row(long start, long end) {}
    public static final class Day {
        public List<Row> getSleepFrgBeanList() { return List.of(new Row(60_000, 120_000)); }
        public List<Row> getSleepFrgBeanList2() { return List.of(new Row(150_000, 210_000)); }
    }

    private OHealthNapIntervals intervals(boolean shown, Object day) throws Exception {
        return OHealthNapIntervals.read(shown, day, Row.class.getMethod("start"), Row.class.getMethod("end"));
    }

    @Test public void visibleCardUsesTheRenderedListAndDoesNotDuplicateOrMutateIt() throws Exception {
        var first = new UnstagedNap(60_000, 120_000, 1);
        var overlap = new UnstagedNap(120_000, 180_000, 1);
        var adjacent = new UnstagedNap(210_000, 270_000, 1);
        assertEquals(List.of(first, adjacent), intervals(true, new Day()).missing(List.of(first, overlap, adjacent, first)));
        Object normal = new Object() {
            public List<Row> getSleepFrgBeanList() { return List.of(new Row(60_000, 120_000)); }
            public List<Row> getSleepFrgBeanList2() { return List.of(); }
        };
        assertEquals(List.of(overlap, adjacent), intervals(true, normal).missing(List.of(first, overlap, adjacent)));
    }

    @Test public void hiddenCardNeverConsultsStaleRowsFromAnotherDay() throws Exception {
        var only = new UnstagedNap(60_000, 120_000, 1);
        assertEquals(List.of(only), intervals(false, null).missing(List.of(only, only)));
    }
}
