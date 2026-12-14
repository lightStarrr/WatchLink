package io.github.watchlink.healthsync;

import androidx.annotation.RequiresApi;
import android.app.BroadcastOptions;
import android.content.Context;
import android.content.Intent;
import android.os.*;
import io.github.watchlink.BuildConfig;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** No provider, files, resident owner process or unrestricted health-data broadcast. */
public final class HealthSyncTransport {
    public static final String PULL = BuildConfig.APPLICATION_ID + ".healthsync.PULL_V1";
    public record PullResult(SyncBatch batch,String digest) {public boolean unchanged(){return batch==null;}}
    @RequiresApi(34)
    public static PullResult pull(Context app,int mask,long from,long until,String known) throws Exception {
        int sourceUid = app.getPackageManager().getApplicationInfo(HealthSyncConfig.HUAWEI, 0).uid;
        String nonce = UUID.randomUUID().toString();
        long deadline = SystemClock.elapsedRealtime() + 90_000;
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        ChunkAccumulator chunks = new ChunkAccumulator();
        Binder callback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (Binder.getCallingUid() != sourceUid || SystemClock.elapsedRealtime() > deadline || result.isDone()) return false;
                try {
                    if (!nonce.equals(data.readString())) return false;
                    if (code == 1) {
                        if (data.dataAvail() > ChunkAccumulator.CHUNK_SIZE + 32) return false;
                        int index = data.readInt(); byte[] chunk = data.createByteArray();
                        data.enforceNoDataAvail(); chunks.append(index, chunk);
                    } else if (code == 2) {
                        int count = data.readInt(); data.enforceNoDataAvail(); result.complete(chunks.finish(count));
                    } else if (code == 4) {
                        data.enforceNoDataAvail();if(known==null||known.isEmpty())return false;result.complete(new byte[0]);
                    } else if (code == 3) {
                        String error=data.readString();data.enforceNoDataAvail(); result.completeExceptionally(new IllegalStateException(sourceError(error)));
                    } else return false;
                    if (reply != null) reply.writeNoException();
                    return true;
                } catch (Exception invalid) { result.completeExceptionally(new IllegalStateException("INVALID_SOURCE_REPLY")); return false; }
            }
        };
        Bundle extras = new Bundle(); extras.putBinder("reply", callback); extras.putString("nonce", nonce); extras.putInt("mask", mask);extras.putLong("from",from);extras.putLong("until",until);extras.putString("known",known);
        BroadcastOptions options = BroadcastOptions.makeBasic(); options.setShareIdentityEnabled(true);
        app.sendBroadcast(new Intent(PULL).setPackage(HealthSyncConfig.HUAWEI).putExtras(extras)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY|Intent.FLAG_RECEIVER_FOREGROUND), null, options.toBundle());
        try {byte[] value=result.get(90,TimeUnit.SECONDS);if(value.length==0)return new PullResult(null,known);SyncBatch batch=SyncBatch.decode(value);return new PullResult(batch,batch.contentHash());}
        finally { result.cancel(false); }
    }
    public static void send(IBinder reply, String nonce, SyncBatch batch) throws Exception {
        byte[] bytes = batch.encode(); int count = 0;
        for (int offset=0; offset<bytes.length; offset+=ChunkAccumulator.CHUNK_SIZE) {
            Parcel data = Parcel.obtain(), ack = Parcel.obtain();
            try {
                data.writeString(nonce); data.writeInt(count++);
                data.writeByteArray(Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset+ChunkAccumulator.CHUNK_SIZE)));
                if (!reply.transact(1, data, ack, 0)) throw new IllegalStateException("TARGET_SESSION_EXPIRED");
                ack.readException();
            } finally { data.recycle(); ack.recycle(); }
        }
        Parcel data = Parcel.obtain(), ack = Parcel.obtain();
        try { data.writeString(nonce); data.writeInt(count); if (!reply.transact(2, data, ack, 0)) throw new IllegalStateException("TARGET_SESSION_EXPIRED"); ack.readException(); }
        finally { data.recycle(); ack.recycle(); }
    }
    public static void unchanged(IBinder reply,String nonce)throws Exception {Parcel p=Parcel.obtain();try{p.writeString(nonce);reply.transact(4,p,null,IBinder.FLAG_ONEWAY);}finally{p.recycle();}}
    static String sourceError(String error) {
        return error != null && error.matches("[A-Z_]{3,80}") ? SyncBinding.sourceError(error) : "SOURCE_READ_FAILED";
    }
    public static void fail(IBinder reply,String nonce,String error) {
        Parcel data = Parcel.obtain();
        try { data.writeString(nonce);data.writeString(sourceError(error)); reply.transact(3, data, null, IBinder.FLAG_ONEWAY); }
        catch (Exception ignored) {} finally { data.recycle(); }
    }
    private HealthSyncTransport() {}
}
