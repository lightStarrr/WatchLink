package io.github.watchlink.healthsync;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import org.junit.Test;
import static org.junit.Assert.*;

public class SyncBindingTest {
    @Test public void accountChangesAreTerminalAcrossOldAndNewHosts() {
        for (String code : java.util.List.of("HUAWEI_ACCOUNT_CHANGED", "SOURCE_ACCOUNT_CHANGED",
                "OPPO_ACCOUNT_CHANGED", "SYNC_ACCOUNT_CHANGED")) {
            assertTrue(SyncBinding.accountChanged(code));
            assertTrue(SyncBinding.accountChanged(HealthSyncTransport.sourceError(code)));
        }
        assertEquals("SOURCE_ACCOUNT_CHANGED", HealthSyncTransport.sourceError("HUAWEI_ACCOUNT_CHANGED"));
        assertEquals("SOURCE_READ_FAILED", HealthSyncTransport.sourceError("invalid host error"));
        assertFalse(SyncBinding.accountChanged("SOURCE_READ_FAILED"));
    }

    @Test public void onlyNewOptInAllowsAccountOrSourceChange() {
        var values = new HashMap<String,String>();
        var loader = getClass().getClassLoader();
        var editor = Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.Editor.class},
                (p,m,a) -> {
                    if (m.getName().equals("putString")) { values.put((String)a[0], (String)a[1]); return p; }
                    if (m.getName().equals("commit")) return true;
                    throw new AssertionError(m);
                });
        var prefs = (SharedPreferences) Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.class},
                (p,m,a) -> m.getName().equals("edit") ? editor : values.getOrDefault(a[0], (String)a[1]));
        String a = "a".repeat(64), b = "b".repeat(64), c = "c".repeat(64);
        SyncBinding.check(prefs, "first", a, b);
        SyncBinding.check(prefs, "first", a, b);
        assertThrows(IllegalStateException.class, () -> SyncBinding.check(prefs, "first", c, b));
        assertThrows(IllegalStateException.class, () -> SyncBinding.check(prefs, "first", a, c));
        assertThrows(IllegalStateException.class, () -> SyncBinding.check(prefs, "", a, b));
        SyncBinding.check(prefs, "second", c, b);
        assertThrows(IllegalStateException.class, () -> SyncBinding.check(prefs, "second", a, b));
    }
}
