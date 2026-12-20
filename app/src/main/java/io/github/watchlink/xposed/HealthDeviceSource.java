package io.github.watchlink.xposed;

import android.content.*;
import android.os.*;
import androidx.annotation.RequiresApi;
import io.github.watchlink.healthsync.*;
import java.util.concurrent.Executor;

/** Reuses the existing PhoneService collector and image cache. No extra BLE connection. */
@RequiresApi(34)
final class HealthDeviceSource implements AutoCloseable {
    private final Context app;private final Executor worker;private final HostSettings settings;
    private final HealthWatchStatusCollector collector;private final HealthWatchImageResolver images;
    private BroadcastReceiver receiver;private volatile boolean closed;
    HealthDeviceSource(Context a,Executor e,HostSettings s,HealthWatchStatusCollector c,HealthWatchImageResolver i){app=a;worker=e;settings=s;collector=c;images=i;}
    private boolean allowed(){return settings!=null&&(settings.isHealthDeviceEnabled()||settings.isHealthNativePanelEnabled());}
    void install(){receiver=new BroadcastReceiver(){@Override public void onReceive(Context context,Intent intent){
        if(intent==null)return;
        if(NotificationPrefsWire.ACTION.equals(intent.getAction())){
            NotificationPrefsWire.receive(app,intent,getSentFromPackage(),getSentFromUid(),worker,
                    () -> !closed && settings!=null && settings.isHealthNativePanelEnabled());
            return;
        }
        if(closed||!allowed()||!HealthDeviceWire.ACTION.equals(intent.getAction())||!HealthSyncConfig.OHEALTH.equals(getSentFromPackage()))return;
        try{if(getSentFromUid()!=app.getPackageManager().getApplicationInfo(HealthSyncConfig.OHEALTH,0).uid)return;}catch(Exception unavailable){return;}
        Bundle extras=intent.getExtras();if(extras==null)return;IBinder reply=extras.getBinder("reply");String nonce=extras.getString("nonce");if(reply==null||nonce==null||nonce.length()!=36)return;
        try{worker.execute(()->{if(closed||!allowed())return;var s=collector.snapshot();if(s.watchName().isBlank())return;Bundle value=new Bundle();
            if (s.identity().healthId().isEmpty()) return;
            value.putString("identity", s.identity().healthId());
            value.putString("deviceId", s.identity().cardId());
            value.putString("name",s.watchName().substring(0,Math.min(100,s.watchName().length())));value.putString("model",s.deviceModel());value.putBoolean("connected",s.connected());value.putInt("battery",s.batteryPercent());value.putBoolean("charging",s.charging());value.putLong("updated",s.updatedAtMs());
            var icon=images.resolveForWatch(s.productType(),s.hiLinkDeviceId(),s.deviceModel(),s.deviceSubModelId(),s.watchName());if(icon!=null&&icon.valid())value.putByteArray("image",icon.pngBytes());
            value.putBoolean("imageResolved",true);
            if(!closed&&allowed())HealthDeviceWire.reply(reply,nonce,value);
        });}catch(java.util.concurrent.RejectedExecutionException ignored){}
    }};IntentFilter filter=new IntentFilter(HealthDeviceWire.ACTION);
        filter.addAction(NotificationPrefsWire.ACTION);
        app.registerReceiver(receiver,filter,Context.RECEIVER_EXPORTED);}
    @Override public void close(){closed=true;if(receiver!=null)try{app.unregisterReceiver(receiver);}catch(RuntimeException ignored){}}
}
