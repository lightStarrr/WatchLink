package io.github.watchlink.xposed;

import android.content.*;
import android.app.AlertDialog;
import android.net.Uri;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.setup.SettingsPageRoute;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.*;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.healthsync.*;
import java.lang.reflect.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/** Projects into the original Devices tab adapter, DeviceInfoItem and WatchView.
 * Only the controller's in-memory UI set changes. No pairing registry, BLE manager,
 * notification service or WatchProvider receives this device. Its opaque UI ID is
 * not a Bluetooth address and cannot produce a second MyDevices export. */
@RequiresApi(34)
final class OHealthDeviceBridge implements AutoCloseable {
    private static final String CONTROLLER="com.heytap.health.device.tab.controller.DeviceTabAdapterController";
    private static final String INFO="com.heytap.health.devicemanager.processor.bean.UserDeviceInfo";
    private static final String HEADER="com.heytap.health.device.tab.itemview.wearable.DeviceInfoItem";
    private static final Set<String> VISIBLE=Set.of("tab_DeviceInfoItem","tab_MenuSportHealthView","tab_MenuNotificationItem","tab_MenuIWatchFluidItem","tab_MenuClockView","tab_MenuSleepItem","tab_MenuMoreView");
    private final XposedInterface module;
    private final ClassLoader loader;
    private final Context app;
    private final SharedPreferences settings;
    private final OHealthUiBridge owner;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final List<XposedInterface.HookHandle> hooks=new CopyOnWriteArrayList<>();
    private final Map<Object,State> controllers=new WeakHashMap<>();
    private final Map<Object,View> itemRoots=new WeakHashMap<>();
    private final Map<View,DeviceViewState> originals=new WeakHashMap<>();
    private final Map<ImageView,Bitmap> paintedBitmaps=new WeakHashMap<>();
    private Map<String,String> resolved;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),r->{Thread t=new Thread(r,"WatchLink-native-device");t.setDaemon(true);return t;},new ThreadPoolExecutor.DiscardOldestPolicy());
    private volatile boolean closed,ready;
    private final SharedPreferences.OnSharedPreferenceChangeListener imageListener=(prefs,key)->{
        if(key==null||io.github.watchlink.appearance.WatchImageConfig.KEY.equals(key))main.post(()->{
            if(!enabled())return;
            for(var entry:new ArrayList<>(controllers.entrySet())){entry.getValue().requested=0;request(entry.getKey());}
        });
    };
    private Snapshot latest;
    private Class<?> controllerType,infoType;
    private OHealthDeviceBattery nativeBattery;
    private Constructor<?> wrapper;
    private Method refresh,selected,itemHide,itemShow;
    private Field itemGroup;private Object synergyGroup,moreGroup;
    private final Map<Object,Object> originalGroups=new WeakHashMap<>();
    private Field itemData;private Object unit;
    private Object selfEvent;
    private Field devices,selectedId;
    private record Snapshot(String account, Bundle data, byte[] imageBytes, Bitmap image, long readAt) {
        boolean fresh() { return SystemClock.elapsedRealtime() - readAt < 60_000; }
    }
    private static final class State {Object event,info,wrapper;Snapshot snapshot;long requested;boolean pending,attempted;String id,previousSelection;}
    OHealthDeviceBridge(XposedInterface m,ClassLoader l,Context a,SharedPreferences s,OHealthUiBridge o){module=m;loader=l;app=a;settings=s;owner=o;worker.allowCoreThreadTimeOut(true);}
    private boolean enabled(){return ready&&!closed&&io.github.watchlink.healthsync.HealthSyncConfig.option(settings,HealthSyncConfig.DEVICE,false);}
    private boolean valid(State state){try{return enabled()&&state!=null&&state.snapshot!=null&&state.snapshot.fresh()&&state.snapshot.account.equals(owner.deviceAccount());}catch(Exception e){return false;}}

    void install(Map<String,String> symbols)throws Exception {
        // Do not expose an unhooked native hardware action after partial resolution.
        Set<String> verified=new HashSet<>();
        for(String tag:OHealthSymbolResolver.DEVICE_TAGS){verified.add(Objects.requireNonNull(symbols.get("DeviceMenu:"+tag),tag));if(!tag.equals("DeviceInfoItem"))Objects.requireNonNull(symbols.get("DeviceIcon:"+tag),tag);}
        if(verified.size()!=OHealthSymbolResolver.DEVICE_TAGS.size())throw new IllegalStateException("DEVICE_MENU_CONTRACT");
        controllerType=Class.forName(CONTROLLER,false,loader);infoType=Class.forName(INFO,false,loader);
        nativeBattery=new OHealthDeviceBattery(loader,symbols,infoType);
        String[] ref=Objects.requireNonNull(symbols.get("DeviceRefresh")).split("#");
        refresh=Arrays.stream(controllerType.getDeclaredMethods()).filter(m->m.getName().equals(ref[1])&&m.getParameterCount()==1&&m.getReturnType()==void.class).findFirst().orElseThrow();
        Class<?> event=refresh.getParameterTypes()[0];
        selfEvent=Class.forName(Objects.requireNonNull(symbols.get("DeviceSelfEvent")),false,loader).getField("INSTANCE").get(null);
        String[] show=Objects.requireNonNull(symbols.get("DeviceItemShow")).split("#"),hide=Objects.requireNonNull(symbols.get("DeviceItemHide")).split("#");Class<?> base=Class.forName(show[0],false,loader);itemHide=base.getDeclaredMethod(hide[1]);
        itemShow=base.getDeclaredMethod(show[1]);itemData=uniqueField(base,f->f.getType()==Object.class&&!Modifier.isStatic(f.getModifiers()));unit=Class.forName("kotlin.Unit",false,loader).getField("INSTANCE").get(null);
        Class<?> metadata=Class.forName(Objects.requireNonNull(symbols.get("DeviceItemMetadata")),false,loader);
        itemGroup=uniqueField(base,f->f.getType()==metadata);
        synergyGroup=metadata.getConstructor(String.class).newInstance("WatchLinkSynergy");
        moreGroup=metadata.getConstructor(String.class).newInstance("WatchLinkMore");
        resolved=symbols;
        // Async promotional callbacks can request display without going through refresh.
        hooks.add(HealthSyncHooks.hook(module,itemShow,"healthsync.device.native.show").intercept(chain->{
            Object item=chain.getThisObject();if((selectedState(item)!=null&&!VISIBLE.contains(tag(item))) || waitingForDevice(item))return null;
            return chain.proceed();
        }));
        hooks.add(HealthSyncHooks.hook(module,uniqueMethod(base,void.class,event),"healthsync.device.native.itemRefresh").intercept(chain->{Object item=chain.getThisObject();State state=selectedState(item);if(state==null){restoreItem(item);return chain.proceed();}
            String tag=tag(item);if(!VISIBLE.contains(tag)){itemHide.invoke(item);return null;}
            if(!originalGroups.containsKey(item))originalGroups.put(item,itemGroup.get(item));
            if(!tag.equals("tab_DeviceInfoItem"))itemGroup.set(item,tag.equals("tab_MenuMoreView")?moreGroup:synergyGroup);
            itemData.set(item,unit);
            View root=itemRoots.get(item);String shortTag=tag.length()>4?tag.substring(4):"";
            // Repaint already-attached projected items in-place to avoid RecyclerView
            // change animations that briefly hide and recreate the watch image and title.
            if(root!=null&&root.isAttachedToWindow()&&!shortTag.equals("MenuKeepAliveView")&&!shortTag.equals("MenuWechatSettingView")){
                originals.computeIfAbsent(root,v->{try{return new DeviceViewState(v);}catch(Exception e){throw new IllegalStateException(e);}});
                if(item.getClass().getName().equals(HEADER))paintHeader(root,state);else paintMenu(root,state,shortTag);
                return null;
            }
            itemShow.invoke(item);return null;}));
        wrapper=Class.forName(Objects.requireNonNull(symbols.get("DeviceWrapper")),false,loader).getConstructor(infoType);
        devices=uniqueField(controllerType,f->f.getType().getName().equals("com.heytap.health.devicemanager.lock.LockSortTreeSet"));
        // 6.13.2: l() -> n() -> E(u). A, C and D are unrelated mutable strings.
        boolean v61302=app.getPackageManager().getPackageInfo(app.getPackageName(),0).getLongVersionCode()==6130200L;
        selectedId=uniqueField(controllerType,f->f.getType()==String.class&&!Modifier.isFinal(f.getModifiers())&&!Modifier.isStatic(f.getModifiers())&&(!v61302||f.getName().equals("u")));
        selected=uniqueMethod(controllerType,infoType);
        hooks.add(HealthSyncHooks.hook(module,refresh,"healthsync.device.native.refresh").intercept(chain->{
            Object controller=chain.getThisObject();State state=controllers.computeIfAbsent(controller,k->new State());state.event=chain.getArg(0);
            if(enabled()&&state.snapshot==null&&latest!=null&&latest.fresh())try{if(latest.account.equals(owner.deviceAccount()))state.snapshot=latest;}catch(Exception ignored){}
            try{if(valid(state)){project(controller,state);if(selected.invoke(controller)==state.info&&hasAttachedHeader(controller)){repaintAttached(controller,state);return null;}}else{detach(controller,state);if(enabled())request(controller);if(state.pending&&!state.attempted&&selected.invoke(controller)==null)return null;}}catch(Exception e){failure("PROJECT",e);}
            return chain.proceed();
        }));
        hooks.add(HealthSyncHooks.hook(module,uniqueMethod(controllerType,boolean.class,infoType),"healthsync.device.native.support").intercept(chain->{State state=controllers.get(chain.getThisObject());return valid(state)&&state.info==chain.getArg(0)?false:chain.proceed();}));
        hooks.add(HealthSyncHooks.hook(module,uniqueMethod(controllerType,void.class,infoType,String.class),"healthsync.device.native.noConnect").intercept(chain->{State state=controllers.get(chain.getThisObject());return state!=null&&state.info==chain.getArg(0)?null:chain.proceed();}));
        Class<?> fragment=Class.forName("com.heytap.health.device.tab.NewDeviceFragment",false,loader);
        Field controller=uniqueField(fragment,f->f.getType()==controllerType);
        String resumeName=Objects.requireNonNull(symbols.get("DeviceResumeWork")).split("#")[1];
        hooks.add(HealthSyncHooks.hook(module,fragment.getDeclaredMethod(resumeName),"healthsync.device.native.resumeWork").intercept(chain->{
            Object target=controller.get(chain.getThisObject());State state=controllers.get(target);
            if(valid(state)&&selected.invoke(target)==state.info&&hasAttachedHeader(target))return null;
            return chain.proceed();
        }));
        for(String name:List.of("onResume","onViewCreated")){
            Method method=name.equals("onResume")?fragment.getDeclaredMethod(name):fragment.getDeclaredMethod(name,View.class,Bundle.class);
            hooks.add(HealthSyncHooks.hook(module,method,"healthsync.device.native."+name).intercept(chain->{Object result=chain.proceed();Object target=controller.get(chain.getThisObject());if(target!=null){
                State state=controllers.get(target);
                request(target);
                if(state!=null){if(valid(state)&&hasAttachedHeader(target))repaintAttached(target,state);else refresh(target,state);}
            }return result;}));
        }
        Set<Method> binds=new HashSet<>(),inits=new HashSet<>();
        for(String name:Objects.requireNonNull(symbols.get("DeviceItems")).split(";")){
            Class<?> item=Class.forName(name,false,loader);if(Modifier.isAbstract(item.getModifiers())||VISIBLE.stream().noneMatch(t->name.equals(symbols.get("DeviceMenu:"+t.substring(4)))))continue;
            binds.add(itemMethod(item,Object.class));inits.add(itemMethod(item,View.class));
        }
        for(Method init:inits)hooks.add(HealthSyncHooks.hook(module,init,"healthsync.device.native.init."+init.getDeclaringClass().getName()).intercept(chain->{Object result=chain.proceed();if(verified.contains(chain.getThisObject().getClass().getName()))itemRoots.put(chain.getThisObject(),(View)chain.getArg(0));return result;}));
        for(Method bind:binds)hooks.add(HealthSyncHooks.hook(module,bind,"healthsync.device.native.bind."+bind.getDeclaringClass().getName()).intercept(chain->{
            Object item=chain.getThisObject();State state=selectedState(item);View root=itemRoots.get(item);
            if(root==null)return chain.proceed();
            if(state==null){restoreItem(item);return chain.proceed();}
            originals.computeIfAbsent(root,v->{try{return new DeviceViewState(v);}catch(Exception e){throw new IllegalStateException(e);}});
            if(item.getClass().getName().equals(HEADER)){paintHeader(root,state);return null;}
            String tag=tag(item).substring(4);
            // Keep native phone-only bind/click; all other rows bypass host device queries.
            if(tag.equals("MenuKeepAliveView")||tag.equals("MenuWechatSettingView"))return chain.proceed();
            paintMenu(root,state,tag);return null;
        }));
        // The native adapter sorts its in-memory rows through Comparable. Only reorder
        // two rows belonging to the same selected projection; real devices keep native order.
        Method compare=Class.forName(symbols.get("DeviceMenu:DeviceInfoItem"),false,loader).getMethod("compareTo",Object.class);
        hooks.add(HealthSyncHooks.hook(module,compare,"healthsync.device.native.order").intercept(chain->{
            Object left=chain.getThisObject(),right=chain.getArg(0);State state=selectedState(left);
            if(state!=null&&selectedState(right)==state){boolean a=tag(left).equals("tab_MenuMoreView"),b=tag(right).equals("tab_MenuMoreView");if(a!=b)return a?1:-1;}
            return chain.proceed();
        }));
        ready=true;
        try{settings.registerOnSharedPreferenceChangeListener(imageListener);}catch(RuntimeException ignored){}
        ProbeLog.info("HEALTH_SYNC_DEVICE_NATIVE_READY");
    }

    private void request(Object controller){
        State state=controllers.computeIfAbsent(controller,k->new State());
        if(!enabled()){try{detach(controller,state);refresh(controller,state);}catch(Exception e){failure("DISABLE",e);}return;}
        long cooldown=state.snapshot==null?5000:30000;
        if(state.pending||state.requested!=0&&SystemClock.elapsedRealtime()-state.requested<cooldown)return;
        state.pending=true;state.requested=SystemClock.elapsedRealtime();
        String imageRevision=settings.getString(io.github.watchlink.appearance.WatchImageConfig.KEY,"");
        worker.execute(()->{try{
            String account=owner.deviceAccount();Bundle value=HealthDeviceWire.request(app);
            if(!value.getString("identity","").matches("[0-9a-f]{64}"))throw new IllegalStateException("DEVICE_IDENTITY_MISSING");
            byte[] bytes=value.getByteArray("image");Snapshot prior=state.snapshot;
            Bitmap image=bytes==null?(!value.getBoolean("imageResolved")&&prior!=null&&Objects.equals(prior.data.getString("identity"),value.getString("identity"))?prior.image:null):(prior!=null&&prior.image!=null&&Arrays.equals(prior.imageBytes,bytes)?prior.image:BitmapFactory.decodeByteArray(bytes,0,bytes.length));
            Snapshot snapshot=new Snapshot(account,value,bytes,image,SystemClock.elapsedRealtime());
            main.post(()->{state.pending=false;state.attempted=true;try{if(!enabled()||!account.equals(owner.deviceAccount()))return;
                if(!Objects.equals(imageRevision,settings.getString(io.github.watchlink.appearance.WatchImageConfig.KEY,""))){state.requested=0;request(controller);return;}
                boolean wasAttached=valid(state)&&hasAttachedHeader(controller);state.snapshot=snapshot;latest=snapshot;project(controller,state);
                var weak = new java.lang.ref.WeakReference<>(controller);
                main.postDelayed(() -> {
                    Object target = weak.get();
                    if (!closed && target!=null && state.snapshot==snapshot && !snapshot.fresh()) {
                        try {
                            if (hasAttachedHeader(target)) refresh(target,state);
                        } catch(Exception e) { failure("REFRESH",e); }
                    }
                }, 60_000);
                if(wasAttached)repaintAttached(controller,state);else{refresh(controller,state);ProbeLog.info("HEALTH_SYNC_DEVICE_NATIVE_VISIBLE");}}catch(Exception e){failure("REFRESH",e);}});
        }catch(Exception e){main.post(()->{state.pending=false;state.attempted=true;if(!closed)try{if(latest==state.snapshot)latest=null;detach(controller,state);state.snapshot=null;refresh(controller,state);}catch(Exception retry){failure("FALLBACK",retry);}});failure("READ",e);}});
    }

    @SuppressWarnings("unchecked") private void project(Object controller,State state)throws Exception {
        Bundle value=state.snapshot.data;String id="WatchLink:"+value.getString("identity");
        Object set=devices.get(controller);HostDatabase.call(set,"writeLock");
        try{
            Collection<Object> list=(Collection<Object>)set;
            if(state.info==null||!id.equals(state.id)){
                if(state.wrapper!=null)list.remove(state.wrapper);
                state.info=infoType.getConstructor().newInstance();state.id=id;
                set(state.info,"setMac",id);set(state.info,"setDeviceUniqueId",id);set(state.info,"setBleMac","");
                set(state.info,"setManufacturer","HUAWEI");set(state.info,"setModel",value.getString("model","HUAWEI"));
                state.wrapper=wrapper.newInstance(state.info);
            }
            set(state.info,"setDeviceName",value.getString("name","华为手表"));set(state.info,"setCapacityPercent",value.getInt("battery",-1));
            set(state.info,"setConnectionState",value.getBoolean("connected")?102:103);set(state.info,"setChargeStatus",value.getBoolean("charging")?1:0);
            if(!list.contains(state.wrapper))list.add(state.wrapper);
            String prior=(String)selectedId.get(controller);
            if(prior==null||prior.isBlank()||prior.startsWith("WatchLink:")||list.size()==1){if(state.previousSelection==null)state.previousSelection=prior;selectedId.set(controller,id);}
        }finally{HostDatabase.call(set,"writeUnLock");}
    }
    private void detach(Object controller,State state)throws Exception {
        if(state.wrapper==null)return;Object set=devices.get(controller);HostDatabase.call(set,"writeLock");
        try{((Collection<?>)set).remove(state.wrapper);if(Objects.equals(selectedId.get(controller),state.id))selectedId.set(controller,state.previousSelection==null?"":state.previousSelection);}
        finally{HostDatabase.call(set,"writeUnLock");}
        state.wrapper=null;state.info=null;state.snapshot=null;
    }
    private void refresh(Object controller,State state)throws Exception {refresh.invoke(controller,state.event!=null?state.event:selfEvent);}
    private boolean waitingForDevice(Object item) {
        if(!enabled())return false;
        try {
            if(!"tab_AddDeviceItem".equals(tag(item)))return false;
            Object controller=controllerOf(item);State state=controllers.get(controller);
            return state!=null&&state.pending&&!state.attempted&&state.snapshot==null&&selected.invoke(controller)==null;
        }catch(Exception ignored){return false;}
    }
    private State selectedState(Object item){try{
        Object controller=controllerOf(item);
        State state=controllers.get(controller);return valid(state)&&selected.invoke(controller)==state.info?state:null;
    }catch(Exception ignored){return null;}}
    private String tag(Object item)throws Exception {
        for(Class<?> type=item.getClass();type!=null;type=type.getSuperclass())for(Field f:type.getDeclaredFields())if(f.getType()==String.class&&!Modifier.isStatic(f.getModifiers())){f.setAccessible(true);String value=(String)f.get(item);if(value!=null&&value.startsWith("tab_"))return value;}
        return "";
    }
    private void paintHeader(View root,State state)throws Exception {
        Bundle value=state.snapshot.data;visible(root,"group_device_wearable",View.VISIBLE);visible(root,"watch_view",View.VISIBLE);
        for(String id:List.of("third_device_img","ll_third_device_connect","tv_third_device_tip_mode","lottie_view","tv_state_error_tip","iv_device_tip_device_expand","tv_device_tip","tv_device_reconnect"))visible(root,id,View.GONE);
        text(root,"tv_device_tip_device_name",value.getString("name","华为手表"));
        boolean connected=value.getBoolean("connected"),charging=value.getBoolean("charging");
        int battery=value.getInt("battery",-1);boolean known=battery>=0&&battery<=100;
        text(root,"tv_device_tip_mode",connected?"已连接":"已断开连接");
        text(root,"tv_device_tip_battery",known?battery+"%":"电量未知");
        visible(root,"view_divider_connect",View.VISIBLE);
        View point=find(root,"iv_device_tip_point");
        if(point instanceof ImageView iv){iv.setImageResource(app.getResources().getIdentifier(connected?"settings_device_state_connect":"settings_device_state_disconnect","drawable",app.getPackageName()));iv.setVisibility(View.VISIBLE);}
        View batteryView=find(root,"iv_device_battery");
        nativeBattery.paint(batteryView,state.info,battery,charging);
        visible(root,"iv_device_battery",known?View.VISIBLE:View.GONE);
        if(batteryView!=null)batteryView.setContentDescription(charging?"充电中":"电池电量");
        View name=find(root,"layout_device_tip_device_name");if(name!=null)name.setOnClickListener(v->actions(v.getContext(),state));
        View watch=find(root,"watch_view");
        if(watch!=null){
            ImageView face=(ImageView)HostDatabase.call(watch,"getFaceView"),shell=(ImageView)HostDatabase.call(watch,"getShellView");
            if(state.snapshot.image!=null){
                // DeviceInfoItem's native bind uses a 256dp shell. The Huawei asset is a
                // complete watch, so it belongs in that shell, not the smaller dial layer.
                int height=Math.round(256*root.getResources().getDisplayMetrics().density);
                int width=Math.round(height*(float)state.snapshot.image.getWidth()/state.snapshot.image.getHeight());
                android.view.ViewGroup.LayoutParams size=shell.getLayoutParams();
                if(size.width!=width||size.height!=height){size.width=width;size.height=height;shell.setLayoutParams(size);}
                face.setVisibility(View.GONE);shell.setVisibility(View.VISIBLE);shell.setScaleType(ImageView.ScaleType.FIT_CENTER);
                if(paintedBitmaps.get(shell)!=state.snapshot.image){shell.setImageBitmap(state.snapshot.image);paintedBitmaps.put(shell,state.snapshot.image);}
            }
            if(state.snapshot.image==null){face.setVisibility(View.GONE);shell.setVisibility(View.INVISIBLE);}
            shell.setContentDescription(value.getString("name","华为手表"));
        }
    }
    private boolean hasAttachedHeader(Object controller){
        for(var entry:itemRoots.entrySet()){Object item=entry.getKey();View root=entry.getValue();
            if(root!=null&&root.isAttachedToWindow()&&item.getClass().getName().equals(HEADER)&&controllerOf(item)==controller)return true;
        }return false;
    }
    private void repaintAttached(Object controller,State state)throws Exception {
        for(var entry:new ArrayList<>(itemRoots.entrySet())){Object item=entry.getKey();View root=entry.getValue();
            if(root==null||!root.isAttachedToWindow()||controllerOf(item)!=controller||selectedState(item)!=state)continue;
            String tag=tag(item);if(!VISIBLE.contains(tag))continue;
            String shortTag=tag.length()>4?tag.substring(4):"";
            if(shortTag.equals("MenuKeepAliveView")||shortTag.equals("MenuWechatSettingView"))continue;
            originals.computeIfAbsent(root,v->{try{return new DeviceViewState(v);}catch(Exception e){throw new IllegalStateException(e);}});
            if(item.getClass().getName().equals(HEADER))paintHeader(root,state);else paintMenu(root,state,shortTag);
        }
    }
    private Object controllerOf(Object item){try{
        for(Class<?> type=item.getClass();type!=null;type=type.getSuperclass())for(Field f:type.getDeclaredFields())if(!Modifier.isStatic(f.getModifiers())&&f.getType().isAssignableFrom(controllerType)&&f.getType()!=Object.class){f.setAccessible(true);Object candidate=f.get(item);if(controllerType.isInstance(candidate))return candidate;}
    }catch(Exception ignored){}return null;}
    private void restoreItem(Object item)throws Exception {
        if(originalGroups.containsKey(item))itemGroup.set(item,originalGroups.remove(item));
        View root=itemRoots.get(item);if(root==null)return;nativeBattery.restore(find(root,"iv_device_battery"));DeviceViewState state=originals.remove(root);if(state!=null){state.restore();paintedBitmaps.clear();}
    }
    private void paintMenu(View root,State state,String tag){
        text(root,"tv_prominent_vaule",DeviceMenuSummary.title(tag));
        text(root,"tv_device_more_right",tag.equals("MenuMoreView")?"华为运动健康":tag.equals("MenuAboutItem")?state.snapshot.data.getString("model",""):DeviceMenuSummary.summary(tag,k->HealthSyncConfig.option(settings,k,false)));
        visible(root,"iv_device_more_point",View.GONE);
        String icon=resolved.get("DeviceIcon:"+tag);View image=find(root,"iv_prominent_icon");
        if(icon!=null&&image instanceof ImageView iv){int id=app.getResources().getIdentifier(icon,"drawable",app.getPackageName());if(id!=0){iv.setImageResource(id);iv.setVisibility(View.VISIBLE);}}
        root.setOnClickListener(v->{if(!valid(state))return;String page=DeviceMenuSummary.page(tag);if(page!=null)openWatchLink(v.getContext(),page);else if(tag.equals("MenuAboutItem"))about(v.getContext(),state);else openHuawei(v.getContext());});
    }
    private void openWatchLink(Context context,String page){
        Intent intent=new Intent().setClassName(BuildConfig.APPLICATION_ID,"io.github.watchlink.MainActivity");
        if(SettingsPageRoute.accept(page)!=null)intent.putExtra(SettingsPageRoute.EXTRA,page);
        try{context.startActivity(intent,android.app.ActivityOptions.makeCustomAnimation(app.createPackageContext(BuildConfig.APPLICATION_ID,0),io.github.watchlink.R.anim.watchlink_enter,io.github.watchlink.R.anim.watchlink_behind).toBundle());}catch(android.content.pm.PackageManager.NameNotFoundException|ActivityNotFoundException|SecurityException e){failure("OPEN",e);}
    }
    private SharedPreferences currentStatus(){
        try {
            return HealthSyncBridge.statusFor(app, settings, io.github.watchlink.healthsync.HuaweiHealthReader.hash(owner.deviceAccount()));
        } catch (Exception unavailable) { return null; }
    }
    private String deviceActionsTitle(){
        var status=currentStatus();
        long at=status==null?0:status.getLong("successAt",0);
        return "手表管理"+(at>0?" · 最近成功同步 "+DateTimeFormatter.ofPattern("MM-dd HH:mm").format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())):"");
    }
    private void actions(Context context,State state){if(!valid(state))return;new AlertDialog.Builder(context).setTitle(deviceActionsTitle()).setItems(new String[]{"立即同步健康数据","打开华为运动健康","打开 WatchLink"},(d,n)->{if(!valid(state))return;if(n==0)HealthSyncWake.send(app);else if(n==1)openHuawei(context);else openWatchLink(context,null);}).show();}
    private void about(Context context,State state){
        Bundle b=state.snapshot.data;var prefs=currentStatus();String status=prefs==null?"":prefs.getString("status","");
        String first=status==null?"":status.split("\\n",2)[0];String summary=first.isBlank()?"尚无同步结果摘要":first;
        new AlertDialog.Builder(context).setTitle("关于手表与同步").setMessage(b.getString("name","华为手表")+"\n"+b.getString("model","")+"\n"+(b.getBoolean("connected")?"已连接":"已断开连接")+" · "+(b.getInt("battery",-1)<0?"电量未知":b.getInt("battery")+"%")+(b.getBoolean("charging")?" · 充电中":"")+"\n"+summary).setPositiveButton("立即同步",(d,n)->{if(valid(state))HealthSyncWake.send(app);}).setNeutralButton("打开华为运动健康",(d,n)->openHuawei(context)).setNegativeButton("关闭",null).show();
    }
    private void openHuawei(Context context){HuaweiDeviceRoute.open(new HuaweiDeviceRoute.Launcher(){
        public boolean deepLink(String uri){Intent intent=new Intent(Intent.ACTION_VIEW,Uri.parse(uri)).setPackage(HealthSyncConfig.HUAWEI);context.startActivity(intent);return true;}
        public void home(){Intent intent=context.getPackageManager().getLaunchIntentForPackage(HealthSyncConfig.HUAWEI);if(intent!=null)try{context.startActivity(intent);}catch(ActivityNotFoundException|SecurityException e){failure("HUAWEI",e);}}
    });}
    private View find(View root,String name){int id=app.getResources().getIdentifier(name,"id",app.getPackageName());return id==0?null:root.findViewById(id);}
    private void text(View root,String name,String text){View v=find(root,name);if(v instanceof TextView t){if(!android.text.TextUtils.equals(t.getText(),text))t.setText(text);if(t.getVisibility()!=View.VISIBLE)t.setVisibility(View.VISIBLE);}}
    private void visible(View root,String name,int value){View v=find(root,name);if(v!=null)v.setVisibility(value);}
    private static void set(Object object,String name,Object value)throws Exception{Class<?> type=value instanceof Integer?int.class:value instanceof Boolean?boolean.class:value.getClass();HostDatabase.call(object,name,new Class<?>[]{type},value);}
    private static Method itemMethod(Class<?> type,Class<?> arg)throws ReflectiveOperationException {Set<String> names=new HashSet<>();for(Class<?> c=type;c!=null;c=c.getSuperclass())for(Method m:c.getDeclaredMethods())if(Modifier.isAbstract(m.getModifiers())&&m.getReturnType()==void.class&&Arrays.equals(m.getParameterTypes(),new Class<?>[]{arg}))names.add(m.getName());if(names.size()!=1)throw new NoSuchMethodException("DEVICE_ITEM_CONTRACT");return type.getMethod(names.iterator().next(),arg);}
    private static Field uniqueField(Class<?> type,java.util.function.Predicate<Field> filter)throws ReflectiveOperationException {List<Field> found=Arrays.stream(type.getDeclaredFields()).filter(filter).toList();if(found.size()!=1)throw new NoSuchFieldException("DEVICE_FIELD_CONTRACT");Field f=found.get(0);f.setAccessible(true);return f;}
    private static Method uniqueMethod(Class<?> type,Class<?> result,Class<?>... args)throws ReflectiveOperationException {Map<String,Method> found=new HashMap<>();for(Class<?> c=type;c!=null;c=c.getSuperclass())for(Method m:c.getDeclaredMethods())if(m.getReturnType()==result&&Arrays.equals(m.getParameterTypes(),args)&&!Modifier.isStatic(m.getModifiers())&&!Modifier.isAbstract(m.getModifiers()))found.putIfAbsent(m.getName(),m);if(found.size()!=1)throw new NoSuchMethodException("DEVICE_METHOD_CONTRACT "+type.getName()+" count="+found.size());Method m=found.values().iterator().next();m.setAccessible(true);return m;}
    private void failure(String step,Exception e){Throwable cause=e;while(cause.getCause()!=null)cause=cause.getCause();ProbeLog.info("HEALTH_SYNC_DEVICE_NATIVE_"+step+"_FAILED error="+cause.getClass().getSimpleName());}
    @Override public void close(){closed=true;try{settings.unregisterOnSharedPreferenceChangeListener(imageListener);}catch(RuntimeException ignored){}latest=null;worker.shutdownNow();hooks.forEach(XposedInterface.HookHandle::unhook);hooks.clear();main.post(()->{for(Object item:new ArrayList<>(originalGroups.keySet()))try{restoreItem(item);}catch(Exception ignored){}for(Object item:new ArrayList<>(itemRoots.keySet()))try{restoreItem(item);}catch(Exception ignored){}for(var entry:controllers.entrySet())try{detach(entry.getKey(),entry.getValue());refresh(entry.getKey(),entry.getValue());}catch(Exception ignored){}controllers.clear();itemRoots.clear();originals.clear();originalGroups.clear();});}
}
