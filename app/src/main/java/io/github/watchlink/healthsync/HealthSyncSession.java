package io.github.watchlink.healthsync;

import android.app.BroadcastOptions;
import android.content.*;
import android.os.*;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/** One authenticated foreground broadcast per cycle; bounded windows share a Binder lease.
 * Data work runs exclusively on the source worker. No health data enters a broadcast. */
@RequiresApi(34)
public final class HealthSyncSession implements AutoCloseable {
    public static final String OPEN=BuildConfig.APPLICATION_ID+".healthsync.SESSION_V4";
    private static final long LEASE_MS=8*60_000;
    private final IBinder remote; private final String nonce;private final int uid;
    // The source links to this Binder's lifetime, not to any individual pull callback.
    private IBinder lifetimeCallback;
    private final SyncHistory history;
    public SyncHistory history(){return history;}
    private HealthSyncSession(IBinder remote,String nonce,int uid,IBinder callback,SyncHistory history){this.history=history;this.remote=remote;this.nonce=nonce;this.uid=uid;this.lifetimeCallback=callback;}
    public static HealthSyncSession open(Context app)throws Exception {
        int uid=app.getPackageManager().getApplicationInfo(HealthSyncConfig.HUAWEI,0).uid;
        String nonce=UUID.randomUUID().toString();long deadline=SystemClock.elapsedRealtime()+30_000;
        record Opened(IBinder binder, SyncHistory history){}
        CompletableFuture<Opened> result=new CompletableFuture<>();
        Binder callback=new Binder(){@Override protected boolean onTransact(int code,Parcel data,Parcel reply,int flags){
            if(getCallingUid()!=uid||SystemClock.elapsedRealtime()>deadline||result.isDone())return false;
            if(!nonce.equals(data.readString()))return false;
            if(code==1){IBinder binder=data.readStrongBinder();String source=data.readString();int size=data.readInt();if(size<0||size>SyncHistory.BITS.size())return false;java.util.Map<Integer,Long> bounds=new java.util.HashMap<>();for(int i=0;i<size;i++){int bit=data.readInt();long first=data.readLong();if(bounds.put(bit,first)!=null)return false;}SyncHistory history=new SyncHistory(source,bounds);data.enforceNoDataAvail();if(binder==null)return false;result.complete(new Opened(binder,history));}
            else if(code==3){String error=data.readString();data.enforceNoDataAvail();result.completeExceptionally(new IllegalStateException(HealthSyncTransport.sourceError(error)));}else return false;
            return true;
        }};
        Bundle extras=new Bundle();extras.putBinder("reply",callback);extras.putString("nonce",nonce);
        BroadcastOptions options=BroadcastOptions.makeBasic();options.setShareIdentityEnabled(true);
        app.sendBroadcast(new Intent(OPEN).setPackage(HealthSyncConfig.HUAWEI).putExtras(extras).addFlags(Intent.FLAG_RECEIVER_FOREGROUND|Intent.FLAG_RECEIVER_REGISTERED_ONLY),null,options.toBundle());
        try{Opened opened=result.get(30,TimeUnit.SECONDS);return new HealthSyncSession(opened.binder(),nonce,uid,callback,opened.history());}finally{result.cancel(false);}
    }
    @FunctionalInterface public interface Reader {SyncBatch read(int mask,long from,long until)throws Exception;}
    /** Called once on the source worker, after sender UID/package validation and identity lookup. */
    public static void serve(IBinder reply,String nonce,int targetUid,ScheduledExecutorService worker,SyncHistory history,Reader reader,IntSupplier enabled,Runnable finished)throws Exception {
        long deadline=SystemClock.elapsedRealtime()+LEASE_MS;AtomicBoolean closed=new AtomicBoolean(),pending=new AtomicBoolean();
        Runnable close=()->{if(closed.compareAndSet(false,true))finished.run();};
        IBinder.DeathRecipient death=close::run;reply.linkToDeath(death,0);
        final ScheduledFuture<?> expiry;
        try{expiry=worker.schedule(close,LEASE_MS,TimeUnit.MILLISECONDS);}catch(Throwable error){close.run();reply.unlinkToDeath(death,0);throw error;}
        Binder endpoint=new Binder(){@Override protected boolean onTransact(int code,Parcel data,Parcel ack,int flags){
            if(getCallingUid()!=targetUid||closed.get()||SystemClock.elapsedRealtime()>deadline||!nonce.equals(data.readString()))return false;
            if(code==2){data.enforceNoDataAvail();close.run();expiry.cancel(false);reply.unlinkToDeath(death,0);return true;}
            if(code!=1||pending.get())return false;
            int mask=data.readInt();long from=data.readLong(),until=data.readLong();String known=data.readString();IBinder callback=data.readStrongBinder();data.enforceNoDataAvail();
            if(callback==null||known==null||known.length()>64||!pending.compareAndSet(false,true))return false;
            SessionWork.submit(worker,pending,()->{
                if(closed.get()||(enabled.getAsInt()&mask)!=mask||mask==0)throw new IllegalStateException("SYNC_DISABLED");
                SyncBatch batch=reader.read(mask,from,until);
                if(closed.get()||(enabled.getAsInt()&mask)!=mask)throw new IllegalStateException("SYNC_DISABLED");
                pending.set(false);
                if(batch.contentHash().equals(known))HealthSyncTransport.unchanged(callback,nonce);else HealthSyncTransport.send(callback,nonce,batch);
            },e->{Throwable cause=e;while(cause.getCause()!=null)cause=cause.getCause();HealthSyncTransport.fail(callback,nonce,cause.getMessage());});
            return true;
        }};
        Parcel p=Parcel.obtain();try{p.writeString(nonce);p.writeStrongBinder(endpoint);p.writeString(history.source());p.writeInt(history.bounds().size());for(var e:history.bounds().entrySet()){p.writeInt(e.getKey());p.writeLong(e.getValue());}if(!reply.transact(1,p,null,IBinder.FLAG_ONEWAY))throw new IllegalStateException("TARGET_SESSION_EXPIRED");}catch(Exception e){close.run();expiry.cancel(false);reply.unlinkToDeath(death,0);throw e;}finally{p.recycle();}
    }
    public HealthSyncTransport.PullResult pull(int mask,long from,long until,String known)throws Exception {
        if(lifetimeCallback==null)throw new IllegalStateException("SOURCE_SESSION_CLOSED");
        CompletableFuture<byte[]> result=new CompletableFuture<>();ChunkAccumulator chunks=new ChunkAccumulator();long deadline=SystemClock.elapsedRealtime()+90_000;
        Binder callback=new Binder(){@Override protected boolean onTransact(int code,Parcel data,Parcel reply,int flags){
            if(getCallingUid()!=uid||result.isDone()||SystemClock.elapsedRealtime()>deadline)return false;
            try{
                if(!nonce.equals(data.readString()))return false;
                if(code==1){if(data.dataAvail()>ChunkAccumulator.CHUNK_SIZE+32)return false;int index=data.readInt();byte[] bytes=data.createByteArray();data.enforceNoDataAvail();chunks.append(index,bytes);}
                else if(code==2){int count=data.readInt();data.enforceNoDataAvail();result.complete(chunks.finish(count));}
                else if(code==4){data.enforceNoDataAvail();if(known.isEmpty())return false;result.complete(new byte[0]);}
                else if(code==3){String error=data.readString();data.enforceNoDataAvail();result.completeExceptionally(new IllegalStateException(HealthSyncTransport.sourceError(error)));}else return false;
                if(reply!=null)reply.writeNoException();return true;
            }catch(Exception invalid){result.completeExceptionally(new IllegalStateException("INVALID_SOURCE_REPLY"));return false;}
        }};
        Parcel p=Parcel.obtain();try{p.writeString(nonce);p.writeInt(mask);p.writeLong(from);p.writeLong(until);p.writeString(known);p.writeStrongBinder(callback);if(!remote.transact(1,p,null,0))throw new IllegalStateException("SOURCE_SESSION_EXPIRED");}finally{p.recycle();}
        try{byte[] bytes=result.get(90,TimeUnit.SECONDS);if(bytes.length==0)return new HealthSyncTransport.PullResult(null,known);SyncBatch batch=SyncBatch.decode(bytes);return new HealthSyncTransport.PullResult(batch,batch.contentHash());}finally{result.cancel(false);}
    }
    @Override public void close(){Parcel p=Parcel.obtain();try{p.writeString(nonce);remote.transact(2,p,null,0);}catch(Exception ignored){}finally{java.lang.ref.Reference.reachabilityFence(lifetimeCallback);lifetimeCallback=null;p.recycle();}}
}
