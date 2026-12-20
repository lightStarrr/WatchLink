package io.github.watchlink.xposed;

import androidx.annotation.RequiresApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.IBinder;
import android.os.Parcel;
import io.github.libxposed.api.XposedModule;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.healthsync.HealthSyncConfig;
import io.github.watchlink.healthsync.HealthSyncSession;
import io.github.watchlink.healthsync.HealthSyncControl;
import io.github.watchlink.healthsync.HostDatabase;
import io.github.watchlink.healthsync.HuaweiHealthReader;
import io.github.watchlink.healthsync.SyncBatch;
import io.github.watchlink.healthsync.SyncBinding;
import io.github.watchlink.healthsync.SyncWindowPlan;
import io.github.watchlink.healthsync.SyncWindowCheckpoint;
import io.github.watchlink.healthsync.SleepTimeline;
import io.github.watchlink.healthsync.HealthSyncTransport;
import io.github.watchlink.healthsync.OHealthWriter;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Host-owned lifecycle. All database work runs outside hook/receiver callbacks. */
@RequiresApi(34)
final class HealthSyncBridge implements AutoCloseable {
    static final String ACTION_SYNC_COMPLETED="io.github.watchlink.healthsync.ACTION_SYNC_COMPLETED";

    private final Context app;
    private final ClassLoader loader;
    private final SharedPreferences settings;
    private final boolean huawei;
    private final OHealthPhoneBridge phoneSources;
    private volatile boolean installingPhoneSources;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread t = new Thread(task, "WatchLink-health-sync"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean working = new AtomicBoolean();
    private volatile boolean closed;
    private BroadcastReceiver receiver,sourceRefresh;
    private java.util.concurrent.ScheduledFuture<?> pendingWake,pendingHistory;
    private long pendingWakeAt;
    private String cycleOwner = "";
    private final SharedPreferences.OnSharedPreferenceChangeListener syncChanges = (prefs, key) -> {
        if (HealthSyncConfig.ENABLED.equals(key) && HealthSyncConfig.mask(prefs) != 0) requestSoon(true);
    };
    private volatile long lastAttempt,lastSourceSignal;

    HealthSyncBridge(XposedModule module, Context app, ClassLoader loader, SharedPreferences settings) {
        this.app = app; this.loader = loader; this.settings = settings;
        huawei = HealthSyncConfig.HUAWEI.equals(app.getPackageName());
        phoneSources = huawei ? null : new OHealthPhoneBridge(module,loader,app,settings);
        worker.setKeepAliveTime(15, TimeUnit.SECONDS);
        worker.allowCoreThreadTimeOut(true);
        worker.setRemoveOnCancelPolicy(true);
    }

    void install() {
        if(phoneSources!=null) {
            installingPhoneSources=true;
            worker.execute(()->{try { if(!closed)phoneSources.install(OHealthSymbolResolver.resolve(app)); }
                catch(Throwable e){phoneSources.close();ProbeLog.info("HEALTH_SYNC_PHONE_UNAVAILABLE error="+e.getClass().getSimpleName());}
                finally { installingPhoneSources=false; }});
        }
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (closed) return;
                if(!huawei&&io.github.watchlink.healthsync.HealthSyncWake.ACTION.equals(intent.getAction())) {
                    if(trustedPackage(getSentFromUid(),getSentFromPackage(),HealthSyncConfig.HUAWEI)||trustedPackage(getSentFromUid(),getSentFromPackage(),HealthSyncConfig.OHEALTH))requestSoon(intent.getBooleanExtra("userRefresh",false));return;
                }
                if(huawei&&HealthSyncSession.OPEN.equals(intent.getAction())) {
                    if(!trustedPackage(getSentFromUid(),getSentFromPackage(),HealthSyncConfig.OHEALTH))return;
                    IBinder callback=intent.getExtras()==null?null:intent.getExtras().getBinder("reply");String nonce=intent.getStringExtra("nonce");int uid=getSentFromUid();
                    if(callback==null||nonce==null||nonce.length()!=36)return;
                    if(!working.compareAndSet(false,true)){HealthSyncTransport.fail(callback,nonce,"SOURCE_BUSY");return;}
                    io.github.watchlink.healthsync.SessionWork.submit(worker,working,()->{try{if(HealthSyncConfig.mask(app,settings)==0)throw new IllegalStateException("SYNC_DISABLED");String mac=primaryMac();HuaweiHealthReader reader=new HuaweiHealthReader(app,loader);
                        HealthSyncSession.serve(callback,nonce,uid,worker,reader.history(mac,HealthSyncConfig.mask(app,settings)),(mask,from,until)->reader.read(mac,mask,from,until),()->closed?0:HealthSyncConfig.mask(app,settings),()->working.set(false));
                    }catch(Throwable e){working.set(false);HealthSyncTransport.fail(callback,nonce,code(e));}},e->HealthSyncTransport.fail(callback,nonce,code(e)));return;
                }
                boolean pull = huawei && HealthSyncTransport.PULL.equals(intent.getAction());
                if (pull ? !trustedPackage(getSentFromUid(),getSentFromPackage(),HealthSyncConfig.OHEALTH)
                        : !HealthSyncControl.ACTION.equals(intent.getAction()) || !trusted(getSentFromUid(), getSentFromPackage())) return;
                IBinder reply = intent.getExtras() == null ? null : intent.getExtras().getBinder("reply");
                if (reply==null) return;
                if (!working.compareAndSet(false, true)) { if(!pull) reply(reply,"同步正在进行，请稍后查看"); return; }
                worker.execute(() -> {
                    String status;
                    try {
                        if (pull) {
                            int mask=HealthSyncConfig.mask(app,settings)&intent.getIntExtra("mask",0);
                            if(mask==0) throw new IllegalStateException("SYNC_DISABLED");
                            SyncBatch batch=new HuaweiHealthReader(app,loader).read(primaryMac(),mask,intent.getLongExtra("from",0),intent.getLongExtra("until",0));
                            if((HealthSyncConfig.mask(app,settings)&mask)!=mask) throw new IllegalStateException("SYNC_DISABLED");
                            if(batch.contentHash().equals(intent.getStringExtra("known")))HealthSyncTransport.unchanged(reply,intent.getStringExtra("nonce"));
                            else HealthSyncTransport.send(reply,intent.getStringExtra("nonce"),batch);
                            return;
                        } else if ("probe".equals(intent.getStringExtra("command"))) {
                            inspect();
                            if (huawei) {
                                SyncBatch batch = new HuaweiHealthReader(app, loader).read(primaryMac(), 126|(1<<30)|(1<<HealthSyncConfig.WORKOUT_BIT));
                                int nights = SleepTimeline.normalize(batch.records()).size();
                                ProbeLog.info("HEALTH_SYNC_SOURCE_OK records=" + batch.records().size() + " sessions=" + nights);
                                status = "读取成功：" + batch.records().size() + " 条记录，" + nights + " 段睡眠";
                            } else { new OHealthWriter(app,loader,()->true).accountToken(); status = "OPPO 数据库与账号已就绪"; }
                        } else if (!huawei && ("sync".equals(intent.getStringExtra("command")) || "single".equals(intent.getStringExtra("command")))) {
                            status=sync("single".equals(intent.getStringExtra("command")));
                        } else if (!huawei && "status".equals(intent.getStringExtra("command"))) {
                            String account = new OHealthWriter(app,loader,()->true).accountToken();
                            var prefs = statusFor(app, settings, account);
                            status=prefs == null ? "尚未同步" : prefs.getString("status","尚未同步");
                        } else status="COMMAND_NOT_AVAILABLE";
                    } catch (Throwable e) {
                        status = failure(e);
                        if (!huawei && ("sync".equals(intent.getStringExtra("command"))
                                || "single".equals(intent.getStringExtra("command")) && status.equals(ACCOUNT_CHANGED))) saveStatus(status);
                        if(pull) { HealthSyncTransport.fail(reply,intent.getStringExtra("nonce"),code(e)); return; }
                        ProbeLog.info("HEALTH_SYNC_PROBE_FAILED source=" + (huawei ? "HUAWEI" : "OHEALTH")
                                + " error=" + e.getClass().getSimpleName());
                    } finally { working.set(false); }
                    reply(reply,status);
                });
            }
        };
        IntentFilter filter=new IntentFilter(HealthSyncControl.ACTION);
        if(huawei){filter.addAction(HealthSyncTransport.PULL);filter.addAction(HealthSyncSession.OPEN);}else filter.addAction(io.github.watchlink.healthsync.HealthSyncWake.ACTION);
        app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        if(huawei){sourceRefresh=new BroadcastReceiver(){@Override public void onReceive(Context c,Intent i){
            long now=android.os.SystemClock.elapsedRealtime();if(closed||HealthSyncConfig.mask(app,settings)==0||now-lastSourceSignal<3000)return;lastSourceSignal=now;
            worker.schedule(()->{if(!closed&&HealthSyncConfig.mask(app,settings)!=0)io.github.watchlink.healthsync.HealthSyncWake.send(app);},1500,TimeUnit.MILLISECONDS);
        }};app.registerReceiver(sourceRefresh,new IntentFilter("com.huawei.hihealth.action_data_refresh"),Context.RECEIVER_NOT_EXPORTED);}
        if(!huawei && settings != null) settings.registerOnSharedPreferenceChangeListener(syncChanges);
        if(!huawei) worker.scheduleWithFixedDelay(()-> {
            if(closed||HealthSyncConfig.mask(app,settings)==0||!working.compareAndSet(false,true)) return;
            try { sync(false); } catch(Exception e) { saveStatus(failure(e)); } finally { working.set(false); }
        },2,15*60,TimeUnit.SECONDS);
        ProbeLog.info("HEALTH_SYNC_READY source=" + (huawei ? "HUAWEI" : "OHEALTH"));
    }

    private synchronized void requestSoon(boolean userRefresh) {
        if(closed||HealthSyncConfig.mask(app,settings)==0)return;
        long now=android.os.SystemClock.elapsedRealtime();
        long delay=Math.max(300,(userRefresh?2000:30000)-(now-lastAttempt));
        if(pendingWake!=null&&!pendingWake.isDone()) {
            if(pendingWakeAt<=now+delay)return;
            pendingWake.cancel(false);
        }
        pendingWakeAt=now+delay;
        try { pendingWake=worker.schedule(()->{
            synchronized(this){pendingWake=null;}
            if(closed)return;
            if(!working.compareAndSet(false,true)){requestSoon(userRefresh);return;}
            ProbeLog.info("HEALTH_SYNC_TRIGGER reason="+(userRefresh?"foreground_or_pull":"source_refresh"));
            try{sync(false);}catch(Exception e){saveStatus(failure(e));}finally{working.set(false);}
        },delay,TimeUnit.MILLISECONDS); }catch(java.util.concurrent.RejectedExecutionException ignored){}
    }
    private String sync(boolean single) throws Exception { return sync(single,false); }
    private String sync(boolean single,boolean historyOnly) throws Exception {
        lastAttempt=android.os.SystemClock.elapsedRealtime();
        cycleOwner = "";
        String grant = settings.getString(HealthSyncConfig.GRANT, "");
        int mask=HealthSyncConfig.mask(app,settings);
        if(single) mask&=1<<io.github.watchlink.healthsync.SyncRecord.HEART;
        if(mask==0) throw new IllegalStateException("SYNC_DISABLED");
        io.github.watchlink.healthsync.CloudPolicyRuntime.requestLoad();
        var prefs=app.getSharedPreferences("watchlink_health_sync_windows_v2",Context.MODE_PRIVATE);
        OHealthWriter writer=new OHealthWriter(app, loader,
                () -> !closed && grant.equals(settings.getString(HealthSyncConfig.GRANT, "")), settings);
        String account=writer.accountToken();
        cycleOwner = grant + ":" + account;
        boolean continueHistory=false;
        java.util.List<String> outcomes=new java.util.ArrayList<>();int unchanged=0,failed=0,changed=0,changedMask=0;
        var zone = java.time.ZoneId.systemDefault();
        var queue = new java.util.ArrayDeque<SyncWindowPlan.Window>();
        int windows = 0;
        try(HealthSyncSession session=HealthSyncSession.open(app)){
        writer.checkAccount();
        SyncBinding.check(prefs, grant, account, session.history().source());
        String prefix="history-hrv-v3:"+BuildConfig.VERSION_CODE+":"+account+":"+session.history().source()+":";
        // A paused queue from before sleep-day ownership could still contain a week-wide pull.
        String cursorKey = prefix + "pending-v2:" + mask + ":" + zone.getId();
        long now = System.currentTimeMillis();
        if (!single) queue.addAll(SyncWindowPlan.loadRemaining(prefs.getString(cursorKey, ""), now));
        if (queue.isEmpty()) {
            if (!historyOnly) {
                var recent = new java.util.ArrayList<>(SyncWindowPlan.create(mask, now, zone));
                if (single) java.util.Collections.reverse(recent);
                queue.addAll(recent);
            }
            if (!single) queue.addAll(session.history().pending(mask, now, zone,
                    w -> historyDone(prefs, prefix, w, now)));
        }
        while(!queue.isEmpty()) {
            if (!single && windows > 0 && android.os.SystemClock.elapsedRealtime() - lastAttempt >= 120_000) {
                continueHistory = true;
                break;
            }
            if(++windows>2048)throw new IllegalStateException("WINDOW_PLAN_LIMIT");
            var window=queue.removeFirst();
            boolean historical=window.key().startsWith("history:");
            if(closed||Thread.currentThread().isInterrupted())throw new IllegalStateException("SYNC_DISABLED");
            final int requested=window.mask();if((HealthSyncConfig.mask(app,settings)&requested)!=requested)continue;
            // A new adapter release must revalidate old native rows even if Huawei is unchanged.
            String key=prefix+window.key();
            var checkpoint = SyncWindowCheckpoint.read(prefs, key);
            String known = single ? "" : checkpoint.knownForPull(System.currentTimeMillis());
            try {
                var result=session.pull(requested,window.from(),window.until(),known);
                HealthSyncConfig.requireEnabled(settings, requested);
                if (result.unchanged()) {
                    checkpoint.unchangedAt(System.currentTimeMillis()).save(prefs, key);
                    unchanged++;
                    continue;
                }
                if(!session.history().source().equals(result.batch().source()))throw new IllegalStateException("SOURCE_ACCOUNT_CHANGED");
                if(single&&result.batch().records().isEmpty())continue;
                if(result.batch().records().isEmpty()&&result.batch().workouts().isEmpty()&&result.batch().scales().isEmpty()&&result.batch().ecgs().isEmpty()) {
                    SyncWindowCheckpoint.verified(result.digest(), System.currentTimeMillis()).save(prefs, key);
                    unchanged++;
                    continue;
                }
                String detail=writer.write(result.batch(),single,requested);outcomes.add(window.key()+"："+detail);
                if(writer.changed())changedMask|=requested;
                if (writer.succeeded()) {
                    HealthSyncConfig.requireEnabled(settings, requested);
                    // A single-heart diagnostic writes just one sample from the source window.
                    if (!single) SyncWindowCheckpoint.verified(result.digest(), System.currentTimeMillis()).save(prefs, key);
                    changed++;
                } else failed++;
            }catch(Exception error){
                String reason=code(error);
                if (SyncBinding.accountChanged(reason) || reason.equals("SYNC_DISABLED")) throw error;
                if(java.util.Set.of("SOURCE_WINDOW_TOO_LARGE","BATCH_TOO_LARGE","WORKOUT_WINDOW_TOO_LARGE","ECG_WINDOW_TOO_LARGE","SCALE_WINDOW_TOO_LARGE","ACTIVITY_MINUTE_LIMIT").contains(reason)) {
                    var halves=window.split();if(!halves.isEmpty()){if(historical)prefs.edit().putBoolean(key+":split",true).apply();queue.addFirst(halves.get(1));queue.addFirst(halves.get(0));continue;}
                }
                failed++;outcomes.add(window.key()+"："+failure(error));
            }
            if(historical)prefs.edit().putLong(key+":attempt",System.currentTimeMillis()).apply();
            if(single)break;
        }
        if (!single) {
            var cursor = prefs.edit();
            if (queue.isEmpty()) cursor.remove(cursorKey);
            else cursor.putString(cursorKey, SyncWindowPlan.saveRemaining(queue));
            cursor.apply();
            long finishedAt = System.currentTimeMillis();
            continueHistory |= !session.history().pending(mask, finishedAt, zone,
                    w -> historyDone(prefs, prefix, w, finishedAt)).isEmpty();
        }
        }
        writer.checkAccount();
        if(changedMask!=0) {
            try{writer.notifyWidgetProviders(changedMask);}catch(Exception error){outcomes.add("组件刷新："+failure(error));}
            app.sendBroadcast(new Intent(ACTION_SYNC_COMPLETED).setPackage(app.getPackageName())
                    .putExtra("changedMask",changedMask).addFlags(Intent.FLAG_RECEIVER_FOREGROUND|Intent.FLAG_RECEIVER_REGISTERED_ONLY),null,
                    android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        }
        if(!single && pendingHistory!=null){pendingHistory.cancel(false);pendingHistory=null;}
        if(continueHistory && !closed)pendingHistory=worker.schedule(()->{
            pendingHistory=null;
            if(closed||HealthSyncConfig.mask(app,settings)==0||!working.compareAndSet(false,true))return;
            try{sync(false,true);}catch(Exception e){saveStatus(failure(e));}finally{working.set(false);}
        },5,TimeUnit.SECONDS);
        String status=(continueHistory?"剩余数据正在分批同步\n":"")+"同步窗口：完成 "+changed+"，内容未变 "+unchanged+"，未完成 "+failed+"\n"+String.join("\n",outcomes);
        if(status.length()>24000)status=status.substring(0,24000)+"\n更多窗口结果见宿主诊断日志";saveStatus(status, !single && failed==0 && changed+unchanged>0);ProbeLog.info("HEALTH_SYNC_WINDOWS_RESULT changed="+changed+" unchanged="+unchanged+" failed="+failed+" durationMs="+(android.os.SystemClock.elapsedRealtime()-lastAttempt));return status;
    }
    private static boolean historyDone(SharedPreferences prefs,String prefix,io.github.watchlink.healthsync.SyncWindowPlan.Window w,long now) {
        String key=prefix+w.key();
        // A sleep history day that was never verified in the target must be retried instead of
        // resting for RECHECK_MS after a source-only check. Other domains keep the old cadence.
        boolean sleepHistory=w.key().startsWith("history:sleep-start-v2:");
        if(io.github.watchlink.healthsync.SyncHistory.fresh(prefs.getLong(key+":sourceChecked",0),now)
                && (!sleepHistory || prefs.getLong(key+":targetVerified",0)>0))return true;
        if(prefs.getBoolean(key+":split",false)) {
            var halves=w.split();if(!halves.isEmpty()&&halves.stream().allMatch(h->historyDone(prefs,prefix,h,now)))return true;
        }
        // A bad source day is retried later, without starving every subsequent historical date.
        long attempt=prefs.getLong(key+":attempt",0);
        return attempt>0 && attempt<=now && now-attempt<30*60000;
    }
    private static String code(Throwable e){while(e.getCause()!=null)e=e.getCause();String message=e.getMessage();return message!=null&&message.matches("[A-Z_]{3,80}")?message:"SOURCE_READ_FAILED";}

    private static final String STATUS = "watchlink_health_sync_status_v1";
    static SharedPreferences statusFor(Context context, SharedPreferences settings, String account) {
        if (settings == null || !settings.getBoolean(HealthSyncConfig.ENABLED,false)) return null;
        String owner = settings.getString(HealthSyncConfig.GRANT, "") + ":" + account;
        var prefs = context.getSharedPreferences(STATUS,Context.MODE_PRIVATE);
        return owner.equals(prefs.getString("owner","")) ? prefs : null;
    }

    private void saveStatus(String status) { saveStatus(status, false); }
    private void saveStatus(String status, boolean success) {
        var prefs = app.getSharedPreferences(STATUS,Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        var update = prefs.edit().putString("owner",cycleOwner).putString("status",status).putLong("at",now);
        if (success) update.putLong("successAt",now);
        else if (!cycleOwner.equals(prefs.getString("owner","")) || status.equals(ACCOUNT_CHANGED)) update.remove("successAt");
        update.apply();
    }
    private static final String ACCOUNT_CHANGED = "同步已暂停，账号或手表已更换。确认两端账号后，请关闭再重新开启同步。";
    private static void reply(IBinder target,String status) {
        Parcel p=Parcel.obtain();
        try { p.writeString(status); target.transact(1,p,null,IBinder.FLAG_ONEWAY); }
        catch(Exception ignored) {} finally { p.recycle(); }
    }

    private String primaryMac() throws Exception { return HealthSyncWatchIdentity.request(app); }

    private static String failure(Throwable e) {
        while ((e instanceof java.lang.reflect.InvocationTargetException || e instanceof java.util.concurrent.ExecutionException) && e.getCause() != null) e = e.getCause();
        String message = e.getMessage();
        String code = message != null && message.matches("[A-Z_]{3,80}") ? message : e.getClass().getSimpleName();
        String site=java.util.Arrays.stream(e.getStackTrace()).filter(f->f.getClassName().startsWith("io.github.watchlink.")).findFirst().map(Object::toString).orElse("host");
        ProbeLog.info("HEALTH_SYNC_FAILED code=" + code + " at=" + site);
        if (SyncBinding.accountChanged(code)) return ACCOUNT_CHANGED;
        return "检查失败：" + code;
    }

    private boolean trusted(int uid, String pkg) {
        return trustedPackage(uid,pkg,BuildConfig.APPLICATION_ID);
    }
    private boolean trustedPackage(int uid,String pkg,String expected) {
        if (!expected.equals(pkg)) return false;
        try { return uid == app.getPackageManager().getApplicationInfo(pkg, 0).uid; }
        catch (Exception absent) { return false; }
    }

    private void inspect() throws Exception {
        HostDatabase db = huawei ? HostDatabase.huawei(loader) : HostDatabase.ohealth(loader, app);
        String[] tables = huawei ? new String[]{"hihealth_device", "hihealth_dataclient", "hihealth_user",
                "sample_point", "sample_point_health", "sample_point_health_stress", "sample_session_core",
                "sample_sequence", "hihealth_stat_day"}
                : new String[]{"DBHeartRate", "DBBloodOxygenSaturation", "DBStressTable", "DBSportDataStat",
                "DBSleepTable", "DBSleepDataStatTable", "DBBreathRate", "DBSleepDayStat", "DBSleepIndex", "DBOsaResult"};
        for (String table : tables) {
            StringBuilder columns = new StringBuilder();
            try (Cursor c = db.query("PRAGMA table_info(" + table + ")")) {
                while (c.moveToNext()) columns.append(c.getString(1)).append(':').append(c.getString(2)).append(',');
            }
            ProbeLog.info("HEALTH_SYNC_SCHEMA table=" + table + " columns=" + columns);
            if (huawei && table.startsWith("sample_")) {
                try (Cursor c = db.query("SELECT type_id,COUNT(*) FROM " + table
                        + " WHERE start_time>=? GROUP BY type_id", Long.toString(System.currentTimeMillis() - 7L*86400000))) {
                    while (c.moveToNext()) ProbeLog.info("HEALTH_SYNC_TYPES table=" + table
                            + " type=" + c.getInt(0) + " count=" + c.getLong(1));
                }
            }
        }
    }

    boolean busy() { return working.get() || installingPhoneSources; }
    @Override public void close() {
        if (!huawei && settings != null) try { settings.unregisterOnSharedPreferenceChangeListener(syncChanges); } catch (RuntimeException ignored) {}

        closed = true;
        if(phoneSources!=null)phoneSources.close();
        if (receiver != null) try { app.unregisterReceiver(receiver); } catch (RuntimeException ignored) {}
        if(sourceRefresh!=null)try{app.unregisterReceiver(sourceRefresh);}catch(RuntimeException ignored){}
        worker.shutdownNow();
    }
}
