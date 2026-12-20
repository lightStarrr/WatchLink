package io.github.watchlink.xposed;

import android.content.*;
import android.net.Uri;
import android.os.*;
import android.widget.Toast;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.healthsync.*;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import static io.github.watchlink.setup.WatchLinkPrefs.*;

/** Device settings backed by the module, not an OPPO Bluetooth device. */
final class OHealthOptions {
    private final Context app,host;
    private final SharedPreferences settings;
    private final Executor worker;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final BooleanSupplier valid;
    private final Runnable refresh;
    private final OHealthSettingsPage page;
    OHealthOptions(Context context,OHealthSettingsPage nativePage,SharedPreferences settings,Executor worker,BooleanSupplier valid,Runnable refresh)throws Exception{
        host=context;app=context.getApplicationContext();this.settings=settings;this.worker=worker;this.valid=valid;this.refresh=refresh;
        page=nativePage;
    }
    private void note(String s){Toast.makeText(app,s,Toast.LENGTH_SHORT).show();}
    private boolean read(String key){return HealthSyncConfig.option(settings,key,false);}
    private boolean call(String op,String key,boolean prior,boolean next){
        Bundle args=new Bundle();args.putBoolean("expected",prior);args.putBoolean("value",next);
        return call(op,key,args);
    }
    private boolean call(String op,String key,Bundle args){
        try{
            Bundle result=app.getContentResolver().call(Uri.parse("content://"+BuildConfig.APPLICATION_ID+".deviceoptions"),op,key,args);
            return result!=null&&result.getBoolean("ok");
        }catch(RuntimeException e){return false;}
    }
    private void option(String key,String title,String detail){
        page.toggle(title,detail,read(key),(button,next)->{
            boolean prior=read(key);
            if(!valid.getAsBoolean()){button.setChecked(prior);note("连接状态已变化，请返回设备页");return;}
            if(prior==next)return;
            button.setEnabled(false);
            worker.execute(()->{
                boolean ok=call("set",key,prior,next);
                main.postDelayed(()->{
                    if(!valid.getAsBoolean()){page.close();return;}
                    boolean current=read(key);
                    button.setChecked(current);button.setEnabled(true);
                    if(!ok||current!=next)note("未确认保存，请检查模块状态和作用域");
                    refresh.run();
                },550);
            });
        });
    }
    private Integer number(String key,int fallback,int min,int max){
        try{
            int value=settings.getInt(key,fallback);
            return value>=min&&value<=max?value:null;
        }catch(RuntimeException unavailable){return null;}
    }
    private void choice(String key,String title,String unit,int fallback,int min,int max){
        Integer initial=number(key,fallback,min,max);
        OHealthSettingsPage.Row[] row=new OHealthSettingsPage.Row[1];
        row[0]=page.action(title,initial==null?"读取失败":initial+unit,()->{
            if(!valid.getAsBoolean()){note("连接状态已变化，请返回设备页");return;}
            Integer prior=number(key,fallback,min,max);
            if(prior==null){note("无法读取设置，请检查模块状态");return;}
            row[0].setText(prior+unit);
            CharSequence[] labels=new CharSequence[max-min+1];
            for(int i=0;i<labels.length;i++)labels[i]=(min+i)+unit;
            DialogInterface.OnClickListener select=(dialog,index)->{
                dialog.dismiss();
                if(index<0||index>=labels.length||!valid.getAsBoolean())return;
                int next=min+index;
                if(next==prior)return;
                Bundle args=new Bundle();args.putInt("expected",prior);args.putInt("value",next);
                row[0].setEnabled(false);
                worker.execute(()->{
                    boolean ok=call("set",key,args);
                    main.postDelayed(()->{
                        if(!valid.getAsBoolean()){page.close();return;}
                        Integer current=number(key,Integer.MIN_VALUE,min,max);
                        row[0].setText(current==null?"读取失败":current+unit);
                        row[0].setEnabled(true);
                        if(!ok||current==null||current!=next)note("未确认保存，请检查模块状态和作用域");
                        refresh.run();
                    },550);
                });
            };
            try{
                Class<?> type=host.getClassLoader().loadClass("com.coui.appcompat.dialog.COUIAlertDialogBuilder");
                Object builder=type.getConstructor(Context.class).newInstance(host);
                type.getMethod("setTitle",CharSequence.class).invoke(builder,title);
                type.getMethod("setSingleChoiceItems",CharSequence[].class,int.class,DialogInterface.OnClickListener.class)
                        .invoke(builder,labels,prior-min,select);
                type.getMethod("show").invoke(builder);
            }catch(ReflectiveOperationException|RuntimeException|LinkageError unavailable){
                note("当前版本不支持该选项，请在 WatchLink 中设置");
            }
        });
    }
    void show(String tag,Bundle device,String last,Runnable sync,Runnable huawei){
        switch(tag){
            case "MenuNotificationItem" -> {
                OHealthSettingsPage.Row[] liveRow=new OHealthSettingsPage.Row[1];
                java.util.concurrent.atomic.AtomicInteger seq=new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.atomic.AtomicBoolean observed=new java.util.concurrent.atomic.AtomicBoolean(false);
                Runnable load=()->{
                    int request=seq.incrementAndGet();
                    liveRow[0].setEnabled(false);
                    liveRow[0].setText("正在读取华为运动健康…");
                    worker.execute(()->{
                        Bundle data;
                        try{data=NotificationPrefsWire.request(app,"read","",false,false);}
                        catch(Exception|LinkageError e){data=null;}
                        final Bundle result=data;
                        main.post(()->{
                            if(request!=seq.get()||!valid.getAsBoolean())return;
                            if(result==null||!result.getBoolean("ok")||!result.containsKey("enabled")||!result.containsKey("permission")){
                                liveRow[0].setText("未读取到华为通知设置，请点击刷新");liveRow[0].setEnabled(true);return;
                            }
                            boolean allowed=result.getBoolean("permission"),enabled=result.getBoolean("enabled");
                            observed.set(enabled);
                            liveRow[0].setChecked(enabled);
                            liveRow[0].setEnabled(true);
                            liveRow[0].setText(!allowed?"请先授予华为运动健康通知使用权":enabled?"已开启 · 同步到华为手表":"已关闭 · 点击开启同步");
                        });
                    });
                };
                liveRow[0]=page.toggle("同步手机通知","正在读取华为运动健康…",false,(row,next)->{
                    if(!valid.getAsBoolean()){row.setChecked(observed.get());note("连接状态已变化，请返回设备页");return;}
                    boolean prior=observed.get();
                    if(prior==next)return;
                    seq.incrementAndGet();
                    row.setEnabled(false);row.setText("正在保存…");
                    worker.execute(()->{
                        Bundle data;
                        try{data=NotificationPrefsWire.request(app,"set","",prior,next);}
                        catch(Exception|LinkageError e){data=null;}
                        final Bundle result=data;
                        main.post(()->{
                            if(!valid.getAsBoolean()){page.close();return;}
                            boolean ok=result!=null&&result.getBoolean("ok")&&result.containsKey("enabled")&&result.getBoolean("enabled")==next;
                            if(!ok){note(NotificationPrefsWire.errorText(result));load.run();return;}
                            observed.set(next);row.setChecked(next);row.setEnabled(true);
                            row.setText(next?"已开启 · 同步到华为手表":"已关闭 · 点击开启同步");
                            refresh.run();
                        });
                    });
                });
                load.run();
                page.action("刷新通知状态","重新读取华为运动健康当前配置",load);
                page.action("管理通知与应用范围","打开华为运动健康原生配置页",huawei);
                page.section("手机联动");
                option(KEY_NOTIFY_MUTE_DND_ENABLED,"勿扰联动","手机勿扰时抑制手表提醒");
                option(KEY_NOTIFY_SILENT_PUSH_ENABLED,"静默推送","使用已配置的静默规则");
                option(KEY_NOTIFY_SILENT_FOCUS_ENABLED,"专注模式静默","专注时减少手表打扰");
                option(KEY_NOTIFY_SILENT_GAME_ENABLED,"游戏时静默","游戏期间减少手表打扰");
                page.section("通知管理");
                option(KEY_NOTIFY_BURST_THROTTLE_ENABLED,"限制连续通知","减少短时间内的重复提醒");
                choice(KEY_NOTIFY_BURST_THROTTLE_SEC,"连续通知最短间隔"," 秒",
                        DEFAULT_NOTIFY_BURST_THROTTLE_SEC,MIN_NOTIFY_BURST_THROTTLE_SEC,MAX_NOTIFY_BURST_THROTTLE_SEC);
                option(KEY_NOTIFY_REMOVAL_SYNC_ENABLED,"同步清除通知","在手机清除后同步至手表");
                option(KEY_NOTIFY_DISCONNECT_STAGE_ENABLED,"断连补发","恢复连接后补发暂存通知");
            }
            case "MenuClockView" -> {
                option(KEY_ENABLED,"同步手机闹钟","手机响铃时提醒手表，不修改表端独立闹钟");
                option(KEY_TIMER_ENABLED,"同步倒计时","使用系统时钟的倒计时提醒");
                option(KEY_TIMER_LIVE,"倒计时实况窗","同步倒计时开启后，在支持的手表上显示计时进度");
                option(KEY_TIMER_RESTART,"延后时重新计时","在手表上点延后时，按原时长重新倒计时");
                option(KEY_CALENDAR_ENABLED,"日历提醒","同步手机日程与待办提醒");
            }
            case "MenuIWatchFluidItem" -> {
                option(KEY_LIVE_WINDOW_ENABLED,"流体云与实况通知","沿用已授权的应用和通知范围");
                option(KEY_GAME_FLASHBACK_ENABLED,"游戏闪回提醒","游戏角色复活前在手表上提醒");
                choice(KEY_GAME_FLASHBACK_LEAD_SEC,"复活提前提醒时间"," 秒",
                        DEFAULT_GAME_FLASHBACK_LEAD_SEC,MIN_GAME_FLASHBACK_LEAD_SEC,MAX_GAME_FLASHBACK_LEAD_SEC);
            }
            case "MenuSleepItem" -> {
                option(KEY_SLEEP_PAUSE_MEDIA_ENABLED,"入睡后暂停媒体","识别入睡后暂停手机播放");
                option(KEY_SLEEP_AUTO_DND_ENABLED,"入睡自动勿扰","识别入睡后自动开启手机勿扰");
                option(KEY_WAKE_EXIT_DND_ENABLED,"醒来退出勿扰","识别醒来后自动退出手机勿扰");
                option(KEY_SLEEP_STOP_VIDEO_ENABLED,"入睡停止短视频","识别入睡后停止短视频播放");
            }
            case "MenuSportHealthView" -> {
                page.action("健康数据同步",DeviceMenuSummary.summary(tag,this::read),null);
                page.action("上次成功同步",last,null);
                if(read(HealthSyncConfig.ENABLED))page.action("立即同步","",sync);
            }
            default -> {
                page.action("设备名称",device.getString("name","华为手表"),null);
                page.action("连接状态",device.getBoolean("connected")?"已连接":"已断开",null);
                int level=device.getInt("battery",-1);
                page.action("电量",level<0?"未知":level+"%"+(device.getBoolean("charging")?" · 充电中":""),null);
                page.action("上次成功同步",last,null);
                if(read(HealthSyncConfig.ENABLED))page.action("立即同步","",sync);
                page.section("电量提醒");
                option(KEY_BATTERY_WATCH_LOW_PHONE_ENABLED,"手表低电量提醒","在手机上提醒");
                choice(KEY_BATTERY_WATCH_LOW_THRESHOLD,"手表低电量阈值","%",
                        DEFAULT_BATTERY_LOW_THRESHOLD,MIN_BATTERY_LOW_THRESHOLD,MAX_BATTERY_LOW_THRESHOLD);
                option(KEY_BATTERY_WATCH_FULL_PHONE_ENABLED,"手表充电提醒","达到设定电量时在手机上提醒");
                choice(KEY_BATTERY_WATCH_CHARGE_THRESHOLD,"手表充电提醒阈值","%",
                        DEFAULT_BATTERY_CHARGE_THRESHOLD,MIN_BATTERY_CHARGE_THRESHOLD,MAX_BATTERY_CHARGE_THRESHOLD);
                option(KEY_BATTERY_PHONE_LOW_WATCH_ENABLED,"手机低电量提醒","在手表上提醒");
                choice(KEY_BATTERY_PHONE_LOW_THRESHOLD,"手机低电量阈值","%",
                        DEFAULT_BATTERY_LOW_THRESHOLD,MIN_BATTERY_LOW_THRESHOLD,MAX_BATTERY_LOW_THRESHOLD);
                option(KEY_BATTERY_PHONE_FULL_WATCH_ENABLED,"手机满电提醒","在手表上提醒");
                page.section("设备服务");
                OHealthSettingsPage.Row[] result=new OHealthSettingsPage.Row[1];
                result[0]=page.action("检查设置连接","点击检查",()->{
                    result[0].setText("检查中…");
                    worker.execute(()->{
                        boolean current=read(KEY_NOTIFY_BURST_THROTTLE_ENABLED);
                        boolean ok=call("check",KEY_NOTIFY_BURST_THROTTLE_ENABLED,current,current);
                        main.post(()->result[0].setText(ok?"连接正常":"未连接"));
                    });
                });
                page.action("原厂设备管理","华为运动健康",huawei);
            }
        }

    }
    void close(){page.close();}
}
