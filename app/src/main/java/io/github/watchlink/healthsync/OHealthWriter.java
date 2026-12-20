package io.github.watchlink.healthsync;

import androidx.annotation.RequiresApi;
import android.content.Context;
import android.database.Cursor;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.lang.reflect.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** OHealth 6.11.11 native models/API. Native merge, statistics and cloud synchronization stay enabled. */
@RequiresApi(34)
public final class OHealthWriter {
    private static final String MODEL = "com.heytap.databaseengine.model.";
    private final ClassLoader loader;
    private final Context app;
    private OHealthWorkoutFiles workoutFiles;
    private OHealthSleepScore sleepScore;
    private boolean sleepScoreUnavailable;
    private final HostDatabase db;
    private final Object api;
    private final BooleanSupplier enabled;
    private final android.content.SharedPreferences settings;
    private final String account;
    private final android.content.SharedPreferences progress;
    private final long deadline=android.os.SystemClock.elapsedRealtime()+8*60000;
    private String device;
    // One writer runs on the target's serial worker. Account/widget checks outside a write use zero.
    private int writingMask;
    private CloudWriteWindow cloudWindow;
    private int inserted, unchanged;
    private final List<String> outcomes=new ArrayList<>();
    private int failures,skipped;
    public boolean succeeded(){return failures==0;}
    public boolean changed(){return inserted>0;}

    public OHealthWriter(Context app, ClassLoader loader, BooleanSupplier enabled) throws Exception {
        this(app,loader,enabled,null);
    }
    public OHealthWriter(Context app, ClassLoader loader, BooleanSupplier enabled,android.content.SharedPreferences settings) throws Exception {
        this.loader = loader; this.enabled = enabled;this.settings=settings;this.app=app;
        progress=app.getSharedPreferences("watchlink_health_sync_fingerprints_v1",Context.MODE_PRIVATE);
        db = HostDatabase.ohealth(loader, app);
        account = currentAccount();
        api = type("com.heytap.databaseengine.api.SportHealthDataAPI").getMethod("getInstance").invoke(null);
    }
    public String accountToken() throws Exception { return HuaweiHealthReader.hash(account); }
    private String currentAccount() throws Exception {
        Class<?> util = type("com.heytap.databaseengineservice.store.AccountUtil");
        String value = (String)HostDatabase.call(util.getField("INSTANCE").get(null), "getSsoid");
        if (value == null || value.isBlank() || value.equals("0") || value.startsWith("com."))
            throw new IllegalStateException("OPPO_LOGIN_REQUIRED");
        return value;
    }
    private void guard() throws Exception {
        if(android.os.SystemClock.elapsedRealtime()>deadline) throw new IllegalStateException("BATCH_DEADLINE");
        if (Thread.currentThread().isInterrupted() || !enabled.getAsBoolean()) throw new IllegalStateException("SYNC_DISABLED");
        if (writingMask != 0) HealthSyncConfig.requireEnabled(settings, writingMask);
        if (!account.equals(currentAccount())) throw new IllegalStateException("OPPO_ACCOUNT_CHANGED");
    }
    public void checkAccount()throws Exception{guard();}
    public String write(SyncBatch batch, boolean singleHeart, int requestedMask) throws Exception {
        HealthSyncConfig.requireEnabled(settings, requestedMask);
        writingMask = requestedMask;
        cloudWindow = new CloudWriteWindow(batch);
        try {
            return writeWindow(batch, singleHeart);
        } finally {
            cloudWindow = null;
            writingMask = 0;
        }
    }

    private String writeWindow(SyncBatch batch, boolean singleHeart) throws Exception {
        inserted=unchanged=failures=skipped=0;outcomes.clear();
        device = "WatchLink:" + batch.source();
        checkWritePolicy(null);
        List<SyncRecord> records = singleHeart ? batch.records().stream().filter(r -> r.kind() == SyncRecord.HEART)
                .sorted(Comparator.comparingLong(SyncRecord::start).reversed()).limit(1).toList() : batch.records();
        List<SleepTimeline.Night> nights=new ArrayList<>();
        isolated("活动",()->{activityMinutes(records,batch.from(),batch.until());writeKind(records,SyncRecord.ACTIVITY);verifyActivity(records,batch.from(),batch.until());});
        for(int kind:new int[]{SyncRecord.HEART,SyncRecord.OXYGEN,SyncRecord.STRESS})isolated(kind==SyncRecord.HEART?"心率":kind==SyncRecord.OXYGEN?"血氧":"压力",()->{if(kind==SyncRecord.HEART&&records.stream().anyMatch(r->r.kind()==SyncRecord.HEART))retireLegacyRestingHeartRate(batch.from(),batch.until());writeKind(records,kind);});
        isolated("睡眠",()->{nights.addAll(SleepTimeline.normalize(records));if(!nights.isEmpty())sleep(nights);sleepVitals(records,nights);});
        isolated("睡眠呼吸暂停",()->osa(records));
        isolated("HRV",()->{
            var imported = HrvImport.write(records, this::hrvOwnedByOtherDevice, this::writeHrvSamples);
            skipped += imported.skipped();
            hrvDays(imported.summaryRecords(), nights);
        });
        for(var r:records)if(r.kind()==SyncRecord.WRIST||r.kind()==SyncRecord.WRIST_NIGHT)isolated("腕温",()->{if(r.kind()==SyncRecord.WRIST)wrist(r);else wristNight(r);});
        if(records.stream().anyMatch(r->r.kind()==SyncRecord.BODY_TEMPERATURE))isolated("体温（本地）",()->{
            try(var store=new BodyTemperatureStore(app)) {for(var r:records)if(r.kind()==SyncRecord.BODY_TEMPERATURE){guard();if(store.put(account,device,r))inserted++;else unchanged++;}}
            ProbeLog.info("HEALTH_SYNC_BODY_TEMPERATURE_VERIFIED");
        });
        if(!singleHeart) {
            for(var r:batch.workouts())isolated("运动",()->
                    cloudWindow.withWorkout(r, () -> checkWorkoutOwner(r), () -> workout(r)));
            for(var r:batch.scales())isolated("体重秤",()->scale(r));
            for(var r:batch.ecgs())isolated("ECG",()->ecg(r));
        }
        if(inserted > 0 && CloudPolicyRuntime.ready())inRoomTransaction(()->CloudPolicy.settle(db,account));
        guard();
        ProbeLog.info("HEALTH_SYNC_WRITE_RESULT changed="+inserted+" unchanged="+unchanged+" skipped="+skipped+" failures="+failures);
        return (failures==0?"同步完成":"部分完成")+"：更新 "+inserted+" 条，已一致 "+unchanged+" 条，跳过 "+skipped+" 项\n"+String.join("\n",outcomes);
    }
    @FunctionalInterface private interface Work {void run()throws Exception;}
    private void isolated(String domain,Work work)throws Exception {
        guard();int changed=inserted,matched=unchanged;
        try{work.run();if(inserted>changed||unchanged>matched)outcomes.add(domain+"：更新 "+(inserted-changed)+"，一致 "+(unchanged-matched));}
        catch(Exception error){guard();Throwable cause=error;while(cause.getCause()!=null)cause=cause.getCause();String code=cause.getMessage();if(code==null||!code.matches("[A-Z_]{3,80}"))code=cause.getClass().getSimpleName();
            if(code.endsWith("OWNED_BY_OTHER_DEVICE")||code.equals("WORKOUT_OVERLAPS_OTHER_DEVICE")){skipped++;outcomes.add(domain+"：跳过（保留其他设备记录）");ProbeLog.info("HEALTH_SYNC_DOMAIN_SKIPPED domain="+domain+" code="+code);}
            else{failures++;outcomes.add(domain+"：未完成（"+code+"）");ProbeLog.info("HEALTH_SYNC_DOMAIN_FAILED domain="+domain+" code="+code);}}
    }
    private void writeKind(List<SyncRecord> records,int kind)throws Exception {
        List<Object> pending=new ArrayList<>();List<SyncRecord> expected=new ArrayList<>();
        for(var r:records)if(r.kind()==kind){guard();boolean retired=kind==SyncRecord.HEART&&r.mode()==4&&retireSupersededHeartSummary(r);if(matches(r)&&!retired){unchanged++;continue;}pending.add(model(r));expected.add(r);if(pending.size()==256){flush(table(kind),pending,expected);pending.clear();expected.clear();}}
        if(!pending.isEmpty())flush(table(kind),pending,expected);
    }
    /** One evolving estimate per source/day: native stats average visible type 4/5 rows.
     * Keeping an earlier provisional estimate would produce an average of averages. */
    private boolean retireSupersededHeartSummary(SyncRecord current)throws Exception {
        ZoneId zone=ZoneId.systemDefault();LocalDate day=Instant.ofEpochMilli(current.start()).atZone(zone).toLocalDate();
        long from=day.atStartOfDay(zone).toInstant().toEpochMilli(),until=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        String where="ssoid=? AND device_unique_id=? AND heart_rate_type=? AND display=1 AND sync_status!=2 AND data_created_timestamp>=? AND data_created_timestamp<? AND data_created_timestamp<>?";
        List<SyncRecord> old=new ArrayList<>();
        try(Cursor c=db.query("SELECT data_created_timestamp,heart_rate_value FROM DBHeartRate WHERE "+where+" LIMIT 30001",account,device,Integer.toString(current.mode()),Long.toString(from),Long.toString(until),Long.toString(current.start()))) {
            while(c.moveToNext()){if(old.size()>=30000)throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");old.add(new SyncRecord(SyncRecord.HEART,c.getLong(0),c.getLong(0)+1,c.getLong(1),0,0,current.mode(),zone.getId()));}
        }
        if(old.isEmpty())return false;
        var affected = new SyncBatch(device.substring("WatchLink:".length()), from, until, old);
        inRoomTransaction(affected, ()->db.execute("UPDATE DBHeartRate SET display=0,sync_status=0,updated=1 WHERE "+where,account,device,current.mode(),from,until,current.start()));
        inserted+=old.size();return true;
    }
    /** Retire only this bridge's pre-fix REST rows, never a native device's warning. */
    private void retireLegacyRestingHeartRate(long from,long until)throws Exception {
        guard();List<SyncRecord> legacy=new ArrayList<>();Set<LocalDate> days=new TreeSet<>();ZoneId zone=ZoneId.systemDefault();
        String where="ssoid=? AND device_unique_id=? AND heart_rate_type=6 AND display=1 AND sync_status!=2 AND data_created_timestamp>=? AND data_created_timestamp<?";
        try(Cursor c=db.query("SELECT data_created_timestamp,heart_rate_value FROM DBHeartRate WHERE "+where+" LIMIT 30001",account,device,Long.toString(from),Long.toString(until))) {
            while(c.moveToNext()) {if(legacy.size()>=30000)throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");long at=c.getLong(0);
                legacy.add(new SyncRecord(SyncRecord.HEART,at,at+1,c.getLong(1),0,0,6,zone.getId()));days.add(Instant.ofEpochMilli(at).atZone(zone).toLocalDate());}
        }
        if(legacy.isEmpty())return;
        // Publish protection BEFORE marking any old row or merged day pending again. The
        // old timestamp/date can differ from the corrected source batch's current samples.
        var affected = new SyncBatch(device.substring("WatchLink:".length()), from, until, legacy);
        final int[] retired={0};
        inRoomTransaction(affected, ()->{
            retired[0]=db.execute("UPDATE DBHeartRate SET display=0,sync_status=0,updated=1 WHERE "+where,account,device,from,until);
            for(LocalDate day:days) {
                long start=day.atStartOfDay(zone).toInstant().toEpochMilli(),end=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
                // Also retain warnings if a partial window still has visible rows from this
                // source. The last affected window will remove the metadata safely.
                try(Cursor c=db.query("SELECT 1 FROM DBHeartRate WHERE ssoid=? AND heart_rate_type=6 AND display=1 AND data_created_timestamp>=? AND data_created_timestamp<? LIMIT 1",account,Long.toString(start),Long.toString(end))) {if(c.moveToFirst())continue;}
                int date=day.getYear()*10000+day.getMonthValue()*100+day.getDayOfMonth();
                Map<Long,String> metadata=new LinkedHashMap<>();
                try(Cursor c=db.query("SELECT _id,metadata FROM DBHeartRateDataStatTable WHERE ssoid=? AND date=? AND sync_status!=2",account,Integer.toString(date))) {
                    while(c.moveToNext())if(!c.isNull(1)&&!c.getString(1).isBlank()) {
                        org.json.JSONObject json=new org.json.JSONObject(c.getString(1));
                        if(!json.has("lowHRWarnMax")&&!json.has("lowHRWarnMin"))continue;
                        json.remove("lowHRWarnMax");json.remove("lowHRWarnMin");metadata.put(c.getLong(0),json.toString());
                    }
                }
                for(var entry:metadata.entrySet())db.execute("UPDATE DBHeartRateDataStatTable SET metadata=?,sync_status=0,updated=1 WHERE ssoid=? AND _id=? AND date=? AND sync_status!=2",entry.getValue(),account,entry.getKey(),date);
            }
        });
        inserted+=retired[0];ProbeLog.info("HEALTH_SYNC_REST_LEGACY_RETIRED rows="+retired[0]+" days="+days.size());
    }
    private Map<Long,long[]> readActivityMinutes(long from,long until)throws Exception {
        Map<Long,long[]> result=new HashMap<>();
        try(Cursor c=db.query("SELECT start_time,end_time,steps,distance,calories,sport_mode,display,sync_status,workout FROM DBSportDataDetail WHERE ssoid=? AND device_unique_id=? AND start_time>=? AND start_time<?",account,device,Long.toString(from),Long.toString(until))) {
            while(c.moveToNext())result.put(c.getLong(0),new long[]{c.getLong(1),c.getLong(2),c.getLong(3),c.getLong(4),c.getLong(5),c.getLong(6),c.getLong(7),c.getLong(8)});
        }
        return result;
    }
    private boolean sameMinute(long[] old,SyncRecord r) {return old!=null&&old[0]==r.end()&&old[1]==r.value()&&old[2]==r.distance()&&old[3]==r.calories()&&old[4]==0&&old[7]==r.mode();}
    private void activityMinutes(List<SyncRecord> records,long from,long until)throws Exception {
        var minutes=records.stream().filter(r->r.kind()==SyncRecord.ACTIVITY_MINUTE).toList();if(minutes.isEmpty())return;
        guard();Map<Long,long[]> old=readActivityMinutes(from,until);Map<Long,SyncRecord> repairs=new HashMap<>();List<SyncRecord> changes=new ArrayList<>();
        for(var r:minutes) {
            long[] previous=old.get(r.start());
            if(previous!=null&&(previous[5]==2||previous[6]==2)){unchanged++;continue;}
            if(sameMinute(previous,r)){unchanged++;continue;}
            changes.add(r);if(previous!=null)repairs.put(r.start(),r);
        }
        // Native merge replaces existing source values only when calories grow. Repair decreases and
        // same-calorie step revisions inside the host Room transaction, then run native merge/stat again.
        if(!repairs.isEmpty())inRoomTransaction(()->{
            for(var r:repairs.values()) {
                int count=db.update("DBSportDataDetail",Map.of("end_time",r.end(),"steps",r.value(),"distance",r.distance(),"calories",r.calories(),"sport_mode",0,"workout",r.mode(),"sync_status",0,"updated",1),
                        "ssoid=? AND device_unique_id=? AND start_time=? AND display!=2 AND sync_status!=2",account,device,r.start());
                if(count!=1)throw new IllegalStateException("ACTIVITY_MINUTE_UPDATE_FAILED");
            }
        });
        List<Object> pending=new ArrayList<>();
        for(var r:changes) {
            Object row=fresh("SportDataDetail");identity(row);set(row,"setDeviceType","HuaweiWatch");set(row,"setStartTimestamp",r.start());set(row,"setEndTimestamp",r.end());
            set(row,"setSportMode",0);set(row,"setWorkout",r.mode());set(row,"setSteps",(int)r.value());set(row,"setDistance",(int)r.distance());set(row,"setCalories",r.calories());set(row,"setDisplay",1);set(row,"setSyncStatus",0);set(row,"setTimezone",offset(r.start(),r.zone()));pending.add(row);
            if(pending.size()==256){insert(1001,pending);pending.clear();}
        }
        if(!pending.isEmpty())insert(1001,pending);
        Map<Long,long[]> actual=readActivityMinutes(from,until);
        for(var r:minutes){long[] v=actual.get(r.start());if(v!=null&&(v[5]==2||v[6]==2))continue;if(!sameMinute(v,r))throw new IllegalStateException("ACTIVITY_MINUTE_READBACK_MISMATCH");}
        inserted+=changes.size();ProbeLog.info("HEALTH_SYNC_ACTIVITY_MINUTES_VERIFIED count="+minutes.size()+" changed="+changes.size());
    }
    private void verifyActivity(List<SyncRecord> records,long from,long until)throws Exception {
        if(records.stream().noneMatch(r->r.kind()==SyncRecord.ACTIVITY_MINUTE||r.kind()==SyncRecord.ACTIVITY))return;
        guard();int exact=0,additional=0;
        for(var r:records)if(r.kind()==SyncRecord.ACTIVITY) {
            if(!matches(r))throw new IllegalStateException("ACTIVITY_DAY_READBACK_MISMATCH");
            try(Cursor c=db.query("SELECT total_steps,total_distance,total_calories FROM DBSportDataStat WHERE ssoid=? AND date=? AND sport_mode=-2",account,Integer.toString(dateKey(r.start(),r.zone())))) {
                if(!c.moveToFirst()||c.getLong(0)<r.value()||c.getLong(1)<r.distance()||c.getLong(2)<r.calories())throw new IllegalStateException("ACTIVITY_NATIVE_TOTAL_BELOW_SOURCE");
                if(c.getLong(0)==r.value()&&c.getLong(1)==r.distance()&&c.getLong(2)==r.calories())exact++;else additional++;
            }
        }
        if (records.stream().noneMatch(r -> r.kind() == SyncRecord.ACTIVITY_MINUTE)) {
            ProbeLog.info("HEALTH_SYNC_ACTIVITY_TOTALS_VERIFIED exactTotalDays="+exact+" additionalNativeDays="+additional);
            return;
        }
        Object option=type("com.heytap.databaseengine.option.DataReadOption").getConstructor().newInstance();
        set(option,"setSsoid",account);set(option,"setDataTable",1001);set(option,"setStartTime",from);set(option,"setEndTime",until-1);set(option,"setGroupUnitType",11);set(option,"setReadSportMode",-2);
        Object read=HostDatabase.call(api,"readSportHealthData",new Class<?>[]{option.getClass()},option);
        Object result=HostDatabase.call(HostDatabase.call(read,"timeout",new Class<?>[]{long.class,TimeUnit.class},30L,TimeUnit.SECONDS),"blockingFirst");
        if(((Number)HostDatabase.call(result,"getErrorCode")).intValue()!=0||!(HostDatabase.call(result,"getObj") instanceof List<?> bins)||bins.isEmpty())throw new IllegalStateException("ACTIVITY_CHART_READBACK_EMPTY");
        ProbeLog.info("HEALTH_SYNC_ACTIVITY_CHART_VERIFIED bins="+bins.size()+" exactTotalDays="+exact+" additionalNativeDays="+additional);
    }
    /** The same native 1002/group 4/aggregate 108 query used by SportDataAdapter's cache fallback. */
    public boolean refreshActivityCache()throws Exception {
        guard();long start=LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Object option=type("com.heytap.databaseengine.option.DataReadOption").getConstructor().newInstance();
        set(option,"setSsoid",account);set(option,"setStartTime",start);set(option,"setEndTime",start);set(option,"setDataTable",1002);set(option,"setReadSportMode",-2);set(option,"setGroupUnitType",4);set(option,"setAggregateType",108);
        Object stream=HostDatabase.call(api,"readSportHealthData",new Class<?>[]{option.getClass()},option);
        Object result=HostDatabase.call(HostDatabase.call(stream,"timeout",new Class<?>[]{long.class,TimeUnit.class},10L,TimeUnit.SECONDS),"blockingFirst");
        if(((Number)HostDatabase.call(result,"getErrorCode")).intValue()!=0)return false;
        Object value=HostDatabase.call(result,"getObj");if(!(value instanceof List<?> rows)||rows.size()!=1)return false;Object row=rows.get(0);
        android.content.ContentValues values=new android.content.ContentValues();
        values.put("step",((Number)HostDatabase.call(row,"getTotalSteps")).longValue());
        values.put("distance",((Number)HostDatabase.call(row,"getTotalDistance")).doubleValue()/1000);
        values.put("calorie",((Number)HostDatabase.call(row,"getTotalCalories")).doubleValue()/1000);
        guard();boolean updated=app.getContentResolver().update(android.net.Uri.parse("content://com.heytap.health.sporthealthprovider/self/sport"),values,null,null)>0;
        if(updated)ProbeLog.info("HEALTH_SYNC_HOME_CACHE_REFRESHED");
        return updated;
    }
    /** Invalidate native provider consumers; do not start the module or replace adapters. */
    public void notifyWidgetProviders(int changedMask)throws Exception {
        guard();
        OHealthWidgetSignals.Plan plan=OHealthWidgetSignals.forChangedMask(changedMask);
        if(!plan.notifySelfSportWhenCacheSkipped()&&plan.providerPaths().isEmpty()
                &&!plan.broadcastSleepRefresh()&&!plan.broadcastWorkoutRefresh())return;
        boolean selfSportUpdated=false;
        if(plan.refreshActivityCache())try {selfSportUpdated=refreshActivityCache();}
        catch(Exception error){ProbeLog.info("HEALTH_SYNC_HOME_CACHE_FAILED error="+error.getClass().getSimpleName());}
        // Do not duplicate the successful provider update's self/sport notification.
        if(!selfSportUpdated&&plan.notifySelfSportWhenCacheSkipped())notifyWidgetPath("self/sport");
        for(String path:plan.providerPaths())notifyWidgetPath(path);
        if(plan.broadcastSleepRefresh())try {
            app.sendBroadcast(new android.content.Intent("com.heytap.health.sleep.ACTION_SLEEP_STAT_REFRESH")
                    .setPackage(app.getPackageName()));
        }catch(Exception error){ProbeLog.info("HEALTH_SYNC_WIDGET_BROADCAST_FAILED kind=sleep error="+error.getClass().getSimpleName());}
        if(plan.broadcastWorkoutRefresh())try {
            app.sendBroadcast(new android.content.Intent("com.heytap.health.action_data_refresh")
                    .setPackage(app.getPackageName()).putExtra("refresh_type",2));
        }catch(Exception error){ProbeLog.info("HEALTH_SYNC_WIDGET_BROADCAST_FAILED kind=workout error="+error.getClass().getSimpleName());}
        ProbeLog.info("HEALTH_SYNC_WIDGET_NOTIFIED mask="+changedMask+" paths="+plan.providerPaths().size()
                +" self="+!selfSportUpdated+" sleep="+plan.broadcastSleepRefresh()+" workout="+plan.broadcastWorkoutRefresh());
    }
    private void notifyWidgetPath(String path) {
        try {
            app.getContentResolver().notifyChange(android.net.Uri.parse("content://com.heytap.health.sporthealthprovider/"+path),null);
        }catch(Exception error){ProbeLog.info("HEALTH_SYNC_WIDGET_NOTIFY_FAILED path="+path+" error="+error.getClass().getSimpleName());}
    }
    private void ecg(EcgRecord r)throws Exception {
        guard();
        try(Cursor c=db.query("SELECT display FROM DBECGRecord WHERE ssoid=? AND device_unique_id=? AND start_time_stamp=? AND end_time_stamp=?",account,device,Long.toString(r.start()),Long.toString(r.end()))) {
            if(c.moveToFirst()&&c.getInt(0)==2){unchanged++;return;}
        }
        if(ecgMatches(r)){unchanged++;return;}
        try(Cursor c=db.query("SELECT 1 FROM DBECGRecord WHERE ssoid=? AND device_unique_id=? AND start_time_stamp=?",account,device,Long.toString(r.start()))) {if(c.moveToFirst())throw new IllegalStateException("ECG_SOURCE_REVISION_REQUIRES_REVIEW");}
        Object row=fresh("ECGRecord");identity(row);set(row,"setStartTimestamp",r.start());set(row,"setEndTimestamp",r.end());set(row,"setEcgStartTimestamp",r.start());set(row,"setAvgHeartRate",r.averageHeart());set(row,"setData",EcgPayload.encode(r));set(row,"setSyncStatus",0);
        insert(1012,List.of(row));if(!ecgMatches(r))throw new IllegalStateException("ECG_READBACK_MISMATCH");inserted++;
        ProbeLog.info("HEALTH_SYNC_ECG_VERIFIED samples="+r.samples().size());
    }
    private boolean ecgMatches(EcgRecord expected)throws Exception {
        try(Cursor c=db.query("SELECT avg_heart_rate,data,client_data_id FROM DBECGRecord WHERE ssoid=? AND device_unique_id=? AND start_time_stamp=? AND end_time_stamp=?",account,device,Long.toString(expected.start()),Long.toString(expected.end()))) {
            if(!c.moveToFirst())return false;if(c.getInt(0)!=expected.averageHeart()||c.isNull(2)||c.getString(2).isBlank())return false;
            String payload=SequenceCodec.ohealth(c.getString(1));
            return expected.equals(EcgPayload.decode(payload));
        }
    }
    private void wrist(SyncRecord r) throws Exception {
        guard();long oldEnd=0;
        try(Cursor c=db.query("SELECT value,end_timestamp,confidence,base_line,status,display FROM DBWristTemperature WHERE ssoid=? AND data_client=? AND start_timestamp=?",
                account,device,Long.toString(r.start()))) {
            if(c.moveToFirst()) {
                if(c.getInt(5)!=1){unchanged++;return;}
                if(c.getInt(0)==r.value()&&c.getLong(1)==r.end()&&c.getInt(2)==0&&c.getInt(3)==0&&c.getInt(4)==0){unchanged++;return;}
                if(c.getInt(2)!=0||c.getInt(3)!=0||c.getInt(4)!=0)throw new IllegalStateException("WRIST_NATIVE_METADATA_CHANGED");
                oldEnd=c.getLong(1);
            }
        }
        if(oldEnd>0) {
            inRoomTransaction(()->{
                int count=db.update("DBWristTemperature",Map.of("value",r.value(),"end_timestamp",r.end(),"sync_status",0),
                        "ssoid=? AND data_client=? AND start_timestamp=? AND display=1 AND confidence=0 AND base_line=0 AND status=0",account,device,r.start());
                if(count!=1)throw new IllegalStateException("WRIST_UPDATE_FAILED");
            });
        } else {
            Object row=fresh("wristtemperature.WristTemperature");
            set(row,"setSsoid",account);set(row,"setDataClient",device);set(row,"setStartTimestamp",r.start());set(row,"setEndTimestamp",r.end());
            set(row,"setValue",(int)r.value()); // Native 1/100 C. Keep confidence/status/baseLine at their default 0.
            insert(1063,List.of(row));
        }
        try(Cursor c=db.query("SELECT value,confidence,base_line,status,display,end_timestamp FROM DBWristTemperature WHERE ssoid=? AND data_client=? AND start_timestamp=?",
                account,device,Long.toString(r.start()))) {
            if(!c.moveToFirst()||c.getInt(0)!=r.value()||c.getInt(1)!=0||c.getInt(2)!=0||c.getInt(3)!=0||c.getInt(4)!=1||c.getLong(5)!=r.end())
                throw new IllegalStateException("WRIST_READBACK_MISMATCH");
        }
        inserted++;ProbeLog.info("HEALTH_SYNC_WRIST_VERIFIED");
    }
    private void wristNight(SyncRecord r)throws Exception {
        guard();int date=dateKey(r.start(),r.zone());boolean existing=false;
        try(Cursor c=db.query("SELECT data_client,value,day_baseline_value FROM DBWristTemperatureStat WHERE ssoid=? AND date=?",account,Integer.toString(date))) {
            if(c.moveToFirst()) {if(!device.equals(c.getString(0)))throw new IllegalStateException("WRIST_NIGHT_OWNED_BY_OTHER_DEVICE");if(c.getLong(1)==r.value()&&c.getLong(2)==r.distance()){unchanged++;return;}existing=true;}
        }
        Object row=fresh("wristtemperature.WristTemperatureStat");set(row,"setSsoid",account);set(row,"setDataClient",device);set(row,"setDate",date);set(row,"setTimezone",offset(r.start(),r.zone()));
        set(row,"setWristTemperature",(int)r.value());set(row,"setDayBaseLineWristTemperature",(int)r.distance());
        // Huawei provides no OPPO confidence flag or extrema. Keep these absent; the read adapter
        // recognizes source-bound rows with a real paired baseline instead of inventing confidence.
        set(row,"setConfidence",0);set(row,"setMin",0);set(row,"setMax",0);set(row,"setSyncStatus",0);
        if(existing)inRoomTransaction(()->{if(db.update("DBWristTemperatureStat",Map.of("value",r.value(),"day_baseline_value",r.distance(),"sync_status",0),"ssoid=? AND data_client=? AND date=?",account,device,date)!=1)throw new IllegalStateException("WRIST_NIGHT_UPDATE_FAILED");});
        else insert(1064,List.of(row));
        try(Cursor c=db.query("SELECT value,day_baseline_value FROM DBWristTemperatureStat WHERE ssoid=? AND data_client=? AND date=?",account,device,Integer.toString(date))) {
            if(!c.moveToFirst()||c.getLong(0)!=r.value()||c.getLong(1)!=r.distance())throw new IllegalStateException("WRIST_NIGHT_READBACK_MISMATCH");
        }
        inserted++;
    }
    private void scale(ScaleRecord r) throws Exception {
        guard(); String origin="WatchLink:"+r.source(),id=HuaweiHealthReader.hash("scale:"+origin+":"+r.time()).substring(0,32);
        try(Cursor c=db.query("SELECT weight_id,user_tag_id,deleted FROM DBWeightBodyFatTable WHERE ssoid=? AND device_unique_id=? AND measurement_timestamp=?",
                account,origin,Long.toString(r.time()))) {
            if(c.moveToFirst()) {
                if(!account.equals(c.getString(1)))throw new IllegalStateException("SCALE_MEMBER_CHANGED");
                id=c.getString(0); boolean deleted=c.getInt(2)!=0;
                if(c.moveToNext())throw new IllegalStateException("SCALE_KEY_AMBIGUOUS");
                if(deleted){unchanged++;return;} // Respect user deletions after import.
            }
        }
        if(scaleMatches(r,origin)){unchanged++;return;}
        try(Cursor c=db.query("SELECT 1 FROM DBWeightBodyFatTable WHERE ssoid=? AND user_tag_id=? AND device_unique_id<>? AND measurement_timestamp=? AND deleted=0 LIMIT 1",
                account,account,origin,Long.toString(r.time()))) {
            if(c.moveToFirst())throw new IllegalStateException("SCALE_TIMESTAMP_OWNED_BY_OTHER_DEVICE");
        }
        Object row=fresh("weight.WeightBodyFat");
        set(row,"setSsoid",account);set(row,"setUserTagId",account);set(row,"setSubAccount",1);
        set(row,"setDeviceUniqueId",origin);set(row,"setDeviceName","华为运动健康体重秤");
        set(row,"setWeightId",id);set(row,"setWeight",r.grams());set(row,"setMeasurementTime",r.time());set(row,"setModifiedTime",System.currentTimeMillis());
        // Verified bodyComposition schema v1. Leave source/vendor, impedance and personal profile unset.
        setBoxed(row,"setStandardVersion",Long.class,1L);
        if(r.values().containsKey(2022))set(row,"setBmi",ScaleRecord.decimal(r.values().get(2022)));
        if(r.values().containsKey(2001))setBoxed(row,"setBodyFatRate",Integer.class,(int)Math.round(r.values().get(2001)*100));
        if(r.values().containsKey(2051))set(row,"setHeartRate",ScaleRecord.decimal(r.values().get(2051)));
        set(row,"setBodyCompositionDetail",scaleComposition(r));
        insert(1021,List.of(row));
        if(!scaleMatches(r,origin))throw new IllegalStateException("SCALE_READBACK_MISMATCH");
        inserted++; ProbeLog.info("HEALTH_SYNC_SCALE_VERIFIED fields="+r.values().size());
    }
    private String scaleComposition(ScaleRecord r) throws Exception {
        org.json.JSONArray values=new org.json.JSONArray();
        for(var e:new TreeMap<>(r.values()).entrySet())if(ScaleRecord.metric(e.getKey())>=0)
            values.put(new org.json.JSONObject().put("metricCode",ScaleRecord.metric(e.getKey())).put("value",e.getValue()));
        return new org.json.JSONObject().put("bodyComposition",values).toString();
    }
    private boolean scaleMatches(ScaleRecord r,String origin) throws Exception {
        try(Cursor c=db.query("SELECT weight,bmi,body_fat_rate,body_composition_detail,heart_rate FROM DBWeightBodyFatTable"
                +" WHERE ssoid=? AND user_tag_id=? AND device_unique_id=? AND measurement_timestamp=? AND deleted=0",
                account,account,origin,Long.toString(r.time()))) {
            if(!c.moveToFirst())return false;
            if(!r.grams().equals(c.getString(0)))return false;
            if(r.values().containsKey(2022)&&(c.isNull(1)||Math.abs(Double.parseDouble(c.getString(1))-r.values().get(2022))>0.000001))return false;
            if(r.values().containsKey(2001)&&(c.isNull(2)||c.getInt(2)!=Math.round(r.values().get(2001)*100)))return false;
            if(r.values().containsKey(2051)&&(c.isNull(4)||Double.parseDouble(c.getString(4))!=r.values().get(2051)))return false;
            if(c.isNull(3))return false;
            var parts=new org.json.JSONObject(c.getString(3)).optJSONArray("bodyComposition"); if(parts==null)return false;
            Map<Integer,Double> metrics=new HashMap<>();
            for(int i=0;i<parts.length();i++){var part=parts.getJSONObject(i);metrics.put(part.getInt("metricCode"),part.getDouble("value"));}
            for(var e:r.values().entrySet()) {int metric=ScaleRecord.metric(e.getKey()); if(metric>=0&&(!metrics.containsKey(metric)||Math.abs(metrics.get(metric)-e.getValue())>0.000001))return false;}
            if(c.moveToNext())throw new IllegalStateException("SCALE_KEY_AMBIGUOUS");
            return true;
        }
    }
    private boolean hrvOwnedByOtherDevice(long timestamp) throws Exception {
        guard();
        try (Cursor c = db.query("SELECT 1 FROM DBPhysicalMentalStatus WHERE ssoid=? AND data_client<>? AND start_timestamp=? AND display=1 LIMIT 1",
                account, device, Long.toString(timestamp))) {
            return c.moveToFirst();
        }
    }

    private void writeHrvSamples(List<SyncRecord> samples) throws Exception {
        List<Object> pending = new ArrayList<>();
        List<SyncRecord> expected = new ArrayList<>();
        for (var r : samples) {
            guard();
            if (hrvMatches(r)) { unchanged++; continue; }
            Object row=fresh("physicalMental.PhysicalMentalStatus");
            set(row,"setSsoid",account); set(row,"setDataClient",device); set(row,"setDataCreatedTimestamp",r.start());
            set(row,"setValue",(int)r.value()); set(row,"setType",0); set(row,"setDisplay",1);
            pending.add(row); expected.add(r);
        }
        if (!pending.isEmpty()) flushHrv(pending, expected);
    }
    private void hrvDays(List<SyncRecord> records,List<SleepTimeline.Night> nights)throws Exception {
        Map<Integer,long[]> expected=new TreeMap<>();
        for(var d:HrvStats.summarize(records,ZoneId.systemDefault()))expected.put(d.date(),new long[]{d.average(),d.minimum(),d.maximum(),-1,-1,-1});
        for(var n:SleepTimeline.mainByDay(nights).values())for(var r:records)if(r.kind()==SyncRecord.SLEEP_HRV&&r.end()==n.end()) {
            long[] v=expected.computeIfAbsent(n.dateKey(),k->new long[]{-1,-1,-1,-1,-1,-1});v[3]=r.value();v[4]=r.distance();v[5]=r.calories();
        }
        String[] fields={"setAvgHrv","setMinHrv","setMaxHrv","setAvgSleepHrv","setMinSleepHrv","setMaxSleepHrv"};
        for(var e:expected.entrySet()) {
            guard();if(hrvCombinedMatches(e.getKey(),e.getValue())){unchanged++;continue;}
            Object row=fresh("physicalMental.PhysicalMentalStat");set(row,"setSsoid",account);set(row,"setDataClient",device);set(row,"setDate",e.getKey());
            for(int i=0;i<6;i++)if(e.getValue()[i]>=0)set(row,fields[i],(int)e.getValue()[i]);insert(1074,List.of(row));
            if(!hrvCombinedMatches(e.getKey(),e.getValue()))inRoomTransaction(()->{
                String[] columns={"avg_hrv","min_hrv","max_hrv","avg_sleep_hrv","min_sleep_hrv","max_sleep_hrv"};
                Map<String,Object> values=new LinkedHashMap<>();values.put("sync_status",0);
                for(int i=0;i<6;i++)if(e.getValue()[i]>=0)values.put(columns[i],e.getValue()[i]);
                if(db.update("DBPhysicalMentalStat",values,"ssoid=? AND data_client=? AND date=?",account,device,e.getKey())!=1)throw new IllegalStateException("HRV_DAY_UPDATE_FAILED");
            });
            if(!hrvCombinedMatches(e.getKey(),e.getValue()))throw new IllegalStateException("HRV_DAY_READBACK_MISMATCH");inserted++;
        }
    }
    private boolean hrvCombinedMatches(int date,long[] values)throws Exception {
        try(Cursor c=db.query("SELECT avg_hrv,min_hrv,max_hrv,avg_sleep_hrv,min_sleep_hrv,max_sleep_hrv FROM DBPhysicalMentalStat WHERE ssoid=? AND data_client=? AND date=?",account,device,Integer.toString(date))) {
            if(!c.moveToFirst())return false;for(int i=0;i<6;i++)if(values[i]>=0&&values[i]!=c.getLong(i))return false;return !c.moveToNext();
        }
    }
    private void flushHrv(List<Object> pending,List<SyncRecord> expected) throws Exception {
        insert(1073,pending);
        for(var r:expected)if(!hrvMatches(r))throw new IllegalStateException("HRV_READBACK_MISMATCH");
        inserted+=pending.size();
    }
    private boolean hrvMatches(SyncRecord r) throws Exception {
        try(Cursor c=db.query("SELECT value,stress,stress_state,display FROM DBPhysicalMentalStatus WHERE ssoid=? AND data_client=? AND start_timestamp=? AND type=0",account,device,Long.toString(r.start()))) {
            if(!c.moveToFirst())return false;
            boolean same=c.getLong(0)==r.value()&&c.getInt(1)==0&&c.getInt(2)==0&&c.getInt(3)==1;
            if(c.moveToNext())throw new IllegalStateException("HRV_KEY_AMBIGUOUS"); return same;
        }
    }

    private void checkWorkoutOwner(WorkoutRecord r) throws Exception {
        guard();
        // The native merge may hide overlapping records from other devices. Do not enter that path.
        try(Cursor c=db.query("SELECT 1 FROM DBOneTimeSport WHERE ssoid=? AND device_unique_id<>? AND display=1"
                +" AND start_time<? AND end_time>? LIMIT 1",account,device,Long.toString(r.end()+300000),Long.toString(r.start()-300000))) {
            if(c.moveToFirst())throw new IllegalStateException("WORKOUT_OVERLAPS_OTHER_DEVICE");
        }
    }
    private void workout(WorkoutRecord r) throws Exception {
        int mode=WorkoutRecord.mode(r.sourceType());
        org.json.JSONObject metadata=new org.json.JSONObject();
        metadata.put("sportMode",mode); metadata.put("sportName",WorkoutRecord.label(r.sourceType()));
        metadata.put("totalTime",r.duration()); metadata.put("totalCalories",r.calories()); metadata.put("totalDistance",r.distance());
        metadata.put("hasTrackPoint",!r.track().points().isEmpty());
        if(!r.track().points().isEmpty())metadata.put("coordinate",r.track().coordinate());
        if(r.steps()>0||r.averagePace()>0) {
            metadata.put("totalSteps",r.steps());
            if(r.averagePace()>0)metadata.put("avgPace",r.averagePace());
            if(r.bestPace()>0)metadata.put("bestPace",r.bestPace());
        } else {
            metadata.put("trainedDuration",r.duration()); metadata.put("trainedCalorie",r.calories());
        }
        if(r.averageHeart()>0)metadata.put("avgHeartRate",r.averageHeart());
        if(r.averageCadence()>0)metadata.put("avgStepRate",r.averageCadence());
        if(r.bestCadence()>0)metadata.put("bestStepRate",r.bestCadence());
        if(!r.detail().laps().isEmpty()){
            // Native PaceCard reads full-kilometre durations from RunExtra even when seg
            // is present. Its final partial kilometre is calculated from the real summary.
            org.json.JSONArray kilometres=new org.json.JSONArray();
            for(var lap:r.detail().laps()){if(lap.meters()!=1000)break;kilometres.put(lap.seconds());}
            org.json.JSONObject extra=new org.json.JSONObject().put("subType",2);
            if(kilometres.length()>0)extra.put("kmPace",kilometres);
            metadata.put("runExtra",extra.toString());
        }
        if(workoutMatches(r,metadata)) { unchanged++; return; }
        Object row=fresh("OneTimeSport"); identity(row);
        set(row,"setDeviceType",r.track().deviceType()); set(row,"setStartTimestamp",r.start()); set(row,"setEndTimestamp",r.end());
        set(row,"setSportMode",mode); set(row,"setDisplay",1); set(row,"setSyncStatus",0);
        set(row,"setVersion",100); // Native SportRecordBuilder / ie.l format for independent metric columns.
        set(row,"setTimezone",offset(r.start(),r.zone()));
        set(row,"setClientDataId",HuaweiHealthReader.hash(device+":"+r.sourceType()+":"+r.start()).substring(0,32));
        set(row,"setMetaData",metadata.toString());
        final String payload;
        if (!r.track().points().isEmpty() || !r.detail().isEmpty()) {
            var files = workoutFiles();
            String id = (String)HostDatabase.call(row,"getClientDataId");
            // Aligned detail may overwrite an existing native file before Room insert.
            if (r.detail().aligned()) checkWritePolicy(null);
            payload = files.write(r, id);
        } else payload = null;
        if(payload!=null)set(row,"setData",payload);
        insert(1004,List.of(row));
        if(!workoutMatches(r,metadata)){
            // 6.11.11 SequenceDataMerge updates existing data only for .pbce. Preserve
            // sparse native CSV by correcting just our own visible row, then invoke the
            // native path again so its data cache/statistics see the corrected payload.
            inRoomTransaction(()->{
                Map<String,Object> revision=new LinkedHashMap<>();revision.put("data_version",100);revision.put("device_category",r.track().deviceType());revision.put("sync_status",0);revision.put("updated",1);if(payload!=null)revision.put("data",payload);
                int count=db.update("DBOneTimeSport",revision,
                    "ssoid=? AND device_unique_id=? AND start_time=? AND end_time=? AND sport_mode=? AND display=1 AND sync_status!=2",
                    account,device,r.start(),r.end(),mode);
                if(count!=1)throw new IllegalStateException("WORKOUT_DETAIL_UPDATE_FAILED");
            });
            insert(1004,List.of(row));
        }
        if(!workoutMatches(r,metadata))throw new IllegalStateException("WORKOUT_READBACK_MISMATCH");
        inserted++; ProbeLog.info("HEALTH_SYNC_WORKOUT_WRITTEN mode="+mode);
    }
    private OHealthWorkoutFiles workoutFiles()throws Exception {
        if(workoutFiles==null)workoutFiles=new OHealthWorkoutFiles(loader,io.github.watchlink.xposed.OHealthSymbolResolver.resolve(app));return workoutFiles;
    }
    private boolean workoutMatches(WorkoutRecord r,org.json.JSONObject expected) throws Exception {
        try(Cursor c=db.query("SELECT end_time,meta_data,display,data,data_version FROM DBOneTimeSport WHERE ssoid=? AND device_unique_id=? AND start_time=? AND sport_mode=?",
                account,device,Long.toString(r.start()),Integer.toString(WorkoutRecord.mode(r.sourceType())))) {
            if(!c.moveToFirst())return false;
            if(c.getLong(0)!=r.end())throw new IllegalStateException("WORKOUT_BOUNDARY_REVISION_UNSUPPORTED");
            if(c.getInt(2)!=1)throw new IllegalStateException("WORKOUT_HIDDEN_BY_USER_OR_NATIVE");
            org.json.JSONObject actual=new org.json.JSONObject(c.getString(1)); boolean same=c.getInt(4)==100;
            for(var keys=expected.keys();keys.hasNext();) { String key=keys.next(); boolean match=expected.get(key).toString().equals(actual.optString(key));if(!match)ProbeLog.info("HEALTH_SYNC_WORKOUT_METADATA_DIFF field="+key);same&=match; }
            if(same&&(!r.track().points().isEmpty()||!r.detail().isEmpty()))same=workoutFiles().matches(c.getString(3),r);
            if(c.moveToNext())throw new IllegalStateException("WORKOUT_KEY_AMBIGUOUS");
            return same;
        }
    }
    private void flush(int table, List<Object> rows, List<SyncRecord> expected) throws Exception {
        insert(table, rows);
        for (SyncRecord r : expected) if (!matches(r)) throw new IllegalStateException("NATIVE_READBACK_MISMATCH");
        inserted += rows.size();
    }
    private static int table(int kind) {
        return switch(kind) { case SyncRecord.HEART -> 1008; case SyncRecord.OXYGEN -> 1014;
            case SyncRecord.STRESS -> 1017; case SyncRecord.ACTIVITY -> 1002; default -> throw new IllegalArgumentException(); };
    }
    private Object model(SyncRecord r) throws Exception {
        Object row = fresh(switch(r.kind()) {
            case SyncRecord.HEART -> "HeartRate";
            case SyncRecord.OXYGEN -> "bloodoxygensaturation.BloodOxygenSaturation";
            case SyncRecord.STRESS -> "stress.Stress";
            case SyncRecord.ACTIVITY -> "SportDataStat";
            default -> throw new IllegalArgumentException();
        });
        identity(row); set(row, "setSyncStatus", 0);
        if (r.kind() == SyncRecord.ACTIVITY) {
            set(row, "setDate", dateKey(r.start(), r.zone())); set(row, "setSportMode", -3);
            set(row, "setTotalSteps", (int)r.value()); set(row, "setTotalDistance", (int)r.distance());
            set(row, "setTotalCalories", r.calories()); set(row, "setTimezone", offset(r.start(), r.zone()));
            set(row, "setUpdateTimestamp", r.end());
        } else {
            set(row, "setDataCreatedTimestamp", r.start()); set(row, "setDisplay", 1);
            String prefix = switch(r.kind()) { case SyncRecord.HEART -> "HeartRate"; case SyncRecord.OXYGEN -> "BloodOxygenSaturation"; default -> "Stress"; };
            set(row, "set" + prefix + "Type", r.mode()); set(row, "set" + prefix + "Value", (int)r.value());
            if (r.kind() == SyncRecord.HEART) setBoxed(row, "setReliability", Integer.class, 1);
            if (r.kind() == SyncRecord.STRESS) set(row, "setDeviceName", "Huawei via WatchLink");
        }
        return row;
    }
    private boolean matches(SyncRecord r) throws Exception {
        String table, columns, where;
        switch (r.kind()) {
            case SyncRecord.HEART -> { table="DBHeartRate"; columns="heart_rate_value"; where="data_created_timestamp=? AND heart_rate_type=?"; }
            case SyncRecord.OXYGEN -> { table="DBBloodOxygenSaturation"; columns="blood_oxygen_saturation_value"; where="data_created_timestamp=? AND blood_oxygen_saturation_type=?"; }
            case SyncRecord.STRESS -> { table="DBStressTable"; columns="stress_value"; where="data_created_timestamp=? AND stress_type=?"; }
            case SyncRecord.ACTIVITY -> { table="DBSportDataStat"; columns="total_steps,total_distance,total_calories"; where="date=? AND sport_mode=?"; }
            default -> throw new IllegalArgumentException();
        }
        try (Cursor c = db.query("SELECT " + columns + " FROM " + table + " WHERE ssoid=? AND device_unique_id=? AND " + where,
                account, device, Long.toString(r.kind() == SyncRecord.ACTIVITY ? dateKey(r.start(),r.zone()) : r.start()),
                Integer.toString(r.kind() == SyncRecord.ACTIVITY ? -3 : r.mode()))) {
            if (!c.moveToFirst()) return false;
            boolean same = c.getLong(0) == r.value() && (r.kind() != SyncRecord.ACTIVITY || (c.getLong(1)==r.distance() && c.getLong(2)==r.calories()));
            if (c.moveToNext()) throw new IllegalStateException("NATIVE_RECORD_AMBIGUOUS");
            return same;
        }
    }
    private void sleep(List<SleepTimeline.Night> nights) throws Exception {
        Map<Integer,List<SleepTimeline.Night>> days = new TreeMap<>();
        for (var night : nights) days.computeIfAbsent(night.dateKey(), ignored -> new ArrayList<>()).add(night);
        for (var entry : days.entrySet()) isolated("睡眠日",()->{
            guard(); int date = entry.getKey(); List<SleepTimeline.Night> sessions = entry.getValue();
            // Both native day tables have a user/date key, so an existing other wearable owns that day.
            // Rows with no device attribution are legacy/unknown records; adopt them to WatchLink
            // so historical Huawei sleep can replace them (still never touching a named other device).
            boolean adoptUnassigned = false;
            for (String table : List.of("DBSleepDataStatTable", "DBSleepDayStat")) {
                try (Cursor c = db.query("SELECT device_unique_id FROM " + table + " WHERE ssoid=? AND date=?", account, Integer.toString(date))) {
                    while (c.moveToNext()) {
                        String owner = c.getString(0);
                        if (owner == null) owner = "";
                        if (device.equals(owner)) continue;
                        if (!owner.isEmpty()) {
                            ProbeLog.info("HEALTH_SYNC_SLEEP_OTHER_DEVICE date="+date+" table="+table+" owner="+owner);
                            throw new IllegalStateException("SLEEP_DAY_OWNED_BY_OTHER_DEVICE");
                        }
                        adoptUnassigned = true;
                    }
                }
            }
            if (adoptUnassigned) adoptUnassignedSleep(date, sessions);
            reconcileSleepMinutes(sessions);
            List<Object> pending = new ArrayList<>();
            for (var night : sessions) for (SyncRecord stage : night.stages()) {
                if (stage.value() == 6) continue; // Native chart has no honest staged equivalent for unstaged sleep.
                for (long start = stage.start(); start < stage.end(); start += 60000) {
                    long end = Math.min(stage.end(), start+60000);
                    boolean same = false;
                    try (Cursor c = db.query("SELECT end_time,sleep_state,data_version,display FROM DBSleepTable WHERE ssoid=? AND device_unique_id=? AND start_time=? AND sleep_type=0",
                            account, device, Long.toString(start))) {
                        if (c.moveToFirst()) same = c.getLong(0)==end && c.getInt(1)==SleepStages.toOHealth(stage.value()) && c.getInt(2)==11 && c.getInt(3)==1;
                    }
                    if (same) { unchanged++; continue; }
                    if(repairSleepMinute(start,end,SleepStages.toOHealth(stage.value()))) { inserted++; continue; }
                    Object row = fresh("Sleep"); identity(row);
                    set(row,"setStartTimestamp",start); set(row,"setEndTimestamp",end); set(row,"setSleepState",SleepStages.toOHealth(stage.value()));
                    set(row,"setDisplay",1); set(row,"setDataVersion",11); set(row,"setSyncStatus",0);
                    pending.add(row);
                    if (pending.size()==256) { insert(1010,pending); inserted+=pending.size(); pending.clear(); }
                }
            }
            if (!pending.isEmpty()) { insert(1010,pending); inserted+=pending.size(); }
            verifySleepMinutes(sessions);
            writeSleepDay(date,sessions);
        });
    }
    /** Take over legacy sleep rows that carry no device id. A named other wearable is never touched. */
    private void adoptUnassignedSleep(int date, List<SleepTimeline.Night> sessions) throws Exception {
        long from = sessions.get(0).start(), until = sessions.get(sessions.size() - 1).end();
        int[] adopted = new int[2];
        int[] minutes = new int[1];
        inRoomTransaction(()->{
            for (int i = 0; i < 2; i++) {
                String table = i == 0 ? "DBSleepDataStatTable" : "DBSleepDayStat";
                boolean mine = false;
                try (Cursor c = db.query("SELECT 1 FROM " + table + " WHERE ssoid=? AND date=? AND device_unique_id=?",
                        account, Integer.toString(date), device)) { mine = c.moveToFirst(); }
                if (mine) {
                    // Our own row already exists; drop the unattributed duplicate.
                    adopted[i] = db.execute("DELETE FROM " + table + " WHERE ssoid=? AND date=? AND (device_unique_id IS NULL OR device_unique_id='')",
                            account, Integer.toString(date));
                } else {
                    adopted[i] = db.execute("UPDATE " + table + " SET device_unique_id=? WHERE ssoid=? AND date=? AND (device_unique_id IS NULL OR device_unique_id='')",
                            device, account, Integer.toString(date));
                }
            }
            boolean mineMinutes = false;
            try (Cursor c = db.query("SELECT 1 FROM DBSleepTable WHERE ssoid=? AND device_unique_id=? AND sleep_type=0 AND start_time>=? AND start_time<? LIMIT 1",
                    account, device, Long.toString(from), Long.toString(until))) { mineMinutes = c.moveToFirst(); }
            if (mineMinutes) {
                minutes[0] = db.execute("DELETE FROM DBSleepTable WHERE ssoid=? AND sleep_type=0 AND (device_unique_id IS NULL OR device_unique_id='') AND start_time>=? AND start_time<?",
                        account, Long.toString(from), Long.toString(until));
            } else {
                minutes[0] = db.execute("UPDATE DBSleepTable SET device_unique_id=? WHERE ssoid=? AND sleep_type=0 AND (device_unique_id IS NULL OR device_unique_id='') AND start_time>=? AND start_time<?",
                        device, account, Long.toString(from), Long.toString(until));
            }
        });
        ProbeLog.info("HEALTH_SYNC_SLEEP_LEGACY_ADOPTED date=" + date + " dataStat=" + adopted[0]
                + " dayStat=" + adopted[1] + " minuteRows=" + minutes[0]);
        guard();
    }
    private void reconcileSleepMinutes(List<SleepTimeline.Night> nights) throws Exception {
        // A report can span the next day's boundary. Its tail does not belong to a
        // later window, even though the timestamps fall inside that window's bounds.
        long from = nights.get(0).start(), until = nights.get(nights.size() - 1).end();
        Set<Long> expected=new HashSet<>();
        for(var n:nights) for(var r:n.stages()) if(r.value()!=6) for(long t=r.start();t<r.end();t+=60000)expected.add(t);
        int[] retired = {0};
        inRoomTransaction(()-> {
            List<Long> stale=new ArrayList<>();
            try(Cursor c=db.query("SELECT start_time FROM DBSleepTable WHERE ssoid=? AND device_unique_id=? AND sleep_type=0 AND display=1 AND start_time>=? AND start_time<?",account,device,Long.toString(from),Long.toString(until))) {
                while (c.moveToNext()) {
                    long start = c.getLong(0);
                    if (!expected.contains(start) && nights.stream().anyMatch(n -> n.start() <= start && start < n.end()))
                        stale.add(start);
                }
            }
            for(long start:stale)if(db.update("DBSleepTable",Map.of("display",0,"sync_status",0,"updated",1),"ssoid=? AND device_unique_id=? AND sleep_type=0 AND start_time=? AND display=1",account,device,start)!=1)throw new IllegalStateException("SLEEP_RECONCILE_FAILED");
            retired[0] = stale.size();
        });
        inserted += retired[0];
        if (retired[0] > 0) ProbeLog.info("HEALTH_SYNC_SLEEP_REVISED count=" + retired[0]);
    }
    private void writeSleepDay(int date, List<SleepTimeline.Night> sessions) throws Exception {
        StringBuilder plan=new StringBuilder("mapping-v4-oppo-score|");
        for(var n:sessions) {
            plan.append(n.start()).append(':').append(n.end()).append(':').append(n.zone());
            for(var r:n.stages()) plan.append('|').append(r.start()).append(':').append(r.end()).append(':').append(r.value());
        }
        String fingerprint=HuaweiHealthReader.hash(plan.toString()),key=HuaweiHealthReader.hash(account+device)+":"+date;
        boolean planSame=fingerprint.equals(progress.getString(key,""));
        long total=0,deep=0,light=0,rem=0,awake=0; int wakes=0;
        var main = SleepTimeline.mainByDay(sessions).get(date);
        long first=sessions.get(0).start(), last=sessions.get(sessions.size()-1).end(); String zone=sessions.get(0).zone();
        List<Object> fragments = new ArrayList<>(); Object mainModel=null;
        for (var night : sessions) {
            total+=night.sleepMinutes(); deep+=night.deepMs()/60000; light+=night.lightMs()/60000;
            rem+=night.remMs()/60000; awake+=night.awakeMs()/60000; wakes+=wakeCount(night);
            if (night == main) {
                mainModel=fresh("sleepdaystat.SleepMainData"); identity(mainModel); set(mainModel,"setDate",date);
                set(mainModel,"setSleepInTime",night.start()); set(mainModel,"setSleepOutTime",night.end());
                set(mainModel,"setSleep3HoursBeforeTime",night.start()-10800000);
                set(mainModel,"setSleepInTimeMinutesOffset",SleepTimeline.minuteOffset(night.start(),ZoneId.of(zone)));
                set(mainModel,"setSleepOutTimeMinutesOffset",SleepTimeline.minuteOffset(night.end(),ZoneId.of(zone)));
                sleepTotals(mainModel,night); set(mainModel,"setSleepUnitDataList",pieces(night)); set(mainModel,"setSource",1);
            } else {
                Object fragment=type(MODEL+"sleepdaystat.SleepDayFrgData").getConstructor(String.class,String.class,int.class,long.class,long.class,
                        int.class,int.class,int.class,int.class,int.class,int.class,Integer.class,List.class,int.class)
                        .newInstance(account,device,date,night.start(),night.end(),(int)night.sleepMinutes(),(int)(night.deepMs()/60000),
                                (int)(night.lightMs()/60000),(int)(night.remMs()/60000),(int)(night.awakeMs()/60000),wakeCount(night),null,pieces(night),1);
                fragments.add(fragment);
            }
        }
        int score=0;
        if(planSame)try(Cursor c=db.query("SELECT sleep_score FROM DBSleepDataStatTable WHERE ssoid=? AND device_unique_id=? AND date=?",account,device,Integer.toString(date))) {
            if(c.moveToFirst()&&!c.isNull(0))score=c.getInt(0);
        }
        if(score<=0 && !sleepScoreUnavailable) {
            if(sleepScore==null)try {
                sleepScore=new OHealthSleepScore(loader,api,account,io.github.watchlink.xposed.OHealthSymbolResolver.resolve(app));
            } catch (Exception error) {
                Throwable cause=error; while(cause.getCause()!=null)cause=cause.getCause();
                if(!"SLEEP_SCORE_ALGORITHM_UNAVAILABLE".equals(cause.getMessage()))throw error;
                // OPPO 6.13.2 removed the scored JNI entry point. Still sync the sleep
                // timeline and leave the score absent rather than discarding the whole day.
                sleepScoreUnavailable=true;
                ProbeLog.info("HEALTH_SYNC_SLEEP_SCORE_UNAVAILABLE");
            }
            if(sleepScore!=null) {
                score=sleepScore.calculate(sessions,date,db,account,device);
                guard();
                ProbeLog.info("HEALTH_SYNC_SLEEP_SCORE_COMPUTED available="+(score>0));
            }
        }
        Object day=type(MODEL+"sleepdaystat.SleepDayStat").getConstructor(String.class,String.class,int.class,long.class,long.class,
                int.class,int.class,int.class,int.class,int.class,int.class,boolean.class,int.class,type(MODEL+"sleepdaystat.SleepMainData"),
                List.class,int.class,int.class,int.class,long.class,long.class)
                .newInstance(account,device,date,first,last,(int)total,(int)deep,(int)light,(int)rem,(int)awake,wakes,false,score,mainModel,fragments,0,1,0,first,last);
        // A timeline fingerprint catches stage corrections that leave the total durations unchanged.
        boolean same=false;
        try (Cursor c=db.query("SELECT sleep_in_timestamp,sleep_out_timestamp,total_sleep_time,total_deep_sleep_time,total_lightly_sleep_time,total_rem_time,total_wake_up_time,sleep_score FROM DBSleepDayStat WHERE ssoid=? AND device_unique_id=? AND date=?",
                account,device,Integer.toString(date))) {
            if(c.moveToFirst()) same=c.getLong(0)==first&&c.getLong(1)==last&&c.getLong(2)==total&&c.getLong(3)==deep&&c.getLong(4)==light&&c.getLong(5)==rem&&c.getLong(6)==awake&&c.getInt(7)==score;
        }
        if (!same || !planSame) { insert(1052,List.of(day)); inserted++; } else unchanged++;
        Object old=type("com.heytap.databaseengineservice.db.table.DBSleepDataStat").getConstructor().newInstance(); identity(old); set(old,"setDate",date); set(old,"setTimezone",offset(first,zone));
        set(old,"setFallAsleep",SleepTimeline.minuteOffset(first,ZoneId.of(zone))); set(old,"setSleepOut",SleepTimeline.minuteOffset(last,ZoneId.of(zone)));
        set(old,"setTotalSleepTime",total); set(old,"setTotalDeepSleepTime",deep); set(old,"setTotalLightlySleepTime",light);
        setBoxed(old,"setSleepScore",Integer.class,score>0?score:null);
        set(old,"setTotalRemTime",rem); set(old,"setTotalWakeUpTime",awake); set(old,"setSyncStatus",0);
        boolean oldSame=false;
        try(Cursor c=db.query("SELECT total_sleep_time,total_deep_sleep_time,total_lightly_sleep_time,total_rem_time,total_wake_up_time,sleep_score FROM DBSleepDataStatTable WHERE ssoid=? AND device_unique_id=? AND date=?",account,device,Integer.toString(date))) {
            if(c.moveToFirst()) oldSame=c.getLong(0)==total&&c.getLong(1)==deep&&c.getLong(2)==light&&c.getLong(3)==rem&&c.getLong(4)==awake&&c.getInt(5)==score;
        }
        if(!oldSame || !planSame) { writeNativeSleepStat(old,date); inserted++; } else unchanged++;
        for(String table:List.of("DBSleepDayStat","DBSleepDataStatTable")) {
            try(Cursor c=db.query("SELECT total_sleep_time,total_deep_sleep_time,total_lightly_sleep_time,total_rem_time,total_wake_up_time,sleep_score FROM "+table
                    +" WHERE ssoid=? AND device_unique_id=? AND date=?",account,device,Integer.toString(date))) {
                if(!c.moveToFirst()||c.getLong(0)!=total||c.getLong(1)!=deep||c.getLong(2)!=light||c.getLong(3)!=rem||c.getLong(4)!=awake||c.getInt(5)!=score)
                    throw new IllegalStateException("SLEEP_STAT_READBACK_MISMATCH");
            }
        }
        if(!progress.edit().putString(key,fingerprint).commit()) throw new IllegalStateException("PROGRESS_SAVE_FAILED");
    }
    private List<Object> pieces(SleepTimeline.Night night) throws Exception {
        List<Object> pieces=new ArrayList<>();
        for (SyncRecord r:night.stages()) if(r.value()!=6) pieces.add(type(MODEL+"sleepdaystat.SleepPiece")
                .getConstructor(String.class,String.class,long.class,long.class,int.class,boolean.class)
                .newInstance(account,device,r.start(),r.end(),SleepStages.toPiece(r.value()),r.end()==night.end()));
        return pieces;
    }
    private void sleepTotals(Object row,SleepTimeline.Night n) throws Exception {
        set(row,"setTotalSleepTime",(int)n.sleepMinutes()); set(row,"setTotalDeepSleepTime",(int)(n.deepMs()/60000));
        set(row,"setTotalLightlySleepTime",(int)(n.lightMs()/60000)); set(row,"setTotalREMSleepTime",(int)(n.remMs()/60000));
        set(row,"setTotalWakeTime",(int)(n.awakeMs()/60000)); set(row,"setWakeCount",wakeCount(n));
    }
    private static int wakeCount(SleepTimeline.Night night) {
        int count=0; boolean wasAwake=false;
        for(SyncRecord r:night.stages()) { boolean awake=r.value()==2; if(awake&&!wasAwake&&r.start()>night.start()&&r.end()<night.end()) count++; wasAwake=awake; }
        return count;
    }
    private boolean repairSleepMinute(long start,long end,int state) throws Exception {
        guard(); boolean[] repaired={false};
        inRoomTransaction(()-> {
            int count=db.update("DBSleepTable",Map.of("end_time",end,"sleep_state",state,"data_version",11,"display",1,"sync_status",0,"updated",1),
                    "ssoid=? AND device_unique_id=? AND start_time=? AND sleep_type=0 AND sync_status!=2",account,device,start);
            if(count>1)throw new IllegalStateException("NATIVE_SLEEP_KEY_AMBIGUOUS");repaired[0]=count==1;
        });
        return repaired[0];
    }
    private void verifySleepMinutes(List<SleepTimeline.Night> sessions) throws Exception {
        for(var n:sessions) {
            Map<Long,long[]> actual=new HashMap<>();
            try(Cursor c=db.query("SELECT start_time,end_time,sleep_state,display FROM DBSleepTable WHERE ssoid=? AND device_unique_id=?"
                    +" AND sleep_type=0 AND start_time>=? AND start_time<?",account,device,Long.toString(n.start()),Long.toString(n.end()))) {
                while(c.moveToNext()) actual.put(c.getLong(0),new long[]{c.getLong(1),c.getLong(2),c.getLong(3)});
            }
            for(SyncRecord r:n.stages()) if(r.value()!=6) for(long start=r.start();start<r.end();start+=60000) {
                long[] row=actual.get(start);
                if(row==null||row[0]!=Math.min(r.end(),start+60000)||row[1]!=SleepStages.toOHealth(r.value())||row[2]!=1)
                    throw new IllegalStateException("SLEEP_STAGE_READBACK_MISMATCH");
            }
        }
    }
    private void writeNativeSleepStat(Object desired,int date) throws Exception {
        guard();
        inRoomTransaction(()-> {
            boolean exists=false;
            try(Cursor c=db.query("SELECT device_unique_id FROM DBSleepDataStatTable WHERE ssoid=? AND date=?",account,Integer.toString(date))) {
                if(c.moveToFirst()){if(!device.equals(c.getString(0)))throw new IllegalStateException("SLEEP_DAY_OWNED_BY_OTHER_DEVICE");exists=true;}
            }
            if(!exists) {
                Object process=type("com.heytap.databaseengineservice.store.stat.SleepStatProcess").getConstructor().newInstance();
                HostDatabase.call(process,"stat",new Class<?>[]{List.class,boolean.class},List.of(desired),false);return;
            }
            String[] names={"FallAsleep","SleepOut","TotalSleepTime","TotalDeepSleepTime","TotalLightlySleepTime","TotalRemTime","TotalWakeUpTime"};
            String[] columns={"fall_asleep","sleep_out","total_sleep_time","total_deep_sleep_time","total_lightly_sleep_time","total_rem_time","total_wake_up_time"};
            Map<String,Object> values=new LinkedHashMap<>();for(int i=0;i<names.length;i++)values.put(columns[i],HostDatabase.call(desired,"get"+names[i]));
            values.put("timezone",HostDatabase.call(desired,"getTimezone"));values.put("sleep_score",HostDatabase.call(desired,"getSleepScore"));values.put("checked_sleep_score",null);values.put("sync_status",0);values.put("updated",1);
            if(db.update("DBSleepDataStatTable",values,"ssoid=? AND device_unique_id=? AND date=?",account,device,date)!=1)throw new IllegalStateException("SLEEP_STAT_UPDATE_FAILED");
        });
    }
    private boolean uploadsAllowed() {
        return settings.getBoolean(HealthSyncConfig.CLOUD, HealthSyncConfig.CLOUD_DEFAULT);
    }

    private void protect(SyncBatch rows) throws Exception {
        CloudPolicyRuntime.protect(app, account, rows);
        // The account or enabled metrics may change while another process acknowledges the policy.
        guard();
    }

    private void checkWritePolicy(SyncBatch additionalRows) throws Exception {
        guard();
        if (cloudWindow != null) cloudWindow.beforeWrite(uploadsAllowed(), additionalRows, this::protect);
    }

    private void inRoomTransaction(CloudWriteWindow.Task task) throws Exception {
        inRoomTransaction(null, task);
    }

    private void inRoomTransaction(SyncBatch additionalRows, CloudWriteWindow.Task task) throws Exception {
        cloudWindow.inTransaction(this::uploadsAllowed, additionalRows, this::protect,
                this::runRoomTransaction, this::guard, task);
        db.notifyChanges();
        guard();
    }

    private void runRoomTransaction(CloudWriteWindow.Task task) throws Exception {
        try {
            HostDatabase.call(db.room, "runInTransaction", new Class<?>[]{Runnable.class}, (Runnable) () -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException("ROOM_SYNC_ABORTED", e);
                }
            });
        } catch (InvocationTargetException error) {
            // Only the exception Room actually propagated can trigger a retry after rollback.
            if (error.getCause() instanceof RuntimeException failure) throw failure;
            throw error;
        }
    }

    private void sleepVitals(List<SyncRecord> records,List<SleepTimeline.Night> nights)throws Exception {
        Map<Long,Map<Integer,SyncRecord>> byEnd=new LinkedHashMap<>();
        for(var r:records)if(r.kind()==SyncRecord.BREATH||r.kind()>=SyncRecord.SLEEP_HEART&&r.kind()<=SyncRecord.SLEEP_HRV)byEnd.computeIfAbsent(r.end(),k->new HashMap<>()).put(r.kind(),r);
        for(var entry:byEnd.entrySet()) {
            var v=entry.getValue();SyncRecord hr=v.get(SyncRecord.SLEEP_HEART),oxygen=v.get(SyncRecord.SLEEP_OXYGEN),breath=v.get(SyncRecord.BREATH);
            long[] expected={hr==null?0:hr.value(),hr==null?0:hr.distance(),hr==null?0:hr.calories(),oxygen==null?0:oxygen.value(),breath==null?0:breath.value()};
            if(sleepIndexMatches(entry.getKey(),expected)){unchanged++;continue;}
            Object index=fresh("SleepIndex");identity(index);set(index,"setDataTimestamp",entry.getKey());
            String[] setters={"setAvgSleepHeartRate","setSleepHeartRateRangeLow","setSleepHeartRateRangeHigh","setAvgSleepSpo2","setBasalBreathe"};
            for(int i=0;i<expected.length;i++)if(expected[i]>0)setBoxed(index,setters[i],Integer.class,(int)expected[i]);
            insert(1049,List.of(index));if(!sleepIndexMatches(entry.getKey(),expected))throw new IllegalStateException("SLEEP_VITALS_READBACK_MISMATCH");inserted++;
        }
        // OPPO's day UI displays the main sleep session. Keep naps out of its nightly trend.
        var mainNights = SleepTimeline.mainByDay(nights);
        for(var night:mainNights.values()) {
            var vital=byEnd.get(night.end());if(vital==null)continue;
            var hr=vital.get(SyncRecord.SLEEP_HEART);
            if(hr!=null&&hr.value()>=40&&hr.value()<=220) {
                var baseline=new SyncRecord(SyncRecord.HEART,night.end(),night.end()+1,hr.value(),0,0,5,hr.zone());
                boolean retired=retireSupersededHeartSummary(baseline);
                if(matches(baseline)&&!retired)unchanged++;else flush(1008,List.of(model(baseline)),List.of(baseline));
            }
            if(hr!=null)sleepHeartDay(night.dateKey(),hr);

        }
        if(!byEnd.isEmpty())ProbeLog.info("HEALTH_SYNC_SLEEP_VITALS_VERIFIED sessions="+byEnd.size()+" days="+mainNights.size());
    }
    /** Huawei OSA_LEVEL 1..4 maps to OPPO DBOsaResult osa_level 0..3; one version-1 row per sleep day. */
    private void osa(List<SyncRecord> records) throws Exception {
        Map<Integer,SyncRecord> days=new TreeMap<>();
        for(var r:records)if(r.kind()==SyncRecord.OSA) {
            LocalDate day=SleepTimeline.day(r.start(),ZoneId.of(r.zone()));
            int date=day.getYear()*10000+day.getMonthValue()*100+day.getDayOfMonth();
            SyncRecord old=days.get(date);
            if(old==null||r.start()>=old.start())days.put(date,r);
        }
        for(var e:days.entrySet()){guard();writeOsa(e.getKey(),e.getValue());}
        if(!days.isEmpty())ProbeLog.info("HEALTH_SYNC_OSA_WRITTEN days="+days.size());
    }
    private void writeOsa(int date,SyncRecord r)throws Exception {
        int level=(int)r.value();
        if(osaMatches(date,level)){unchanged++;return;}
        String zone=ZoneId.of(r.zone()).getId();
        Object bean=fresh("snore.OsaResultBean");
        set(bean,"setSsoid",account);set(bean,"setDate",date);set(bean,"setTimezone",zone);
        HostDatabase.call(bean,"setOsaLevel",new Class<?>[]{byte.class},(byte)level);
        set(bean,"setVersion",1);set(bean,"setFromType",0);set(bean,"setSyncStatus",0);
        set(bean,"setRecordTimeInterval",new ArrayList<>());
        set(bean,"setOsaFeature",new ArrayList<>());
        // OsaResultStore persists this nested row before the parent; a null bean would abort the insert.
        Object snore=fresh("snore.SnoreResultBean");
        set(snore,"setSsoid",account);set(snore,"setDate",date);set(snore,"setTimezone",zone);
        HostDatabase.call(bean,"setSnoreResultBean",new Class<?>[]{type(MODEL+"snore.SnoreResultBean")},snore);
        insert(1030,List.of(bean));
        if(!osaMatches(date,level))throw new IllegalStateException("OSA_READBACK_MISMATCH");
        inserted++;
    }
    private boolean osaMatches(int date,int level)throws Exception {
        try(Cursor c=db.query("SELECT osa_level,version,from_type FROM DBOsaResult WHERE ssoid=? AND date=? AND version=1",account,Integer.toString(date))) {
            if(!c.moveToFirst())return false;
            boolean same=c.getInt(0)==level&&c.getInt(1)==1&&c.getInt(2)==0;
            if(c.moveToNext())throw new IllegalStateException("NATIVE_RECORD_AMBIGUOUS");
            return same;
        }
    }
    private boolean sleepIndexMatches(long end,long[] expected)throws Exception {
        try(Cursor c=db.query("SELECT avg_sleep_heart_rate,sleep_heart_rate_range_low,sleep_heart_rate_range_high,avg_sleep_spo2,basal_breathe FROM DBSleepIndex WHERE ssoid=? AND device_unique_id=? AND data_created_timestamp=?",account,device,Long.toString(end))) {
            if(!c.moveToFirst())return false;for(int i=0;i<expected.length;i++)if(c.getLong(i)!=expected[i])return false;return true;
        }
    }

    private void sleepHeartDay(int date,SyncRecord hr)throws Exception {
        LocalDate day=LocalDate.of(date/10000,date/100%100,date%100);ZoneId zone=ZoneId.of(hr.zone());
        long from=day.atStartOfDay(zone).toInstant().toEpochMilli(),until=day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        // 1071 has no source key. Preserve days containing another device's sleep report.
        // Unattributed legacy rows are not another wearable and no longer block the day summary.
        try(Cursor c=db.query("SELECT 1 FROM DBSleepIndex WHERE ssoid=? AND device_unique_id<>? AND device_unique_id IS NOT NULL AND device_unique_id<>'' AND data_created_timestamp>=? AND data_created_timestamp<? LIMIT 1",account,device,Long.toString(from),Long.toString(until))) {if(c.moveToFirst())return;}
        if(sleepHeartMatches(date,hr)){unchanged++;return;}
        // Native StatSleepHeartRate treats a missing baseline (0) as an abnormal threshold.
        // Write the verified schema row with an absent baseline and no invented warning.
        inRoomTransaction(()->{
            long modified=0;
            try(Cursor c=db.query("SELECT MAX(modified_timestamp) FROM DBSleepHeartRateStat WHERE ssoid=?",account)){if(c.moveToFirst())modified=c.getLong(0);}
            db.execute("INSERT OR REPLACE INTO DBSleepHeartRateStat (ssoid,date,min_hr,max_hr,reasonable_range_low,reasonable_range_high,warning_number,avg_sleep_heart_rate,sync_status,modified_timestamp) VALUES (?,?,?,?,0,0,0,?,0,?)",account,date,hr.distance(),hr.calories(),hr.value(),modified);
        });
        if(!sleepHeartMatches(date,hr))throw new IllegalStateException("SLEEP_HEART_DAY_READBACK_MISMATCH");inserted++;
    }
    private boolean sleepHeartMatches(int date,SyncRecord hr)throws Exception {
        try(Cursor c=db.query("SELECT avg_sleep_heart_rate,min_hr,max_hr,reasonable_range_low,reasonable_range_high,warning_number FROM DBSleepHeartRateStat WHERE ssoid=? AND date=?",account,Integer.toString(date))) {
            return c.moveToFirst()&&c.getLong(0)==hr.value()&&c.getLong(1)==hr.distance()&&c.getLong(2)==hr.calories()&&c.getLong(3)==0&&c.getLong(4)==0&&c.getLong(5)==0;
        }
    }
    private void insert(int table,List<Object> rows) throws Exception {
        Object option=type("com.heytap.databaseengine.option.DataInsertOption").getConstructor().newInstance();
        set(option,"setDataTable",table); set(option,"setDatas",new ArrayList<>(rows));
        checkWritePolicy(null);
        Object observable=HostDatabase.call(api,"insertSportHealthData",new Class<?>[]{option.getClass()},option);
        Object limited=HostDatabase.call(observable,"timeout",new Class<?>[]{long.class,TimeUnit.class},30L,TimeUnit.SECONDS);
        Object result=HostDatabase.call(limited,"blockingFirst");
        if(((Number)HostDatabase.call(result,"getErrorCode")).intValue()!=0) throw new IllegalStateException("NATIVE_INSERT_FAILED");
        guard();
    }
    private Class<?> type(String name) throws ClassNotFoundException { return Class.forName(name,false,loader); }
    private Object fresh(String model) throws Exception { return type(MODEL+model).getConstructor().newInstance(); }
    private void identity(Object row) throws Exception { set(row,"setSsoid",account); set(row,"setDeviceUniqueId",device); }
    private static void set(Object object,String method,Object value) throws Exception {
        Class<?> parameter=value instanceof Integer?int.class:value instanceof Long?long.class:value instanceof String?String.class:value instanceof List?List.class:value.getClass();
        setBoxed(object,method,parameter,value);
    }
    private static void setBoxed(Object object,String method,Class<?> parameter,Object value) throws Exception { HostDatabase.call(object,method,new Class<?>[]{parameter},value); }
    private static int dateKey(long timestamp,String zone) { LocalDate d=Instant.ofEpochMilli(timestamp).atZone(ZoneId.of(zone)).toLocalDate(); return d.getYear()*10000+d.getMonthValue()*100+d.getDayOfMonth(); }
    private static String offset(long timestamp,String zone) { return DateTimeFormatter.ofPattern("xx").format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.of(zone))); }
}
