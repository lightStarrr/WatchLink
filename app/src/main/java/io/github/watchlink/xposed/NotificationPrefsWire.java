package io.github.watchlink.xposed;

import android.app.Application;
import android.app.BroadcastOptions;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import static io.github.watchlink.healthsync.HealthSyncConfig.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Bounded bridge between signed OPPO Health and Huawei Health processes. Writes only change Huawei watch notification preferences, never phone-wide notification permission. */
@RequiresApi(34)
final class NotificationPrefsWire {
    static final String ACTION = BuildConfig.APPLICATION_ID + ".healthsync.NOTIFICATION_PREFS_V1";
    private static final int MAX = 128 * 1024;
    private static final String OPPO_CERT = "a1e80e14e2dcc6571f5799f4935efb1b655ed8a27cfbedce5db64edbfefcc47a";
    private static final String HW_CERT = "b92825c2bd5d6d6d1e7f39eecd17843b7d9016f611136b75441bc6f4d3f00f05";

    private static int uid(Context app, String name) throws Exception {
        PackageManager pm = app.getPackageManager();
        var info = pm.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES);
        int id = info.applicationInfo.uid;
        String[] names = pm.getPackagesForUid(id);
        if (!info.applicationInfo.enabled || !name.equals(info.packageName) || names == null || names.length != 1
                || !name.equals(names[0]) || !UserHandle.getUserHandleForUid(id).equals(android.os.Process.myUserHandle()))
            throw new SecurityException();
        var signers = info.signingInfo.getApkContentsSigners();
        if (signers.length != 1) throw new SecurityException();
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
        String pin = OHEALTH.equals(name) ? OPPO_CERT : HW_CERT;
        for (int i=0; i<hash.length; i++)
            if ((hash[i]&255) != Integer.parseInt(pin.substring(i*2,i*2+2),16)) throw new SecurityException();
        return id;
    }

    private static int peer(Context app, boolean client) throws Exception {
        String local = client ? OHEALTH : HUAWEI;
        if (!local.equals(app.getPackageName()) || uid(app,local) != android.os.Process.myUid()
                || !(client ? local : local+":PhoneService").equals(Application.getProcessName()))
            throw new SecurityException();
        return uid(app, client ? HUAWEI : OHEALTH);
    }

    private static boolean allowed(String op) { return Set.of("read","apps","set","appSet").contains(op); }
    private static boolean validPackage(String op,String pkg) {
        return "appSet".equals(op) ? pkg!=null && pkg.matches("[A-Za-z0-9_.]{1,255}") : pkg==null || pkg.isEmpty();
    }

    static Bundle request(Context app,String op,String pkg,boolean expected,boolean value) throws Exception {
        if (!allowed(op) || !validPackage(op,pkg) || Looper.myLooper()==Looper.getMainLooper()) throw new IllegalArgumentException();
        int remote = peer(app,true);
        String nonce = UUID.randomUUID().toString();
        long deadline = SystemClock.elapsedRealtime()+6000;
        CompletableFuture<Bundle> pending = new CompletableFuture<>();
        Binder reply = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel ack, int flags) {
                if (code!=1 || Binder.getCallingUid()!=remote || pending.isDone() || data.dataSize()>MAX
                        || SystemClock.elapsedRealtime()>deadline) return false;
                try {
                    if (!nonce.equals(data.readString())) return false;
                    Bundle result = project(data.readBundle(null),op);
                    data.enforceNoDataAvail(); return pending.complete(result);
                } catch (RuntimeException malformed) { return false; }
            }
        };
        Bundle args = new Bundle(); args.putBinder("reply",reply); args.putString("nonce",nonce);
        args.putString("op",op); args.putLong("deadline",deadline);
        args.putString("pkg","appSet".equals(op)?pkg:""); args.putBoolean("expected",expected); args.putBoolean("value",value);
        try {
            app.sendBroadcast(new Intent(ACTION).setPackage(HUAWEI).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY
                    | Intent.FLAG_RECEIVER_FOREGROUND).putExtras(args),null,
                    BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
            Bundle result = pending.get(6,TimeUnit.SECONDS);
            if (peer(app,true)!=remote) throw new SecurityException();
            return result;
        } finally { pending.cancel(false); }
    }

    static void receive(Context app, Intent intent, String sender, int from, Executor worker, BooleanSupplier enabled) {
        if (!OHEALTH.equals(sender) || !HUAWEI.equals(intent.getPackage()) || from<0) return;
        try {
            if (!enabled.getAsBoolean() || peer(app,false)!=from) return;
            Bundle args = intent.getExtras(); if (args==null || args.size()!=7) return;
            String op=args.getString("op"), nonce=args.getString("nonce"), pkg=args.getString("pkg");
            IBinder reply=args.getBinder("reply"); long deadline=args.getLong("deadline");
            long left=deadline-SystemClock.elapsedRealtime();
            if (!allowed(op) || !validPackage(op,pkg) || nonce==null || nonce.length()!=36 || reply==null || left<=0 || left>6000
                    || !args.containsKey("expected") || !args.containsKey("value")) return;
            boolean expected=args.getBoolean("expected"), value=args.getBoolean("value");
            worker.execute(() -> {
                try {
                    if (!enabled.getAsBoolean() || SystemClock.elapsedRealtime()>deadline || peer(app,false)!=from) return;
                    Bundle result=project(new HuaweiNotificationPrefs(app,app.getClassLoader()).handle(op,pkg,expected,value),op);
                    if (!enabled.getAsBoolean() || SystemClock.elapsedRealtime()>deadline || peer(app,false)!=from) return;
                    Parcel p=Parcel.obtain();
                    try {
                        p.writeString(nonce); p.writeBundle(result);
                        if (p.dataSize()<=MAX) reply.transact(1,p,null,IBinder.FLAG_ONEWAY);
                    } finally { p.recycle(); }
                } catch (Exception | LinkageError ignored) { }
            });
        } catch (Exception | LinkageError ignored) { }
    }

    private static Bundle project(Bundle raw, String op) {
        Bundle out=new Bundle();
        if (raw==null) return out;
        for (String key : List.of("ok","enabled","permission"))
            if (raw.get(key) instanceof Boolean b) out.putBoolean(key,b);
        String error=raw.getString("error", "");
        if (Set.of("host_api_unavailable","unsupported_host","permission_unavailable","permission_required",
                "local_app_list_unavailable","local_switch_unavailable","unsupported_operation","package_not_allowed",
                "state_changed","readback_unavailable","readback_mismatch","sync_unavailable").contains(error))
            out.putString("error",error);
        if("apps".equals(op)){
            out.putBoolean("ok",false);
            var ids=raw.getStringArrayList("ids");var states=raw.getBooleanArray("states");
            if(!out.getBoolean("permission")||!raw.getBoolean("ok")||ids==null||states==null||ids.isEmpty()||ids.size()>1500||ids.size()!=states.length)return out;
            for(String id:ids)if(id==null||!id.matches("[A-Za-z0-9_.]{1,255}"))return out;
            out.putStringArrayList("ids",ids);out.putBooleanArray("states",states);out.putBoolean("ok",true);
        }
        return out;
    }
    static String errorText(Bundle result) {
        if (result==null) return "未连接到华为运动健康，请稍后重试";
        String error=result.getString("error","");
        return switch(error){
            case "permission_required","permission_unavailable" -> "请先授予华为运动健康通知使用权";
            case "state_changed" -> "设置状态已变化，已重新读取";
            case "unsupported_host","host_api_unavailable","local_switch_unavailable","unsupported_operation","package_not_allowed","sync_unavailable" -> "当前华为运动健康版本暂不支持此操作";
            case "readback_mismatch","readback_unavailable" -> "保存后校验失败，请重试";
            default -> "保存失败，请重试";
        };
    }
}
