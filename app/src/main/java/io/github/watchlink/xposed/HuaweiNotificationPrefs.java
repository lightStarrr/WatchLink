package io.github.watchlink.xposed;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

import java.lang.reflect.Method;

/** Health 17.0.11.300, PhoneService worker only. Writes local watch preferences without changing phone-wide notification permission. */
final class HuaweiNotificationPrefs {
    private static final String DATA = "com.huawei.ui.device.activity.notification.data.";
    private final Context app;
    private final ClassLoader loader;

    HuaweiNotificationPrefs(Context app, ClassLoader loader) {
        this.app = app;
        this.loader = loader;
    }

    synchronized Bundle handle(String op, String pkg, boolean expected, boolean value) throws Exception {
        Bundle result = new Bundle();
        result.putBoolean("ok", false);
        result.putBoolean("enabled", false);
        result.putBoolean("permission", false);
        try {
            return dispatch(result, op, pkg, expected, value);
        } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
            return error(result, "host_api_unavailable");
        }
    }

    private Bundle dispatch(Bundle result, String op, String pkg, boolean expected, boolean value) throws Exception {
        if (Build.VERSION.SDK_INT < 27 || !"com.huawei.health".equals(app.getPackageName())
                || !"17.0.11.300".equals(app.getPackageManager()
                        .getPackageInfo(app.getPackageName(), 0).versionName)) {
            return error(result, "unsupported_host");
        }
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        if (manager == null) return error(result, "permission_unavailable");
        ComponentName listener = new ComponentName(app, HealthNotificationRecovery.LISTENER);
        boolean granted = manager.isNotificationListenerAccessGranted(listener);
        result.putBoolean("permission", granted);
        Boolean current = readLocal();
        if (current != null) result.putBoolean("enabled", current);

        // sjc.getAppSwitch(List, callback) is empty; the repository enumerates installed apps.
        if ("apps".equals(op)) {
            if(!granted)return error(result,"permission_required");
            var pm=app.getPackageManager();
            var candidates=pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0);
            var map=new java.util.TreeMap<String,Boolean>();
            Method factory=loader.loadClass("ndl").getMethod("b"); Object store=factory.invoke(null);
            Method get=factory.getReturnType().getMethod("getSwitchSettingFromLocal",String.class,int.class);
            if(candidates.size()>1500)return error(result,"local_app_list_unavailable");
            for(var entry:candidates){
                String id=entry.activityInfo.packageName;
                if(map.containsKey(id))continue;
                Object v=get.invoke(store,id,10001);
                if("1".equals(v)||"0".equals(v))map.put(id,"1".equals(v));
            }
            if(map.isEmpty()||!manager.isNotificationListenerAccessGranted(listener))return error(result,"local_app_list_unavailable");
            result.putStringArrayList("ids",new java.util.ArrayList<>(map.keySet()));
            boolean[] states=new boolean[map.size()];int i=0;for(boolean v:map.values())states[i++]=v;
            result.putBooleanArray("states",states); result.putBoolean("ok",true);return result;
        }
        if ("appSet".equals(op)) {
            if (!granted) return error(result, "permission_required");
            if (!launchable(pkg)) return error(result, "package_not_allowed");
            Boolean before = readApp(pkg);
            if (before == null) return error(result, "state_changed");
            result.putBoolean("enabled", before);
            if (before != expected) return error(result, "state_changed");
            if (before != value) {
                try {
                    writeAppLocal(pkg, value);
                    syncAppToDevice(pkg, value);
                } catch (Exception | LinkageError failure) {
                    rollbackApp(pkg, before);
                    Boolean restored = readApp(pkg);
                    if (restored != null) result.putBoolean("enabled", restored);
                    return error(result, "sync_unavailable");
                }
            }
            Boolean after = readApp(pkg);
            if (after == null) return error(result, "readback_unavailable");
            result.putBoolean("enabled", after);
            if (after != value) return error(result, "readback_mismatch");
            result.putBoolean("ok", true);
            return result;
        }
        if (current == null) return error(result, "local_switch_unavailable");
        if ("set".equals(op)) {
            if (value && !granted) return error(result, "permission_required");
            if (current != expected) return error(result, "state_changed");
            if (current != value) {
                try {
                    writeMainLocal(value);
                    syncMainToDevice(value);
                } catch (Exception | LinkageError failure) {
                    rollbackMain(current);
                    Boolean restored = readLocal();
                    if (restored != null) result.putBoolean("enabled", restored);
                    return error(result, "sync_unavailable");
                }
            }
            Boolean after = readLocal();
            if (after == null) return error(result, "readback_unavailable");
            result.putBoolean("enabled", after);
            if (!manager.isNotificationListenerAccessGranted(listener)) result.putBoolean("permission", false);
            if (after != value) return error(result, "readback_mismatch");
        } else if (!"read".equals(op)) {
            return error(result, "unsupported_operation");
        }
        result.putBoolean("ok", true);
        return result;
    }

    private Object localStore() throws Exception {
        return loader.loadClass("ndl").getMethod("b").invoke(null);
    }

    private Boolean readLocal() throws Exception {
        // Exactly the local getter used by sjc.getMainSwitch. Missing data isn't OFF.
        Object raw = localStore().getClass().getMethod("getSwitchSettingFromLocal", String.class, int.class)
                .invoke(localStore(), "notificationStatus", 10035);
        if ("1".equals(raw)) return Boolean.TRUE;
        if ("0".equals(raw)) return Boolean.FALSE;
        return null;
    }

    private Boolean readApp(String pkg) throws Exception {
        Object raw = localStore().getClass().getMethod("getSwitchSettingFromLocal", String.class, int.class)
                .invoke(localStore(), pkg, 10001);
        if ("1".equals(raw)) return Boolean.TRUE;
        if ("0".equals(raw)) return Boolean.FALSE;
        return null;
    }

    private void setLocal(String key, String value, int type) throws Exception {
        Object store = localStore();
        store.getClass().getMethod("setSwitchSettingToLocal", String.class, String.class, int.class)
                .invoke(store, key, value, type);
    }

    private boolean launchable(String pkg) {
        if (pkg == null || "com.huawei.health".equals(pkg)) return false;
        try {
            var resolved = app.getPackageManager().queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg), 0);
            return resolved != null && !resolved.isEmpty();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void writeMainLocal(boolean value) throws Exception {
        setLocal("notificationStatus", value ? "1" : "0", 10035);
        loader.loadClass("com.huawei.hwdevice.outofprocess.util.NotificationContentProviderUtil")
                .getMethod("c", int.class, boolean.class).invoke(null, value ? 1 : 0, true);
    }

    private void writeAppLocal(String pkg, boolean value) throws Exception {
        setLocal(pkg, value ? "1" : "0", 10001);
        loader.loadClass("com.huawei.hwdevice.outofprocess.util.NotificationContentProviderUtil")
                .getMethod("b", String.class, int.class).invoke(null, pkg, value ? 1 : 0);
    }

    private Object deviceStore() throws Exception {
        Class<?> storageType = loader.loadClass(DATA + "StorageType");
        Object type = Enum.valueOf(storageType.asSubclass(Enum.class), "DEVICE");
        return loader.loadClass("sio").getMethod("a", storageType).invoke(null, type);
    }

    private void syncMainToDevice(boolean value) throws Exception {
        Object store = deviceStore();
        Class<?> callback = loader.loadClass(DATA + "storage.NotificationCallback");
        store.getClass().getMethod("saveMainSwitch", int.class, callback).invoke(store, value ? 1 : 0, null);
    }

    private void syncAppToDevice(String pkg, boolean value) throws Exception {
        Class<?> itemType = loader.loadClass("mut");
        Object item = itemType.getConstructor().newInstance();
        itemType.getMethod("e", String.class).invoke(item, pkg);
        itemType.getMethod("e", int.class).invoke(item, value ? 1 : 0);
        Object store = deviceStore();
        Class<?> callback = loader.loadClass(DATA + "storage.NotificationCallback");
        store.getClass().getMethod("saveAppSwitch", itemType, callback).invoke(store, item, null);
    }

    private void rollbackMain(boolean value) {
        try {
            writeMainLocal(value);
            syncMainToDevice(value);
        } catch (Exception | LinkageError ignored) { }
    }

    private void rollbackApp(String pkg, boolean value) {
        try {
            writeAppLocal(pkg, value);
            syncAppToDevice(pkg, value);
        } catch (Exception | LinkageError ignored) { }
    }

    private static Bundle error(Bundle result, String reason) {
        result.putString("error", reason);
        return result;
    }
}
