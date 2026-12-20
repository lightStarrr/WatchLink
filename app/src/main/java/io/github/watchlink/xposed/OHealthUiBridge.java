package io.github.watchlink.xposed;

import androidx.annotation.RequiresApi;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.healthsync.HealthSyncConfig;
import io.github.watchlink.healthsync.HostDatabase;
import java.lang.reflect.Field;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/** Native sleep cards receive honest supplements for unstaged naps and nightly breathing averages. */
@RequiresApi(34)
final class OHealthUiBridge implements AutoCloseable {
    private final XposedInterface module;
    private final ClassLoader loader;
    private final Context app;
    private final SharedPreferences settings;
    private final List<XposedInterface.HookHandle> handles=new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),r->{Thread t=new Thread(r,"WatchLink-health-ui-read");t.setDaemon(true);return t;},new ThreadPoolExecutor.DiscardOldestPolicy());
    private final Map<Object,Object> bindings=new WeakHashMap<>();
    private final Map<Object,List<Restore>> restores=new WeakHashMap<>();
    record WristPoint(long time,int value) {}
    record WristSnapshot(String account,List<WristPoint> points,List<WristPoint> body) {}
    private volatile boolean closed;
    private OHealthNativePanelBridge nativePanel;
    private OHealthWristPage wristPage;
    private OHealthEcgBridge ecgPage;
    private OHealthMetricCards metricCards;
    private OHealthHomeRefreshBridge homeRefresh;
    private OHealthDeviceBridge devicePage;
    private OHealthFeatureAccess featureAccess;
    private OHealthPhoneBridge phoneSources;
    private OHealthPhoneCards phoneCards;
    private OHealthNapBridge napCards;
    private HostUiStartupGuard startupGuard;
    private volatile boolean installing;
    boolean busy(){return installing;}
    private final Map<View,Boolean> activityNotes=new WeakHashMap<>();
    private final ThreadLocal<Boolean> scaleCard=ThreadLocal.withInitial(()->false);
    private volatile java.lang.reflect.Method accountGetter;
    private record Restore(TextView text,CharSequence value,int visibility,View row,int rowVisibility,View.OnClickListener click) {
        void restore() { text.setText(value); text.setVisibility(visibility); row.setVisibility(rowVisibility); row.setOnClickListener(click); }
    }
    private record Supplement(String account,String naps,int napCount,Integer breath,Integer hrv,Integer oxygen,long date) {}
    OHealthUiBridge(XposedInterface module,ClassLoader loader,Context app,SharedPreferences settings) {
        this.module=module; this.loader=loader; this.app=app; this.settings=settings; worker.allowCoreThreadTimeOut(true);
    }
    private boolean feature(String key){return !closed&&io.github.watchlink.healthsync.HealthSyncConfig.option(settings,HealthSyncConfig.ENABLED,false)&&io.github.watchlink.healthsync.HealthSyncConfig.option(settings,key,false);}
    synchronized void installEarly() {
        if (closed || nativePanel != null) return;
        phoneCards = new OHealthPhoneCards(module,loader,app,settings);
        try { phoneCards.installEarly(); }
        catch (Exception e) { phoneCards.close(); ProbeLog.info("HEALTH_SYNC_PHONE_CARDS_EARLY_UNAVAILABLE error="+e.getClass().getSimpleName()); }
        nativePanel = new OHealthNativePanelBridge(module,loader,app,settings);
        try { nativePanel.installEarly(); }
        catch (Throwable e) { nativePanel.unavailable(); ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_UNAVAILABLE error="+e.getClass().getSimpleName()); }
        ecgPage=new OHealthEcgBridge(module,loader,app,settings,this);
        try { ecgPage.installEarly(); }
        catch(Exception e) { ecgPage.close();ecgPage=null;ProbeLog.info("HEALTH_SYNC_ECG_EARLY_UNAVAILABLE error="+e.getClass().getSimpleName()); }
        metricCards=new OHealthMetricCards(module,loader,app,settings,this);
        try { metricCards.installEarly(); }
        catch(Exception e) { metricCards.close();metricCards=null;ProbeLog.info("HEALTH_SYNC_CARD_EARLY_UNAVAILABLE error="+e.getClass().getSimpleName()); }
    }
    String deviceAccount() throws Exception {
        Object current;
        if(accountGetter!=null)current=accountGetter.invoke(null);
        else {
            // 6.13.2: the wallet wrapper is absent. Ask the public host facade.
            Class<?> api=Class.forName("com.heytap.health.account.internal.IInternal",false,loader);
            Class<?> impl=Class.forName("com.heytap.health.account.impl.InternalImpl",false,loader);
            var getter=api.getMethod("getAccount");
            Class<?> type=getter.getReturnType();
            if(!api.isAssignableFrom(impl)||!type.getName().startsWith("com.heytap.health.account.impl.manager.")||
                    type.getMethod("getSsoid").getReturnType()!=String.class){
                ProbeLog.info("HEALTH_SYNC_DEVICE_EMPTY_NO_SYMBOL");throw new NoSuchMethodException();
            }
            current=getter.invoke(impl.getConstructor().newInstance());
        }
        String uid=(String)HostDatabase.call(current,"getSsoid");
        if(uid==null||uid.isBlank()||uid.equals("0")||uid.startsWith("com."))throw new IllegalStateException("OPPO_LOGIN_REQUIRED");
        return uid;
    }
    void install() {
        installing=true;
        try {
            if(closed)return;
            startupGuard=HostUiStartupGuard.open(app,settings,"OHEALTH_UI");
            if(!startupGuard.allowed())return;
            installEarly();
            Class<?> home=Class.forName("com.heytap.health.main.MainActivity",false,loader);
            handles.add(HealthSyncHooks.hook(module,home.getDeclaredMethod("onResume"),"healthsync.foreground").intercept(chain->{Object result=chain.proceed();if(!closed&&HealthSyncConfig.mask(settings)!=0)main.post(()->{if(!closed&&HealthSyncConfig.mask(settings)!=0)io.github.watchlink.healthsync.HealthSyncWake.send(app,true);});return result;}));
            var info=app.getApplicationInfo(); List<String> sources=new ArrayList<>(); sources.add(info.sourceDir);
            if(info.splitSourceDirs!=null) sources.addAll(List.of(info.splitSourceDirs));
            var symbols=OHealthSymbolResolver.resolve(new ApkSymbolCache(app,"ohealth_ui"),sources.toArray(String[]::new));
            // Device rendering must not depend on wallet/sleep symbols.
            devicePage=new OHealthDeviceBridge(module,loader,app,settings,this);
            try{devicePage.install(symbols);}catch(Exception e){devicePage.close();ProbeLog.info("HEALTH_SYNC_DEVICE_PAGE_UNAVAILABLE error="+e.getClass().getSimpleName());}
            try { phoneCards.install(symbols); }
            catch(Throwable e) { phoneCards.close(); ProbeLog.info("HEALTH_SYNC_PHONE_CARDS_UNAVAILABLE error="+e.getClass().getSimpleName()); }
            phoneSources=new OHealthPhoneBridge(module,loader,app,settings);
            try { phoneSources.install(symbols); }
            catch(Throwable e) { phoneSources.close(); ProbeLog.info("HEALTH_SYNC_PHONE_UNAVAILABLE error="+e.getClass().getSimpleName()); }
            try {
                String[] pull = Objects.requireNonNull(symbols.get("HomePullRefresh")).split("#");
                handles.add(HealthSyncHooks.hook(module,Class.forName(pull[0],false,loader).getDeclaredMethod(pull[1]),"healthsync.home.pull").intercept(chain->{
                    Object result=chain.proceed();
                    if(!closed&&HealthSyncConfig.mask(settings)!=0)main.post(()->{if(!closed&&HealthSyncConfig.mask(settings)!=0)io.github.watchlink.healthsync.HealthSyncWake.send(app,true);});
                    return result;
                }));
            } catch(Exception e) { ProbeLog.info("HEALTH_SYNC_PULL_UNAVAILABLE error="+e.getClass().getSimpleName()); }
            try { nativePanel.install(symbols); }
            catch (Throwable e) { nativePanel.unavailable(); ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_UNAVAILABLE error="+e.getClass().getSimpleName()); }
            String gps=symbols.get("SportGpsRead");if(gps!=null){String[] target=gps.split("#");
                java.lang.reflect.Method parse=Class.forName(target[0],false,loader).getDeclaredMethod(target[1],String.class,int.class,String.class,boolean.class,boolean.class);
                handles.add(HealthSyncHooks.hook(module,parse,"healthsync.workout.coordinate").intercept(chain->{
                    if(closed||!io.github.watchlink.healthsync.WorkoutTrack.GCJ_DEVICE.equals(chain.getArg(2)))return chain.proceed();
                    // Only the imported GCJ02 format: native Phone/version2 decoder preserves
                    // already-AMap coordinates and m/s. Stored source identity is unchanged.
                    Object[] args=chain.getArgs().toArray();args[1]=2;args[2]="Phone";return chain.proceed(args);
                }));
            }
            String[] accountSymbol=Objects.toString(symbols.get("UiAccount"),"").split("#");
            if(accountSymbol.length==2){
            accountGetter=Class.forName(accountSymbol[0],false,loader).getDeclaredMethod(accountSymbol[1]);
            napCards=new OHealthNapBridge(module,loader,app,settings,this);
            try {napCards.install(sources.toArray(String[]::new),accountGetter);}
            catch(Exception | LinkageError e){napCards.unavailable(e);}
            }
            // The native day card only opens composition details for rendering categories 2/3.
            // mm.j already infers category 3 for a non-empty modern bodyCompositionDetail.
            // Apply that same presentation rule to our records; the stored/cloud source stays unset.
            try {
            Class<?> dayCard=Class.forName("com.heytap.health.bodyfat.ui.frg.BodyfatDayFragment",false,loader);
            Class<?>[] parameters={ArrayList.class,List.class,int.class,int.class,
                    Class.forName("com.heytap.databaseengine.model.weight.FamilyMemberInfo",false,loader),
                    Class.forName("kotlin.jvm.functions.Function1",false,loader),Class.forName("androidx.compose.runtime.Composer",false,loader),int.class};
            var candidates=Arrays.stream(dayCard.getDeclaredMethods()).filter(m->Arrays.equals(m.getParameterTypes(),parameters)).toList();
            if(candidates.size()==2)for(var candidate:candidates)handles.add(HealthSyncHooks.hook(module,candidate,"healthsync.scale.card."+candidate.getName()).intercept(chain->{
                boolean prior=scaleCard.get();scaleCard.set(true);
                try{return chain.proceed();}finally{if(prior)scaleCard.set(true);else scaleCard.remove();}
            }));
            ProbeLog.info("HEALTH_SYNC_SCALE_UI_READY cards="+candidates.size());
            Class<?> weight=Class.forName("com.heytap.databaseengine.model.weight.WeightBodyFat",false,loader);
            handles.add(HealthSyncHooks.hook(module,weight.getDeclaredMethod("getSource"),"healthsync.scale.presentation").intercept(chain->{
                Object result=chain.proceed(),row=chain.getThisObject();
                if(result==null&&!closed&&scaleCard.get()&&feature(HealthSyncConfig.SCALE)) {
                    try {
                    String source=(String)HostDatabase.call(row,"getDeviceUniqueId");
                    if(source!=null&&source.matches("WatchLink:[0-9a-f]{64}")&&account().equals(HostDatabase.call(row,"getSsoid"))
                            &&account().equals(HostDatabase.call(row,"getUserTagId"))) {
                        String detail=(String)HostDatabase.call(row,"getBodyCompositionDetail");
                        if(detail!=null&&detail.contains("\"bodyComposition\""))return Integer.valueOf(3);
                    }
                    } catch(Exception ignored) { /* Keep native rendering if the account is changing. */ }
                }
                return result;
            }));
            }catch(Exception e){ProbeLog.info("HEALTH_SYNC_SCALE_UI_UNAVAILABLE error="+e.getClass().getSimpleName());}
            try {
            Class<?> bean=Class.forName("com.heytap.health.sleep.bean.SleepDayBean",false,loader);
            for(var entry:symbols.entrySet()) {
                if(!entry.getKey().equals("SleepSignsCard")&&!entry.getKey().equals("SleepDayViewPageCard"))continue;
                String[] symbol=entry.getValue().split("#");
                var method=Class.forName(symbol[0],false,loader).getDeclaredMethod(symbol[1],bean);
                boolean signs=entry.getKey().equals("SleepSignsCard");
                handles.add(HealthSyncHooks.hook(module,method,"healthsync.sleep."+entry.getKey()).intercept(chain->{
                    Object card=chain.getThisObject(), value=chain.getArg(0), token=new Object();
                    restore(card); bindings.put(card,token);
                    Object result=chain.proceed();
                    if(!closed && feature(HealthSyncConfig.SLEEP) && !family(card)) {
                        long date=((Number)HostDatabase.call(value,"getCurDayEndTime")).longValue();
                        View root=find(card,signs?"rvBreathRate":"tv_from_phone");
                        if(root!=null) worker.execute(()-> {
                            try {
                                Supplement supplement=load(date);
                                root.post(()-> { if(!closed && bindings.get(card)==token && root.isAttachedToWindow()
                                        && feature(HealthSyncConfig.SLEEP)) {
                                    try { if(supplement.account().equals(account()))paint(card,signs,supplement); } catch(Exception ignored) {}
                                } });
                            } catch(Throwable e) { Throwable cause=e; while(cause.getCause()!=null)cause=cause.getCause();
                                ProbeLog.info("HEALTH_SYNC_UI_READ_FAILED error="+cause.getClass().getSimpleName()+" at="+(cause.getStackTrace().length>0?cause.getStackTrace()[0]:"unknown")); }
                        });
                    }
                    return result;
                }));
            }
            }catch(Exception e){ProbeLog.info("HEALTH_SYNC_SLEEP_UI_UNAVAILABLE error="+e.getClass().getSimpleName());}
            OHealthWristPage page=new OHealthWristPage(module,loader,app,settings,this);
            try {page.install(symbols);wristPage=page;}catch(Exception e){page.close();ProbeLog.info("HEALTH_SYNC_WRIST_PAGE_UNAVAILABLE error="+e.getClass().getSimpleName());}
            OHealthEcgBridge ecg=ecgPage!=null?ecgPage:new OHealthEcgBridge(module,loader,app,settings,this);
            try{ecg.install();ecgPage=ecg;}catch(Exception e){ecg.close();ProbeLog.info("HEALTH_SYNC_ECG_UI_UNAVAILABLE error="+e.getClass().getSimpleName());}
            if(metricCards==null)metricCards=new OHealthMetricCards(module,loader,app,settings,this);
            try{metricCards.install(symbols);}catch(Exception e){metricCards.close();ProbeLog.info("HEALTH_SYNC_METRIC_CARDS_UNAVAILABLE error="+e.getClass().getSimpleName());}
            homeRefresh=new OHealthHomeRefreshBridge(module,loader,app,metricCards,()->{if(featureAccess!=null)featureAccess.invalidate();});
            try{homeRefresh.install(symbols);}catch(Exception e){homeRefresh.close();ProbeLog.info("HEALTH_SYNC_HOME_REFRESH_UNAVAILABLE error="+e.getClass().getSimpleName());}
            featureAccess=new OHealthFeatureAccess(module,loader,app,settings,this);
            try{featureAccess.install(symbols);}catch(Exception e){featureAccess.close();ProbeLog.info("HEALTH_SYNC_CAPABILITY_UNAVAILABLE error="+e.getClass().getSimpleName());}
            try{installActivityNotes();}catch(Exception e){ProbeLog.info("HEALTH_SYNC_ACTIVITY_NOTE_UNAVAILABLE error="+e.getClass().getSimpleName());}
            ProbeLog.info("HEALTH_SYNC_UI_READY");
        } catch(Throwable e) { if(nativePanel!=null)nativePanel.unavailable(); Throwable c=e;while(c.getCause()!=null)c=c.getCause();ProbeLog.info("HEALTH_SYNC_UI_UNAVAILABLE error="+c.getClass().getSimpleName()); }
        finally {if(startupGuard!=null&&!closed)startupGuard.installed();installing=false;if(closed)close();}
    }
    private void installActivityNotes() throws Exception {
        for(String name:List.of("com.heytap.health.step.detail.ui.stephistory2.fragment.StepDetailDayFrag","com.heytap.health.daily.ui.fragment.DailyConsumptionDayFrag")) {
            handles.add(HealthSyncHooks.hook(module,Class.forName(name,false,loader).getDeclaredMethod("initView",View.class),"healthsync.activity.note."+name).intercept(chain->{
                Object result=chain.proceed();Object fragment=chain.getThisObject();View root=(View)chain.getArg(0);
                if(!closed&&root!=null&&feature(HealthSyncConfig.ACTIVITY)) {
                    android.app.Activity activity=(android.app.Activity)HostDatabase.call(fragment,"getActivity");
                    if(activity!=null&&activity.getIntent().getSerializableExtra("ARGUMENT_MORE_DATA_DETAIL")==null)worker.execute(()->{
                        try {String uid=account();boolean present=false;long until=System.currentTimeMillis();
                            for(Object row:read(1001,until-7L*86400000,until,uid)) {
                                String source=(String)HostDatabase.call(row,"getDeviceUniqueId");
                                if(source!=null&&source.matches("WatchLink:[0-9a-f]{64}")&&uid.equals(HostDatabase.call(row,"getSsoid"))){present=true;break;}
                            }
                            if(present)root.post(()->{try{
                                if(closed||!root.isAttachedToWindow()||!uid.equals(account())||!feature(HealthSyncConfig.ACTIVITY))return;
                                String id=name.contains("StepDetail")?"stat_recycle_view":"recycler_view";
                                View target=root.findViewById(app.getResources().getIdentifier(id,"id",app.getPackageName()));
                                if(target==null)return;View branch=target;android.view.ViewParent parent=target.getParent();
                                while(parent instanceof View view&&!(parent instanceof android.widget.LinearLayout)){branch=view;parent=parent.getParent();}
                                if(!(parent instanceof android.widget.LinearLayout container)){ProbeLog.info("HEALTH_SYNC_ACTIVITY_NOTE_LAYOUT_UNAVAILABLE");return;}
                                if(container.findViewWithTag("WatchLinkActivityNote")!=null)return;
                                TextView note=new TextView(activity);note.setTag("WatchLinkActivityNote");note.setText("华为同步：曲线展示已有分钟明细，日总量保留华为汇总。缺失时段不补点，明细之和可能低于总量。");note.setTextSize(13);
                                int pad=Math.round(16*activity.getResources().getDisplayMetrics().density);note.setPadding(pad,pad,pad,pad);container.addView(note,container.indexOfChild(branch),new android.widget.LinearLayout.LayoutParams(-1,-2));activityNotes.put(note,true);
                                ProbeLog.info("HEALTH_SYNC_ACTIVITY_NOTE_VISIBLE");
                            }catch(Exception ignored){}});
                        }catch(Exception e){ProbeLog.info("HEALTH_SYNC_ACTIVITY_NOTE_READ_FAILED error="+e.getClass().getSimpleName());}
                    });
                }
                return result;
            }));
        }
    }
    boolean hasNightWrist()throws Exception {
        String uid=account();for(Object r:read(1064,System.currentTimeMillis()-366L*86400000,System.currentTimeMillis(),uid))
            if(uid.equals(HostDatabase.call(r,"getSsoid"))&&number(r,"getDayBaseLineWristTemperature")>0&&number(r,"getWristTemperature")>0)return true;
        return false;
    }
    WristSnapshot loadWrist() throws Exception {
        String uid=account();long until=System.currentTimeMillis();List<WristPoint> points=new ArrayList<>();
        for(Object row:read(1063,until-366L*86400000,until,uid)) {
            String source=(String)HostDatabase.call(row,"getDataClient");
            if(source==null||!source.matches("WatchLink:[0-9a-f]{64}")||!uid.equals(HostDatabase.call(row,"getSsoid")))continue;
            int value=(int)number(row,"getValue");
            if(value>=2000&&value<=4200&&number(row,"getBaseLine")==0&&number(row,"getConfidence")==0)
                points.add(new WristPoint(number(row,"getStartTimestamp"),value));
        }
        points.sort(Comparator.comparingLong(WristPoint::time));
        if(!uid.equals(account()))throw new IllegalStateException("OPPO_ACCOUNT_CHANGED");
        List<WristPoint> body=new ArrayList<>();
        try(var store=new io.github.watchlink.healthsync.BodyTemperatureStore(app)) {for(var p:store.read(uid,until-366L*86400000,until))body.add(new WristPoint(p.time(),p.value()));}
        if(!uid.equals(account()))throw new IllegalStateException("OPPO_ACCOUNT_CHANGED");
        return new WristSnapshot(uid,List.copyOf(points),List.copyOf(body));
    }
    void clearWristExtras(View root) {
        Set<Integer> keep=new HashSet<>();for(String id:List.of("tv_title","tv_content","tv_notice"))keep.add(app.getResources().getIdentifier(id,"id",app.getPackageName()));
        clearWristText(root,keep);
        for(String id:List.of("frame_layout","view_cus_bg")){View v=root.findViewById(app.getResources().getIdentifier(id,"id",app.getPackageName()));if(v!=null)v.setVisibility(View.GONE);}
    }
    private void clearWristText(View v,Set<Integer> keep){if(v instanceof TextView&&!keep.contains(v.getId()))v.setVisibility(View.GONE);if(v instanceof android.view.ViewGroup g)for(int i=0;i<g.getChildCount();i++)clearWristText(g.getChildAt(i),keep);}
    View commonCard(Object card) throws Exception {
        for(Class<?> c=card.getClass();c!=null;c=c.getSuperclass())for(Field f:c.getDeclaredFields())
            if(f.getType().getName().equals("com.heytap.health.main.card.common.HealthCommonCardView")) {f.setAccessible(true);return (View)f.get(card);}
        return null;
    }
    boolean family(Object card) throws Exception {
        Class<?> fragment=Class.forName("com.heytap.health.sleep.day.SleepHistoryDayFragment",false,loader);
        boolean found=false;
        for(Class<?> c=card.getClass();c!=null;c=c.getSuperclass()) for(Field f:c.getDeclaredFields()) {
            if(java.lang.reflect.Modifier.isStatic(f.getModifiers())||f.getType().isPrimitive())continue;
            f.setAccessible(true); Object value=f.get(card);
            if(fragment.isInstance(value)) { found=true; if(HostDatabase.call(value,"getLazyGetFamilyConfig")!=null)return true; }
        }
        return !found;
    }
    String account() throws Exception {
        // 6.13.2 removed the wallet account helper; reuse the public host facade fallback.
        if(accountGetter==null)return deviceAccount();
        Object current=accountGetter.invoke(null);
        if(current==null)return deviceAccount();
        String uid=(String)HostDatabase.call(current,"getSsoid");
        if(uid==null||uid.isBlank()||uid.equals("0")||uid.startsWith("com.")) throw new IllegalStateException("OPPO_LOGIN_REQUIRED");
        return uid;
    }
    List<?> read(int table,long start,long end,String account) throws Exception {return read(table,start,end,account,table==1074);}
    List<?> readAllHrv(long start,long end,String account)throws Exception{return read(1074,start,end,account,false);}
    List<?> readEcg(long time,String account,String recordId)throws Exception{return read(1012,time,time,account,false,recordId);}
    private List<?> read(int table,long start,long end,String account,boolean sleepSources) throws Exception {
        return read(table,start,end,account,sleepSources,null);
    }
    List<?> readLatest(int table,String account)throws Exception { return read(table,0,System.currentTimeMillis(),account,false,null,true); }
    private List<?> read(int table,long start,long end,String account,boolean sleepSources,String recordId) throws Exception {return read(table,start,end,account,sleepSources,recordId,false);}
    private List<?> read(int table,long start,long end,String account,boolean sleepSources,String recordId,boolean latest) throws Exception {
        Class<?> option=Class.forName("com.heytap.databaseengine.option.DataReadOption",false,loader);
        Object request=option.getConstructor().newInstance();
        HostDatabase.call(request,"setSsoid",new Class<?>[]{String.class},account);
        HostDatabase.call(request,"setStartTime",new Class<?>[]{long.class},start);
        HostDatabase.call(request,"setEndTime",new Class<?>[]{long.class},end);
        HostDatabase.call(request,"setDataTable",new Class<?>[]{int.class},table);
        HostDatabase.call(request,"setGroupUnitType",new Class<?>[]{int.class},0);
        if(latest){
            HostDatabase.call(request,"setCount",new Class<?>[]{int.class},1);
            HostDatabase.call(request,"setSortOrder",new Class<?>[]{int.class},1);
            HostDatabase.call(request,"setDataReadType",new Class<?>[]{String.class},"one_day_or_one_data");
        }
        if(recordId!=null)HostDatabase.call(request,"setDataId",new Class<?>[]{String.class},recordId);
        if(table==1074){
            // The raw DAO excludes records without a stress state. Use the native daily
            // query with an account/source-bound filter and a separate group per device.
            HostDatabase.call(request,"setGroupUnitType",new Class<?>[]{int.class},4);
            HostDatabase.call(request,"setReadHealthDataType",new Class<?>[]{int.class},sleepSources?OHealthHrvBridge.READ_IMPORTED_SLEEP_HRV:OHealthHrvBridge.READ_IMPORTED_HRV);
        }
        // Native 103 reads one source-identifiable row per device with steps in this window.
        // one_day_or_one_data silently replaces the supplied date range with an older day.
        if(table==1001)HostDatabase.call(request,"setAggregateType",new Class<?>[]{int.class},103);
        Object api=Class.forName("com.heytap.databaseengine.api.SportHealthDataAPI",false,loader).getMethod("getInstance").invoke(null);
        Object result=HostDatabase.call(api,"readSportHealthData",new Class<?>[]{option},request);
        result=HostDatabase.call(result,"timeout",new Class<?>[]{long.class,TimeUnit.class},10L,TimeUnit.SECONDS);
        result=HostDatabase.call(result,"blockingFirst");
        int error=((Number)HostDatabase.call(result,"getErrorCode")).intValue();if(error==101005)return List.of();if(error!=0){ProbeLog.info("HEALTH_SYNC_UI_NATIVE_READ_FAILED table="+table+" code="+error);throw new IllegalStateException("OPPO_READ_FAILED");}
        Object rows=HostDatabase.call(result,"getObj"); return rows instanceof List<?> list?list:List.of();
    }
    private Supplement load(long date) throws Exception {
        String uid=account(); Object day=null;
        for(Object row:read(1052,date,date,uid)) {
            String device=(String)HostDatabase.call(row,"getDeviceUniqueId");
            if(device!=null&&device.matches("WatchLink:[0-9a-f]{64}") && uid.equals(HostDatabase.call(row,"getSsoid"))) {
                if(day!=null) throw new IllegalStateException("SLEEP_DAY_AMBIGUOUS"); day=row;
            }
        }
        if(day==null)return new Supplement(uid,"",0,null,null,null,0);
        String device=(String)HostDatabase.call(day,"getDeviceUniqueId");
        StringBuilder naps=new StringBuilder(); int count=0;
        for(Object part:(List<?>)HostDatabase.call(day,"getSleepDayFrgDataList")) {
            long total=number(part,"getTotalSleepTime"),known=number(part,"getTotalDeepSleepTime")+number(part,"getTotalLightlySleepTime")+number(part,"getTotalREMSleepTime");
            if(total<=known)continue;
            if(naps.length()>0)naps.append('\n');
            naps.append(time(number(part,"getSleepInTime"))).append("–").append(time(number(part,"getSleepOutTime")))
                    .append("：").append(total-known).append(" 分钟（未分期）"); count++;
        }
        Object mainSleep=HostDatabase.call(day,"getSleepMainData");
        long end=mainSleep==null?number(day,"getSleepOutTime"):number(mainSleep,"getSleepOutTime");
        Integer breath=null,oxygen=null;
        for(Object row:read(1049,date-24L*3600000,date,uid)) if(device.equals(HostDatabase.call(row,"getDeviceUniqueId"))
                && number(row,"getDataTimestamp")==end) {
            Object oxygenValue=HostDatabase.call(row,"getAvgSleepSpo2");
            if(oxygenValue instanceof Number n&&n.intValue()>0&&n.intValue()<=100)oxygen=n.intValue();
            Object value=HostDatabase.call(row,"getBasalBreathe");
            if(value instanceof Number n && n.intValue()>=60 && n.intValue()<=500) breath=n.intValue();
        }
        if(!uid.equals(account())) throw new IllegalStateException("OPPO_ACCOUNT_CHANGED");
        Integer hrv=feature(HealthSyncConfig.HRV)?0:null;
        for(Object row:read(1074,date-24L*3600000,date,uid))if(device.equals(HostDatabase.call(row,"getDataClient"))&&number(row,"getDate")==number(day,"getDate")) {
            int average=(int)number(row,"getAvgSleepHrv");if(average>0&&average<=200)hrv=average;
        }
        return new Supplement(uid,naps.toString(),count,breath,hrv,oxygen,date);
    }
    private void paint(Object card,boolean signs,Supplement value) {
        try {
            if(signs&&value.date()>0) {
                TextView label=(TextView)find(card,"tvDatumHeartRateTitle");
                if(label!=null){remember(card,label,label);label.setText("睡眠平均心率");}
            }
            if(signs&&value.oxygen()!=null) {
                View row=find(card,"rvAverageSpo2");TextView text=(TextView)find(card,"tvAverageSpo2Value");
                if(row!=null&&text!=null){remember(card,text,row);text.setText(value.oxygen()+"%");text.setVisibility(View.VISIBLE);row.setVisibility(View.VISIBLE);}
            }
            if(signs && feature(HealthSyncConfig.HRV) && value.hrv()!=null) {
                View row=find(card,"rvHrv"); TextView text=(TextView)find(card,"tvHrvValue");
                if(row!=null&&text!=null) {
                    remember(card,text,row); text.setText(value.hrv()>0?value.hrv()+" 毫秒":"查看全天 HRV");
                    List<TextView> labels=new ArrayList<>(); collectLabels(row,text,labels);
                    if(labels.size()==1) { TextView label=labels.get(0); remember(card,label,label); label.setText(value.hrv()>0?"睡眠 HRV":"全天 HRV"); }
                    text.setVisibility(View.VISIBLE); row.setVisibility(View.VISIBLE);
                    row.setOnClickListener(v->{
                        try {
                            if(!value.account().equals(account())||!feature(HealthSyncConfig.HRV))return;
                            android.content.Intent intent=new android.content.Intent().setClassName(app.getPackageName(),
                                    "com.heytap.health.hrv.hrv.HrvHistoryActivity");
                            // Keep the selected sleep date, but open the native all-day HRV chart.
                            intent.putExtra("allDay",true).putExtra("currentDayTime",value.date());
                            v.getContext().startActivity(intent);
                        } catch(Exception e) { ProbeLog.info("HEALTH_SYNC_HRV_OPEN_FAILED error="+e.getClass().getSimpleName()); }
                    });
                    ProbeLog.info("HEALTH_SYNC_UI_HRV_VISIBLE");
                }
            }
            if(signs && value.breath()!=null) {
                View row=find(card,"rvBreathRate"); TextView text=(TextView)find(card,"tvBreathRateValue");
                if(row==null||text==null)return;
                remember(card,text,row);
                String average=String.format(Locale.getDefault(),"%.1f",value.breath()/10.0);
                text.setText("平均 "+average+" 次/分"); text.setVisibility(View.VISIBLE); row.setVisibility(View.VISIBLE);
                row.setOnClickListener(v->new AlertDialog.Builder(v.getContext()).setTitle("睡眠平均呼吸率")
                        .setMessage(average+" 次/分钟\n\n华为运动健康提供的整晚平均值；没有逐分钟明细。")
                        .setPositiveButton("完成",null).show());
                ProbeLog.info("HEALTH_SYNC_UI_AVERAGE_VISIBLE");
            } else if(!signs && value.napCount()>0) {
                TextView text=(TextView)find(card,"tv_from_phone"); if(text==null)return;
                remember(card,text,text); text.setText("另有未分期小睡 "+value.napCount()+" 段 · 查看时长"); text.setVisibility(View.VISIBLE);
                text.setOnClickListener(v->new AlertDialog.Builder(v.getContext()).setTitle("未分期小睡")
                        .setMessage(value.naps()+"\n\n这些记录计入睡眠日汇总，不填充为浅睡或其他分期。")
                        .setPositiveButton("完成",null).show());
                ProbeLog.info("HEALTH_SYNC_UI_NAPS_VISIBLE count="+value.napCount());
            }
        } catch(Exception e) { ProbeLog.info("HEALTH_SYNC_UI_BIND_FAILED error="+e.getClass().getSimpleName()); }
    }
    private void collectLabels(View view,TextView value,List<TextView> result) {
        if(view instanceof TextView text && text!=value && text.getText().length()>0) result.add(text);
        if(view instanceof android.view.ViewGroup group)for(int i=0;i<group.getChildCount();i++)collectLabels(group.getChildAt(i),value,result);
    }
    private void remember(Object card,TextView text,View row) throws Exception {
        Field info=View.class.getDeclaredField("mListenerInfo"); info.setAccessible(true); Object listeners=info.get(row);
        View.OnClickListener click=null;
        if(listeners!=null) { Field f=listeners.getClass().getDeclaredField("mOnClickListener"); f.setAccessible(true); click=(View.OnClickListener)f.get(listeners); }
        restores.computeIfAbsent(card,k->new ArrayList<>()).add(new Restore(text,text.getText(),text.getVisibility(),row,row.getVisibility(),click));
    }
    private void restore(Object card) { var old=restores.remove(card); if(old!=null)for(var r:old)r.restore(); }
    View find(Object card,String name) throws Exception {
        int id=app.getResources().getIdentifier(name,"id",app.getPackageName()); if(id==0)return null;
        for(Class<?> c=card.getClass();c!=null;c=c.getSuperclass()) for(Field f:c.getDeclaredFields()) if(View.class.isAssignableFrom(f.getType())) {
            f.setAccessible(true); View root=(View)f.get(card); if(root!=null) { View v=root.findViewById(id); if(v!=null)return v; }
        }
        return null;
    }
    private static long number(Object row,String method) throws Exception { return ((Number)HostDatabase.call(row,method)).longValue(); }
    private static String time(long time) { return DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())); }
    @Override public void close() {
        closed=true;
        if(startupGuard!=null)startupGuard.close();
        if(phoneSources!=null)phoneSources.close();
        if(phoneCards!=null)phoneCards.close();
        if(napCards!=null)napCards.close();
        closed=true;if(nativePanel!=null)nativePanel.close();if(homeRefresh!=null)homeRefresh.close();if(featureAccess!=null)featureAccess.close();if(devicePage!=null)devicePage.close();if(metricCards!=null)metricCards.close(); if(wristPage!=null)wristPage.close(); if(ecgPage!=null)ecgPage.close(); worker.shutdownNow(); for(var h:handles)h.unhook(); handles.clear();
        main.post(()-> { for(var card:new ArrayList<>(restores.keySet()))restore(card); bindings.clear(); for(View note:new ArrayList<>(activityNotes.keySet()))if(note.getParent() instanceof android.view.ViewGroup group)group.removeView(note);activityNotes.clear(); });
    }
}
