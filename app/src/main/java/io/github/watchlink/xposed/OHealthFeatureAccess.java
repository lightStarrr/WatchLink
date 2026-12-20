package io.github.watchlink.xposed;

import android.app.*;import android.content.*;import android.os.*;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.healthsync.*;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.util.*;import java.util.concurrent.*;

/** Data-backed capability gates. No device identity, BLE capability, or proprietary score is fabricated. */
@RequiresApi(34)
final class OHealthFeatureAccess implements AutoCloseable,Application.ActivityLifecycleCallbacks {
    private final XposedInterface module;private final ClassLoader loader;private final Application app;private final android.content.SharedPreferences settings;private final OHealthUiBridge owner;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,new ArrayBlockingQueue<>(4),r->{Thread t=new Thread(r,"WatchLink-health-access");t.setDaemon(true);return t;},new ThreadPoolExecutor.DiscardOldestPolicy());
    private final Handler main=new Handler(Looper.getMainLooper());private final List<XposedInterface.HookHandle> hooks=new ArrayList<>();private volatile boolean closed;private volatile Presence presence;private volatile long lastRefresh;
    private record Presence(String account,boolean hrv,boolean wrist,boolean nativeStress,boolean osa,Set<String> metrics){}
    OHealthFeatureAccess(XposedInterface m,ClassLoader l,Context a,android.content.SharedPreferences s,OHealthUiBridge o){module=m;loader=l;app=(Application)a;settings=s;owner=o;worker.allowCoreThreadTimeOut(true);}
    private boolean enabled(String key){return !closed&&io.github.watchlink.healthsync.HealthSyncConfig.option(settings,HealthSyncConfig.ENABLED,false)&&io.github.watchlink.healthsync.HealthSyncConfig.option(settings,key,false);}
    void install(Map<String,String> symbols)throws Exception {
        String ref=symbols.get("DevicesAbility");if(ref!=null){String[] p=ref.split("#");Class<?> ability=Class.forName("com.heytap.health.healthbase.ability.DevicesAbilityEnum",false,loader);
            Set<String> hooked=new HashSet<>();
            for(var m:Class.forName(p[0],false,loader).getDeclaredMethods()){
                if(m.getReturnType()!=boolean.class||m.getParameterCount()!=1||m.getParameterTypes()[0]!=ability||!hooked.add(m.getName()))continue;
                hooks.add(HealthSyncHooks.hook(module,m,"healthsync.imported.capability."+m.getName()).intercept(chain->capability(chain)));
            }
        }
        // OPPO gates the apnea card/report on an account activation state bound to an
        // OPPO wearable. When synced OSA rows exist, answer that query as active so the
        // native report reads the local DBOsaResult rows instead of an activation page.
        try {
            Class<?> service=Class.forName("com.heytap.health.device_settings.setting.IDeviceSettingService",false,loader);
            java.lang.reflect.Method query=null;List<java.lang.reflect.Method> queries=new ArrayList<>();
            for(var m:service.getMethods()){
                if(m.getReturnType()!=void.class||m.getParameterCount()!=1||!m.getParameterTypes()[0].isInterface())continue;
                try{m.getParameterTypes()[0].getMethod("onResult",Object.class);queries.add(m);}catch(NoSuchMethodException ignored){}
            }
            // Several one-callback settings queries share the same shape; a5 is the account activation one.
            for(var m:queries)if(m.getName().equals("a5"))query=m;
            if(query==null&&queries.size()==1)query=queries.get(0);
            if(query!=null){
                Class<?> impl=Class.forName("com.heytap.health.settings.watch.DeviceSettingServiceImpl",false,loader);
                var target=impl.getDeclaredMethod(query.getName(),query.getParameterTypes());
                hooks.add(HealthSyncHooks.hook(module,target,"healthsync.imported.osa.activation").intercept(chain->{
                    Presence data=presence;
                    if(!closed&&data!=null&&enabled(HealthSyncConfig.SLEEP)&&data.osa()){
                        try{Object callback=chain.getArg(0);HostDatabase.call(callback,"onResult",new Class<?>[]{Object.class},Boolean.TRUE);
                            ProbeLog.info("HEALTH_SYNC_OSA_ACTIVATION_BRIDGED");return null;}catch(Exception e){ProbeLog.info("HEALTH_SYNC_OSA_ACTIVATION_BRIDGE_FAILED error="+e.getClass().getSimpleName());}
                    }
                    return chain.proceed();
                }));
                ProbeLog.info("HEALTH_SYNC_OSA_ACTIVATION_HOOKED method="+target.getName());
            }else ProbeLog.info("HEALTH_SYNC_OSA_ACTIVATION_UNAVAILABLE candidates="+queries.size());
        } catch(Throwable e){ProbeLog.info("HEALTH_SYNC_OSA_ACTIVATION_UNAVAILABLE error="+e.getClass().getSimpleName());}
        app.registerActivityLifecycleCallbacks(this);refresh(null);
    }
    private Object capability(XposedInterface.Chain chain)throws Throwable {
        Object result=chain.proceed();Presence data=presence;if(Boolean.TRUE.equals(result)||data==null)return result;
        try{
            if(!data.account().equals(owner.account()))return result;
            Object requested=chain.getArg(0);
            if(requested instanceof Enum<?> value){
                if(value.name().equals("HRV")&&enabled(HealthSyncConfig.HRV)&&data.hrv())return true;
                if(value.name().equals("WRIST_TEMPERATURE")&&enabled(HealthSyncConfig.WRIST)&&data.wrist())return true;
                if(value.name().equals("APNEA")&&enabled(HealthSyncConfig.SLEEP)&&data.osa())return true;
                if(data.metrics().contains(value.name())&&enabled(capabilitySetting(value.name())))return true;
            }
        }catch(Exception ignored){}
        return result;
    }
    private boolean hasOsa(String account){
        try{
            long until=System.currentTimeMillis();
            for(Object row:owner.read(1030,until-366L*86400000,until,account)){
                if(!account.equals(HostDatabase.call(row,"getSsoid")))continue;
                if(((Number)HostDatabase.call(row,"getVersion")).intValue()==1)return true;
            }
            return false;
        }catch(Exception e){ProbeLog.info("HEALTH_SYNC_OSA_PRESENCE_FAILED error="+e.getClass().getSimpleName());return false;}
    }
    private void refresh(Activity route){if(closed)return;long now=SystemClock.elapsedRealtime();if(route==null&&now-lastRefresh<30000)return;lastRefresh=now;
        try { worker.execute(()->{try{
            String uid=owner.account();long until=System.currentTimeMillis(),from=until-366L*86400000;boolean hrv=false,nativeStress=false,wrist=false;
            if(enabled(HealthSyncConfig.HRV))for(Object r:owner.readAllHrv(from,until,uid)){
                if(!uid.equals(HostDatabase.call(r,"getSsoid")))continue;String source=(String)HostDatabase.call(r,"getDataClient");boolean own=source!=null&&source.matches("WatchLink:[0-9a-f]{64}");
                if(own&&(((Number)HostDatabase.call(r,"getAvgHrv")).intValue()>0||((Number)HostDatabase.call(r,"getAvgSleepHrv")).intValue()>0))hrv=true;
                if(!own&&((Number)HostDatabase.call(r,"getStressState")).intValue()>0)nativeStress=true;
            }
            if(enabled(HealthSyncConfig.WRIST)){var data=owner.loadWrist();wrist=!data.points().isEmpty()||!data.body().isEmpty()||owner.hasNightWrist();}
            boolean osa=enabled(HealthSyncConfig.SLEEP)&&hasOsa(uid);
            ProbeLog.info("HEALTH_SYNC_CAPABILITY_PRESENCE hrv="+hrv+" wrist="+wrist+" osa="+osa);
            Presence value=new Presence(uid,hrv,wrist,nativeStress,osa,readMetrics(uid));main.post(()->{try{if(closed||!uid.equals(owner.account()))return;presence=value;
                if(route!=null&&!route.isFinishing()&&!route.isDestroyed()&&enabled(HealthSyncConfig.HRV)&&value.hrv()&&!value.nativeStress()) {
                    Intent intent=new Intent().setClassName(app.getPackageName(),"com.heytap.health.hrv.hrv.HrvHistoryActivity").putExtra("allDay",true).putExtra("currentDayTime",System.currentTimeMillis());route.startActivity(intent);route.finish();ProbeLog.info("HEALTH_SYNC_HRV_NATIVE_ENTRY_ROUTED");
                }
            }catch(Exception ignored){}});
        }catch(Exception e){Throwable root=e;while(root.getCause()!=null)root=root.getCause();ProbeLog.info("HEALTH_SYNC_CAPABILITY_READ_FAILED error="+root.getClass().getSimpleName()+" at="+(root.getStackTrace().length==0?"unknown":root.getStackTrace()[0]));}}); } catch(RejectedExecutionException ignored) {}
    }
    private static String capabilitySetting(String ability) {
        return switch(ability) {
            case "HEART_RATE" -> HealthSyncConfig.HEART;
            case "SPO2", "INTERVAL_SPO2" -> HealthSyncConfig.OXYGEN;
            case "STRESS" -> HealthSyncConfig.STRESS;
            default -> HealthSyncConfig.SLEEP;
        };
    }
    private Set<String> readMetrics(String account)throws Exception {
        Set<String> result=new HashSet<>();
        record Metric(String ability,int table,String value){}
        List<Metric> checks=List.of(
            new Metric("HEART_RATE",1008,"getHeartRateValue"),
            new Metric("SPO2",1014,"getBloodOxygenSaturationValue"),
            new Metric("STRESS",1017,"getStressValue"),
            new Metric("SLEEP",1010,"getEndTimestamp"),
            new Metric("SLEEP_BREATH_RATE",1049,"getBasalBreathe"),
            new Metric("SLEEP_HEART_RATE_RANGE",1049,"getSleepHeartRateRangeHigh"),
            new Metric("SLEEP_DATUM_HEART_RATE",1049,"getAvgSleepHeartRate")
        );
        Map<Integer,List<?>> rows=new HashMap<>();
        for(Metric check:checks) {
            if(!enabled(capabilitySetting(check.ability())))continue;
            try {
                List<?> data=rows.get(check.table());
                if(data==null){data=owner.readLatest(check.table(),account);rows.put(check.table(),data);}
                for(Object row:data) {
                    String source=(String)HostDatabase.call(row,"getDeviceUniqueId");
                    if(source!=null&&source.matches("WatchLink:[0-9a-f]{64}")&&account.equals(HostDatabase.call(row,"getSsoid"))
                            && ((Number)HostDatabase.call(row,check.value())).longValue()>0)result.add(check.ability());
                }
            }catch(Exception e){ProbeLog.info("HEALTH_SYNC_CAPABILITY_UNAVAILABLE kind="+check.ability()+" error="+e.getClass().getSimpleName());}
        }
        return Set.copyOf(result);
    }
    void invalidate(){lastRefresh=0;refresh(null);}
    @Override public void onActivityCreated(Activity a,Bundle b){if(a.getClass().getName().equals("com.heytap.health.hrv.ui.detail.StressDetailActivity")&&enabled(HealthSyncConfig.HRV))refresh(a);}
    @Override public void onActivityResumed(Activity a){if(a.getClass().getName().equals("com.heytap.health.main.MainActivity"))refresh(null);}
    @Override public void onActivityStarted(Activity a){} @Override public void onActivityPaused(Activity a){} @Override public void onActivityStopped(Activity a){} @Override public void onActivityDestroyed(Activity a){} @Override public void onActivitySaveInstanceState(Activity a,Bundle b){}
    @Override public void close(){closed=true;worker.shutdownNow();main.removeCallbacksAndMessages(null);hooks.forEach(XposedInterface.HookHandle::unhook);hooks.clear();app.unregisterActivityLifecycleCallbacks(this);presence=null;}
}
