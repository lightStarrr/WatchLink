package io.github.watchlink.healthsync;

import androidx.annotation.RequiresApi;
import android.content.Context;
import android.database.Cursor;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Worker-only adapter for Health 17.0.10.330. Uses the signed-in user's current watch. */
@RequiresApi(34)
public final class HuaweiHealthReader {
    private final Context app;
    private final ClassLoader loader;
    private final HostDatabase db;
    public HuaweiHealthReader(Context app, ClassLoader loader) throws Exception {
        this.app = app; this.loader = loader; db = HostDatabase.huawei(loader);
    }
    private record Identity(String account,String mac,long user,String scoped){}
    private Identity sessionIdentity;
    private String account() throws Exception {
        Class<?> type = Class.forName("com.huawei.login.ui.login.LoginInit", false, loader);
        Object login = type.getMethod("getInstance", Context.class).invoke(null, app);
        if (!Boolean.TRUE.equals(HostDatabase.call(login, "getIsLogined")))
            throw new IllegalStateException("HUAWEI_LOGIN_REQUIRED");
        String id = (String) HostDatabase.call(login, "getUsetId");
        if (id == null || id.isBlank()) throw new IllegalStateException("HUAWEI_LOGIN_REQUIRED");
        return id;
    }
    /** Only relevant enabled metrics establish history bounds; sparse domains use separate cursors. */
    public SyncHistory history(String mac,int mask) throws Exception {
        if (mac == null || !mac.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))
            throw new IllegalStateException("ACTIVE_WATCH_UNAVAILABLE");
        String uid=account();Identity id=identity(uid,mac);Map<Integer,Long> bounds=new LinkedHashMap<>();
        for(int bit:SyncHistory.BITS) {
            if((mask&(1<<bit))==0)continue;
            String table="sample_point_health",filter;
            switch(bit) {
                case SyncRecord.ACTIVITY -> {table="sample_point";filter="type_id IN (2,3,4,7)";}
                case SyncRecord.HEART -> filter="type_id IN (2002,2105)";
                case SyncRecord.OXYGEN -> filter="type_id=2103";
                case SyncRecord.STRESS -> {table="sample_point_health_stress";filter="type_id=2034";}
                case SyncRecord.SLEEP -> {table="sample_session_core";filter="type_id IN (22101,22102,22103,22104,22105)";}
                case SyncRecord.HRV -> {
                    Class<?> dictionary=Class.forName("com.huawei.hihealth.dictionary.utils.DicDataTypeUtil$DataType",false,loader);
                    filter="type_id="+((Number)HostDatabase.call(dictionary.getField("HEART_RATE_VARIABILITY_RMSSD").get(null),"value")).intValue();
                }
                case SyncRecord.WRIST -> filter="type_id IN (400012430,400011975,500048647)";
                case HealthSyncConfig.WORKOUT_BIT -> {table="sample_sequence";filter="type_id IN (30001,30003)";}
                case HealthSyncConfig.ECG_BIT -> {table="sample_sequence";filter="type_id=700009";}
                case HealthSyncConfig.SCALE_BIT -> filter="type_id=2004";
                default -> throw new IllegalStateException("HISTORY_DOMAIN_INVALID");
            }
            String scope=bit==HealthSyncConfig.SCALE_BIT?"client_id IN (SELECT _id FROM hihealth_dataclient WHERE user_id="+id.user()+" AND app_id=1)":id.scoped();
            long earliest=0;
            try(Cursor c=db.query("SELECT MIN(start_time) FROM "+table+" WHERE "+scope+" AND "+filter
                    +" AND sync_status!=2 AND start_time>0 AND start_time<?",Long.toString(System.currentTimeMillis()))) {
                if(c.moveToFirst()&&!c.isNull(0))earliest=c.getLong(0);
            }
            if(bit==SyncRecord.SLEEP)try(Cursor c=db.query("SELECT MIN(start_time) FROM sample_point_health WHERE "+scope
                    +" AND type_id=500002847 AND sync_status!=2 AND unit_id=0 AND start_time>0 AND start_time<?",Long.toString(System.currentTimeMillis()))) {
                if(c.moveToFirst()&&!c.isNull(0)){long osa=c.getLong(0);if(osa>0&&(earliest==0||osa<earliest))earliest=osa;}
            }
            if(bit==SyncRecord.ACTIVITY)try(Cursor c=db.query("SELECT MIN(date) FROM hihealth_stat_day WHERE user_id=? AND hihealth_type=0 AND date>=19700101 AND value>0 AND stat_type IN (40002,40004,40003)",Long.toString(id.user()))) {
                if(c.moveToFirst()&&!c.isNull(0)) {
                    long day=LocalDate.parse(c.getString(0),DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
                    if(day>0&&(earliest==0||day<earliest))earliest=day;
                }
            }
            if(earliest>0)bounds.put(bit,earliest);
        }
        return new SyncHistory(hash(uid+"\n"+mac.toUpperCase(Locale.ROOT)),bounds);
    }
    public SyncBatch read(String mac,int mask)throws Exception {
        long now=System.currentTimeMillis();long from=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusDays(7).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();return read(mac,mask,from,now);
    }
    public SyncBatch read(String mac,int mask,long from,long until)throws Exception {
        long now=System.currentTimeMillis();if(from<=0||until<=from||until>now+5000||until-from>367L*86400000)throw new IllegalArgumentException("SOURCE_WINDOW_INVALID");
        if (mac == null || !mac.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))
            throw new IllegalStateException("ACTIVE_WATCH_UNAVAILABLE");
        String account = account();
        Identity identity=identity(account,mac);long user=identity.user();String scoped=identity.scoped();
        if ((mask & (1<<30))!=0) { inspectExtended(scoped); inspectWeight(user); }
        List<SyncRecord> rows = new ArrayList<>();
        List<SyncRecord> sleepReports=new ArrayList<>();
        if ((mask & (1 << SyncRecord.HEART)) != 0) {
            points(rows, scoped, from, until, 2002, SyncRecord.HEART, 0);
            points(rows, scoped, from, until, 2105, SyncRecord.HEART, 1);
            if (until - from >= 60 * 60_000L) walkingHeart(rows, scoped, from, until);
        }
        if ((mask & (1 << SyncRecord.HRV))!=0) {
            Class<?> dictionary=Class.forName("com.huawei.hihealth.dictionary.utils.DicDataTypeUtil$DataType",false,loader);
            int hrv=((Number)HostDatabase.call(dictionary.getField("HEART_RATE_VARIABILITY_RMSSD").get(null),"value")).intValue();
            points(rows,scoped,from,until,hrv,SyncRecord.HRV,0);
        }
        if((mask&(1<<SyncRecord.WRIST))!=0) {
            // assets/dict_config.txt: SKIN_TEMPERATURE / skinTemperature, Celsius, 20..42.
            try(Cursor c=db.query("SELECT start_time,value,unit_id,timeZone FROM sample_point_health WHERE"+scoped
                    +" AND type_id=400012430 AND sync_status!=2 AND start_time>=? AND start_time<? ORDER BY modified_time LIMIT 30001",
                    Long.toString(from),Long.toString(until))) {
                while(c.moveToNext()) {
                    if(c.getInt(2)!=0)throw new IllegalStateException("WRIST_UNIT_UNVERIFIED");
                    add(rows,new SyncRecord(SyncRecord.WRIST,c.getLong(0),c.getLong(0)+1,WristTemperature.centiCelsius(c.getDouble(1)),0,0,0,zone(c.getString(3))));
                }
            }
        }
        if((mask&(1<<SyncRecord.WRIST))!=0) {
            // Actual dictionary: BODY_TEMPERATURE / bodyTemperature, Celsius. This is
            // Huawei's stored result, never calculated from skin temperature here.
            int count=0;
            try(Cursor c=db.query("SELECT start_time,value,unit_id,timeZone FROM sample_point_health WHERE"+scoped
                    +" AND type_id=400011975 AND sync_status!=2 AND start_time>=? AND start_time<? ORDER BY modified_time LIMIT 30001",Long.toString(from),Long.toString(until))) {
                while(c.moveToNext()) {
                    if(c.getInt(2)!=0)throw new IllegalStateException("BODY_TEMPERATURE_UNIT_UNVERIFIED");
                    add(rows,new SyncRecord(SyncRecord.BODY_TEMPERATURE,c.getLong(0),c.getLong(0)+1,BodyTemperatureStore.centiCelsius(c.getDouble(1)),0,0,0,zone(c.getString(3))));count++;
                }
            }
            io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_BODY_TEMPERATURE_READ count="+count);
        }
        if((mask&(1<<SyncRecord.WRIST))!=0) {
            // Dictionary 500048: paired nightly average (647) and baseline (648), same client/time.
            try(Cursor c=db.query("SELECT a.start_time,a.value,b.value,a.timeZone FROM sample_point_health a JOIN sample_point_health b ON a.client_id=b.client_id AND a.start_time=b.start_time AND b.type_id=500048648 AND b.sync_status!=2 AND b.unit_id=0 WHERE a."+scoped.trim()+" AND a.type_id=500048647 AND a.sync_status!=2 AND a.unit_id=0 AND a.start_time>=? AND a.start_time<? ORDER BY a.modified_time",Long.toString(from),Long.toString(until))) {
                while(c.moveToNext())try {add(rows,new SyncRecord(SyncRecord.WRIST_NIGHT,c.getLong(0),c.getLong(0)+1,WristTemperature.centiCelsius(c.getDouble(1)),WristTemperature.centiCelsius(c.getDouble(2)),0,0,zone(c.getString(3))));}
                catch(IllegalArgumentException invalid){io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_ROW_SKIPPED kind=WRIST_NIGHT");}
            }
        }
        if ((mask & (1 << SyncRecord.OXYGEN)) != 0) points(rows, scoped, from, until, 2103, SyncRecord.OXYGEN, 10);
        if ((mask & (1 << SyncRecord.STRESS)) != 0) {
            try (Cursor c = db.query("SELECT start_time,end_time,value,metadata,timeZone FROM sample_point_health_stress WHERE"
                    + scoped + " AND type_id=2034 AND sync_status!=2 AND start_time>=? AND start_time<? AND end_time<="+System.currentTimeMillis()+" ORDER BY modified_time LIMIT 30001",
                    Long.toString(from), Long.toString(until))) {
                while (c.moveToNext()) {
                    JSONObject metadata = new JSONObject(c.getString(3));
                    int measure = metadata.optInt("measureType", -1);
                    if (measure < 0 || measure > 2 || metadata.optInt("score", -1) != c.getInt(2)) continue;
                    add(rows, new SyncRecord(SyncRecord.STRESS, c.getLong(0), c.getLong(1), integer(c, 2), 0, 0,
                            measure == 1 ? 0 : 1, zone(c.getString(4))));
                }
            }
        }
        if ((mask & (1 << SyncRecord.SLEEP)) != 0) {
            osa(rows, scoped, from, until);
            readSleep(rows, sleepReports, scoped, new SleepSourceWindow(from, until, now, ZoneId.systemDefault()));
            List<SleepTimeline.Night> nights;
            try { nights=SleepTimeline.normalize(rows); }
            catch(IllegalArgumentException overlap) {
                if(!"OVERLAPPING_SLEEP_WINDOWS".equals(overlap.getMessage())) throw overlap;
                StringBuilder detail=new StringBuilder();
                for(var r:rows) if(r.kind()==SyncRecord.SLEEP_WINDOW) detail.append(r.start()).append('-').append(r.end()).append('@').append(r.zone()).append(',');
                io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_SLEEP_WINDOWS_OVERLAP windows="+detail);
                throw overlap;
            }
            List<SyncRecord> vitals=new ArrayList<>();
            Class<?> dictionary=Class.forName("com.huawei.hihealth.dictionary.utils.DicDataTypeUtil$DataType",false,loader);
            int hrv=((Number)HostDatabase.call(dictionary.getField("HEART_RATE_VARIABILITY_RMSSD").get(null),"value")).intValue();
            // Read observed extrema one night at a time, never a 7-day combined point batch.
            for(var n:nights) {
                List<SyncRecord> observed=new ArrayList<>(),timeline=new ArrayList<>(n.stages());
                timeline.add(new SyncRecord(SyncRecord.SLEEP_WINDOW,n.start(),n.end(),0,0,0,0,n.zone()));
                points(observed,scoped,n.start(),n.end(),2002,SyncRecord.HEART,0);
                points(observed,scoped,n.start(),n.end(),2103,SyncRecord.OXYGEN,10);
                points(observed,scoped,n.start(),n.end(),hrv,SyncRecord.HRV,0);
                vitals.addAll(SleepVitals.summarize(timeline,observed,sleepReports));
            }
            for(var r:vitals)add(rows,r);
            io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_SLEEP_VITALS_READ sessions="+nights.size()+" summaries="+vitals.size());
        }
        if ((mask & (1 << SyncRecord.ACTIVITY)) != 0) { daily(rows, user, from, until); minutes(rows,scoped,from,until); }
        List<WorkoutRecord> workouts=(mask&(1<<HealthSyncConfig.WORKOUT_BIT))!=0?workouts(scoped,from,until):List.of();
        List<ScaleRecord> scaleRows=(mask&(1<<HealthSyncConfig.SCALE_BIT))!=0?scales(account,user,from,until):List.of();
        List<EcgRecord> ecgRows=(mask&(1<<HealthSyncConfig.ECG_BIT))!=0?ecgs(scoped,from,until):List.of();
        if (!account.equals(account())) throw new IllegalStateException("HUAWEI_ACCOUNT_CHANGED");
        // Late updates replace the same native record key; identical duplicated clients do not multiply data.
        Map<String, SyncRecord> unique = new LinkedHashMap<>();
        for (SyncRecord r : rows) unique.put(r.kind()+":"+r.start()+":"+r.mode(), r);
        long end=until,start=from;for(var r:workouts)end=Math.max(end,r.end());for(var r:ecgRows)end=Math.max(end,r.end());for(var r:unique.values()){end=Math.max(end,r.end());start=Math.min(start,r.start());}
        return new SyncBatch(hash(account+"\n"+mac.toUpperCase(Locale.ROOT)), start, end, new ArrayList<>(unique.values()),workouts,scaleRows,ecgRows);
    }
    private void readSleep(List<SyncRecord> rows, List<SyncRecord> sleepReports,
                           String scoped, SleepSourceWindow window) throws Exception {
        String left = Long.toString(window.readFrom), right = Long.toString(window.readUntil);
        try (Cursor c = db.query("SELECT start_time,end_time,type_id,timezone,modified_time FROM sample_session_core WHERE"
                + scoped + " AND type_id IN (22101,22102,22103,22104,22105) AND sync_status!=2"
                + " AND start_time>=? AND end_time<=? LIMIT 30001", left, right)) {
            if (c.getCount() > SyncBatch.MAX_RECORDS) throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");
            while (c.moveToNext()) {
                window.add(new SyncRecord(SyncRecord.SLEEP, c.getLong(0), c.getLong(1),
                        SleepStages.fromHuawei(c.getInt(2)), 0, 0, 0, zone(c.getString(3))), c.getLong(4), null);
            }
        }
        try (Cursor c = db.query("SELECT start_time,end_time,meta_data,timeZone,modified_time FROM sample_sequence WHERE"
                + scoped + " AND type_id=700013 AND sync_status!=2 AND start_time>=? AND end_time<=? LIMIT 30001",
                left, right)) {
            if (c.getCount() > SyncBatch.MAX_RECORDS) throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");
            while (c.moveToNext()) {
                window.add(new SyncRecord(SyncRecord.SLEEP_WINDOW, c.getLong(0), c.getLong(1),
                        0, 0, 0, 0, zone(c.getString(3))), c.getLong(4), c.getString(2));
            }
        }
        // Resolve report revisions before reading their averages or normalizing stages.
        for (var row : window.records()) {
            add(rows, row);
            if (row.kind() != SyncRecord.SLEEP_WINDOW || window.metadata(row) == null) continue;
            JSONObject report = new JSONObject(window.metadata(row));
            for (int kind : new int[]{SyncRecord.SLEEP_HEART, SyncRecord.SLEEP_OXYGEN, SyncRecord.SLEEP_HRV}) {
                String key = kind == SyncRecord.SLEEP_HEART ? "avgHeartrate"
                        : kind == SyncRecord.SLEEP_OXYGEN ? "avgOxygenSaturation" : "avgHrv";
                int max = kind == SyncRecord.SLEEP_HEART ? 250 : kind == SyncRecord.SLEEP_OXYGEN ? 100 : 200;
                double avg = report.optDouble(key, Double.NaN);
                if (Double.isFinite(avg) && avg > 0 && avg <= max)
                    sleepReports.add(new SyncRecord(kind, row.start(), row.end(), Math.round(avg), 0, 0, 0, row.zone()));
            }
            double breath = report.optDouble("avgBreathrate", Double.NaN);
            if (Double.isFinite(breath) && breath >= 6 && breath <= 50)
                add(rows, new SyncRecord(SyncRecord.BREATH, row.start(), row.end(), Math.round(breath * 10),
                        0, 0, 0, row.zone()));
        }
    }

    /** Health 17 dictionary OBSTRUCTIVE_SLEEP_APNEA: OSA_LEVEL 1..4 = normal/mild/moderate/severe.
     * OPPO DBOsaResult uses 0..3 for the same grades and one row per sleep day. */
    private void osa(List<SyncRecord> rows,String scoped,long from,long until)throws Exception {
        Map<Integer,SyncRecord> days=new TreeMap<>();
        try(Cursor c=db.query("SELECT start_time,value,unit_id,timeZone FROM sample_point_health WHERE"+scoped
                +" AND type_id=500002847 AND sync_status!=2 AND unit_id=0 AND start_time>=? AND start_time<? ORDER BY start_time,modified_time",
                Long.toString(from),Long.toString(until))) {
            int count=0;
            while(c.moveToNext()) {
                if(++count>SyncBatch.MAX_RECORDS)throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");
                double raw=c.getDouble(1);
                if(!Double.isFinite(raw)||raw!=Math.rint(raw))continue;
                int level=(int)raw;
                if(level<1||level>4)continue;
                String zone=zone(c.getString(3));
                long start=c.getLong(0);
                LocalDate day=SleepTimeline.day(start,ZoneId.of(zone));
                int date=day.getYear()*10000+day.getMonthValue()*100+day.getDayOfMonth();
                days.put(date,new SyncRecord(SyncRecord.OSA,start,start+1,level-1,0,0,0,zone));
            }
        }
        for(var r:days.values())add(rows,r);
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_OSA_READ days="+days.size());
    }

    private Identity identity(String account,String mac)throws Exception {
        if(sessionIdentity!=null){if(!sessionIdentity.account().equals(account)||!sessionIdentity.mac().equals(mac))throw new IllegalStateException("HUAWEI_ACCOUNT_CHANGED");return sessionIdentity;}
        long user;
        try (Cursor c = db.query("SELECT _id FROM hihealth_user WHERE huid=?", account)) {
            if (!c.moveToFirst()) throw new IllegalStateException("HUAWEI_USER_MISSING");
            user = c.getLong(0);
            if (c.moveToNext()) throw new IllegalStateException("HUAWEI_USER_AMBIGUOUS");
        }
        List<String> clients = new ArrayList<>();
        try (Cursor c = db.query("SELECT dc._id FROM hihealth_dataclient dc JOIN hihealth_device d ON d._id=dc.device_id"
                + " WHERE dc.user_id=? AND dc.app_id=1 AND UPPER(d.device_mac)=?", Long.toString(user), mac.toUpperCase(Locale.ROOT))) {
            while (c.moveToNext()) { long id = c.getLong(0); if (id > 0) clients.add(Long.toString(id)); }
        }
        if (clients.isEmpty() || clients.size() > 32) throw new IllegalStateException("WATCH_CLIENT_UNAVAILABLE");
        String scoped = " client_id IN (" + String.join(",", clients) + ") ";
        sessionIdentity=new Identity(account,mac,user,scoped);return sessionIdentity;
    }
    private List<EcgRecord> ecgs(String scoped,long from,long until)throws Exception {
        Map<Long,EcgRecord> records=new TreeMap<>();int skipped=0;
        try(Cursor c=db.query("SELECT start_time,end_time,data,meta_data FROM sample_sequence WHERE"+scoped+" AND type_id=700009 AND sync_status!=2 AND start_time>=? AND start_time<? AND end_time<="+System.currentTimeMillis()+" ORDER BY start_time DESC,modified_time ASC",Long.toString(from),Long.toString(until))) {
            while(c.moveToNext()) {
                if(!records.containsKey(c.getLong(0))&&records.size()>=32)throw new IllegalStateException("ECG_WINDOW_TOO_LARGE");
                try {
                    String raw=sequenceText(c.getString(2)),meta=c.getString(3);
                    meta=SequenceCodec.huawei(SequenceCodec.external(app.getFilesDir(),meta));
                    JSONObject m=new JSONObject(meta);org.json.JSONArray array=new org.json.JSONArray(raw);
                    List<Float> samples=new ArrayList<>(Math.min(array.length(),EcgRecord.SAMPLES));if(array.length()!=EcgRecord.SAMPLES)throw new IllegalArgumentException("ECG_SAMPLES");
                    for(int i=0;i<array.length();i++)samples.add((float)array.getDouble(i));
                    var row=new EcgRecord(c.getLong(0),c.getLong(1),m.getInt("averageHeartRate"),samples,m.optString("ecgAppVersion",""),m.getLong("ecgArrhyType"));records.put(row.start(),row);
                }catch(IllegalArgumentException|org.json.JSONException e){skipped++;}
            }
        }
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_ECG_READ count="+records.size()+" unsupported="+skipped);return new ArrayList<>(records.values());
    }
    private String sequenceText(String raw)throws java.io.IOException {
        return SequenceCodec.huawei(SequenceCodec.external(app.getFilesDir(),raw));
    }
    private List<ScaleRecord> scales(String owner,long user,long from,long until) throws Exception {
        Map<String,Map<Integer,Double>> fields=new LinkedHashMap<>(); Map<String,String> sources=new HashMap<>(); Map<String,Long> times=new HashMap<>();
        // Recognize scale clients by co-timed weight, fat and muscle measurements; DB device_type is not HwDevice productType.
        String types=ScaleRecord.TYPES.stream().sorted().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        try(Cursor c=db.query("SELECT p.start_time,p.type_id,p.value,p.unit_id,d.device_unique_code,d._id,p.client_id FROM sample_point_health p"
                +" JOIN hihealth_dataclient dc ON dc._id=p.client_id JOIN hihealth_device d ON d._id=dc.device_id"
                +" WHERE dc.user_id=? AND dc.app_id=1 AND EXISTS (SELECT 1 FROM sample_point_health w JOIN sample_point_health f ON f.client_id=w.client_id AND f.start_time=w.start_time AND f.type_id=2001 AND f.sync_status!=2 JOIN sample_point_health m ON m.client_id=w.client_id AND m.start_time=w.start_time AND m.type_id=2023 AND m.sync_status!=2 WHERE w.client_id=p.client_id AND w.type_id=2004 AND w.sync_status!=2) AND p.type_id IN ("+types+") AND p.sync_status!=2"
                +" AND p.start_time>=? AND p.start_time<=? ORDER BY p.modified_time LIMIT 10001",
                Long.toString(user),Long.toString(from),Long.toString(until))) {
            int count=0;
            while(c.moveToNext()) {
                if(++count>10000)throw new IllegalStateException("SCALE_WINDOW_TOO_LARGE");
                if(c.getInt(3)!=0)throw new IllegalStateException("SCALE_UNIT_UNVERIFIED");
                double value=c.getDouble(2); if(!Double.isFinite(value)||value<=0)continue;
                String origin=c.getString(4); if(origin==null||origin.isBlank())origin="local:"+c.getLong(5);
                String source=hash(owner+"\nscale\n"+origin),key=source+":"+c.getLong(0);
                sources.put(key,source);times.put(key,c.getLong(0));
                fields.computeIfAbsent(key,k->new HashMap<>()).put(c.getInt(1),value);
            }
        }
        List<ScaleRecord> result=new ArrayList<>();
        for(var e:fields.entrySet())if(e.getValue().containsKey(2004))result.add(new ScaleRecord(sources.get(e.getKey()),times.get(e.getKey()),e.getValue()));
        result.sort(Comparator.comparingLong(ScaleRecord::time));
        if(!owner.equals(account()))throw new IllegalStateException("HUAWEI_ACCOUNT_CHANGED");
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_SCALE_READ count="+result.size());
        return result;
    }
    @FunctionalInterface interface WorkoutSource {
        WorkoutRecord read() throws java.io.IOException, org.json.JSONException;
    }
    /** Keep database and window-limit failures outside the per-record decoding boundary. */
    static final class WorkoutWindow {
        private final Map<String,WorkoutRecord> records = new LinkedHashMap<>();
        private int invalid, unsupported;
        void add(WorkoutSource row) {
            try {
                WorkoutRecord r = row.read();
                if (r == null) unsupported++;
                else records.put(r.sourceType()+":"+r.start(), r);
            } catch (IllegalArgumentException | DateTimeException | java.io.IOException | org.json.JSONException malformed) {
                invalid++;
            }
        }
        int invalid() { return invalid; }
        List<WorkoutRecord> result() {
            if (records.isEmpty() && invalid > 0) throw new IllegalStateException("WORKOUT_SOURCE_INVALID");
            return new ArrayList<>(records.values());
        }
    }
    private List<WorkoutRecord> workouts(String scoped,long from,long until) throws Exception {
        var window = new WorkoutWindow();
        try(Cursor c=db.query("SELECT start_time,end_time,meta_data,timeZone,data FROM sample_sequence WHERE"+scoped
                +" AND type_id IN (30001,30003) AND sync_status!=2 AND start_time>=? AND start_time<? AND end_time<="+System.currentTimeMillis()+" ORDER BY modified_time LIMIT 129",
                Long.toString(from),Long.toString(until))) {
            int count=0;
            while(c.moveToNext()) {
                if(++count>128)throw new IllegalStateException("WORKOUT_WINDOW_TOO_LARGE");
                long start=c.getLong(0), end=c.getLong(1);
                String metadata=c.getString(2), zone=c.getString(3), raw=c.getString(4);
                window.add(() -> decodeWorkout(start,end,metadata,zone,raw));
            }
        }
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_WORKOUT_READ count="+window.records.size()
                +" unsupported="+window.unsupported+" skipped="+window.invalid());
        return window.result();
    }
    private WorkoutRecord decodeWorkout(long start,long end,String metadata,String zone,String raw)
            throws java.io.IOException, org.json.JSONException {
        String json=sequenceText(metadata);
        if(!json.startsWith("{")) return null;
        JSONObject m=new JSONObject(json); int type=m.optInt("sportType",-1);
        try{WorkoutRecord.mode(type);}catch(IllegalArgumentException unsupported){return null;}
        String detail=raw==null?null:sequenceText(raw);
        String coordinate=WorkoutTrack.coordinate(m.optString("coordinate",""),m.optString("vendor",""),m.optBoolean("mIsNewCoordinate",false));
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_GPS_SOURCE "+WorkoutTrack.diagnostics(detail,coordinate,start,end));
        WorkoutRecord r=new WorkoutRecord(start,end,type,m.getLong("totalTime"),
                m.getLong("totalDistance"),m.getLong("totalCalories"),m.optInt("totalSteps",0),
                m.optInt("avgHeartRate",0),pace(m.optDouble("avgPace",0)),pace(m.optDouble("bestPace",0)),zone(zone),
                WorkoutTrack.parse(detail,coordinate,start,end),WorkoutDetail.parse(detail,start,end),
                m.optInt("avgStepRate",0),m.optInt("bestStepRate",0));
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_WORKOUT_DETAIL_SOURCE type="+type+" streams="+r.detail().series().keySet()+" samples="+r.detail().series().values().stream().mapToInt(java.util.List::size).sum()+" laps="+r.detail().laps().size()+" gps="+r.track().points().size()+" gpsCandidates="+(detail==null?0:detail.lines().filter(line->line.startsWith("tp=lbs;")).count()));
        return r;
    }
    private static int pace(double value) { return Double.isFinite(value)&&value>=30&&value<=7200?(int)Math.round(value):0; }
    private void inspectWeight(long user) throws Exception {
        try(Cursor c=db.query("SELECT dc.app_id,d.device_type,COUNT(*),COUNT(DISTINCT p.start_time),MIN(p.value)>=1 AND MAX(p.value)<=300 FROM sample_point_health p"
                +" JOIN hihealth_dataclient dc ON dc._id=p.client_id LEFT JOIN hihealth_device d ON dc.device_id=d._id"
                +" WHERE dc.user_id=? AND p.type_id=2004 AND p.start_time>=? GROUP BY dc.app_id,d.device_type",
                Long.toString(user),Long.toString(System.currentTimeMillis()-90L*86400000))) {
            while(c.moveToNext()) io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_SCALE_SOURCE app="+c.getInt(0)+" deviceType="+c.getInt(1)+" count="+c.getLong(2)+" times="+c.getLong(3)+" kgRange="+(c.getInt(4)==1));
        }
        // Current signed-in person only; scale clients must not be restricted to the active watch.
        try(Cursor c=db.query("SELECT type_id,unit_id,COUNT(*),COUNT(DISTINCT client_id) FROM sample_point_health WHERE client_id IN"
                +" (SELECT _id FROM hihealth_dataclient WHERE user_id=?) AND type_id IN (2004,2001,2022,2023,2024,2033,2026,2027,2028,2030,2051,2053)"
                +" AND start_time>=? GROUP BY type_id,unit_id",Long.toString(user),Long.toString(System.currentTimeMillis()-90L*86400000))) {
            while(c.moveToNext()) io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_SCALE_PROBE type="+c.getInt(0)+" unit="+c.getInt(1)+" count="+c.getLong(2)+" clients="+c.getLong(3));
        }
    }
    private void inspectExtended(String scoped) throws Exception {
        inspectWorkouts(scoped);
        Class<?> dictionary=Class.forName("com.huawei.hihealth.dictionary.utils.DicDataTypeUtil$DataType",false,loader);
        for(String name:List.of("HEART_RATE_VARIABILITY_RMSSD","SKIN_TEMPERATURE","BODY_TEMPERATURE","AVERAGE_WRIST_TEMPERATURE_ALL_NIGHT_VALUE")) {
            int type=((Number)HostDatabase.call(dictionary.getField(name).get(null),"value")).intValue();
            try(Cursor c=db.query("SELECT unit_id,COUNT(*),SUM(CASE WHEN value>0 THEN 1 ELSE 0 END) FROM sample_point_health WHERE"
                    +scoped+" AND type_id=? AND start_time>=? GROUP BY unit_id",Integer.toString(type),Long.toString(System.currentTimeMillis()-7L*86400000))) {
                if(c.getCount()==0)io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_EXTENDED kind="+name+" type="+type+" count=0");
                while(c.moveToNext()) io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_EXTENDED kind="+name+" type="+type+" unit="+c.getInt(0)+" count="+c.getLong(1)+" positive="+c.getLong(2));
            }
        }
        try(Cursor c=db.query("SELECT type_id,COUNT(*) FROM sample_sequence WHERE"+scoped
                +" AND type_id BETWEEN 30001 AND 30030 AND start_time>=? GROUP BY type_id",Long.toString(System.currentTimeMillis()-90L*86400000))) {
            while(c.moveToNext()) io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_WORKOUT_SAMPLE type="+c.getInt(0)+" count="+c.getLong(1));
        }
    }
    private void inspectWorkouts(String scoped) throws Exception {
        int count=0;
        try(Cursor c=db.query("SELECT start_time,end_time,meta_data,LENGTH(data),type_id FROM sample_sequence WHERE"+scoped
                +" AND type_id BETWEEN 30001 AND 30030 AND start_time>=? LIMIT 64",Long.toString(System.currentTimeMillis()-90L*86400000))) {
            while(c.moveToNext()) {
                JSONObject meta=new JSONObject(c.getString(2)); count++;
                int sport=meta.optInt("sportType",-1);
                io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_WORKOUT_CONTRACT type="+c.getInt(4)+" sport="+sport+" inlineBytes="+c.getLong(3)
                    +" recent="+(c.getLong(0)>=System.currentTimeMillis()-7L*86400000)
                    +" durationMillis="+(meta.optLong("totalTime",-1)<=c.getLong(1)-c.getLong(0))
                    +" gps="+meta.optBoolean("hasTrackPoint",false));
            }
        }
    }
    private void points(List<SyncRecord> rows, String scoped, long from, long until, int type, int kind, int mode) throws Exception {
        try (Cursor c = db.query("SELECT start_time,end_time,value,timeZone FROM sample_point_health WHERE" + scoped
                + " AND type_id=? AND sync_status!=2 AND start_time>=? AND start_time<? AND end_time<="+System.currentTimeMillis()+" ORDER BY modified_time LIMIT 30001",
                Integer.toString(type), Long.toString(from), Long.toString(until))) {
            while (c.moveToNext()) {
                long start = c.getLong(0), end = c.getLong(1), value = integer(c, 2);
                if(kind==SyncRecord.HRV) end=start+1; // Native instantaneous RMSSD; 1 ms is the wire interval only.
                if (value <= 0 || end <= start) continue;
                add(rows, new SyncRecord(kind, start, end, value, 0, 0, mode, zone(c.getString(3))));
            }
        }
    }
    private void walkingHeart(List<SyncRecord> rows,String scoped,long from,long until)throws Exception {
        // Source time zones define calendar days, including DST and travel. A split window
        // still derives from the whole day, rather than averaging several partial averages.
        record Day(LocalDate date,String zone) {}
        Set<Day> days=new LinkedHashSet<>();
        for(var r:rows)if(r.kind()==SyncRecord.HEART&&r.mode()==0)
            days.add(new Day(Instant.ofEpochMilli(r.start()).atZone(ZoneId.of(r.zone())).toLocalDate(),r.zone()));
        for(var day:days) {
            ZoneId z=ZoneId.of(day.zone());long start=day.date().atStartOfDay(z).toInstant().toEpochMilli();
            long end=Math.min(System.currentTimeMillis(),day.date().plusDays(1).atStartOfDay(z).toInstant().toEpochMilli());
            var minutes = minuteRows(scoped, start, end, true);
            List<WalkingHeartRate.Workout> workouts=new ArrayList<>();
            try(Cursor c=db.query("SELECT start_time,end_time FROM sample_sequence WHERE"+scoped
                    +" AND type_id IN (30001,30003) AND sync_status!=2 AND start_time<? AND end_time>? LIMIT 129",Long.toString(end),Long.toString(start))) {
                while(c.moveToNext()){if(workouts.size()>=128)throw new IllegalStateException("WORKOUT_WINDOW_TOO_LARGE");workouts.add(new WalkingHeartRate.Workout(c.getLong(0),c.getLong(1)));}
            }
            List<SyncRecord> observed=new ArrayList<>();points(observed,scoped,start,end,2002,SyncRecord.HEART,0);
            var beats=observed.stream().filter(r->r.zone().equals(day.zone())).map(r->new WalkingHeartRate.Beat(r.start(),(int)r.value())).toList();
            var steps=minutes.stream().filter(r->r.zone().equals(day.zone())).map(r->new WalkingHeartRate.Minute(r.start(),(int)r.value())).toList();
            var result=WalkingHeartRate.compute(steps,beats,workouts);
            if(result!=null)add(rows,new SyncRecord(SyncRecord.HEART,result.timestampMs(),result.timestampMs()+1,result.averageBpm(),0,0,4,day.zone()));
        }
    }
    private void daily(List<SyncRecord> rows, long user, long from, long until) throws Exception {
        ZoneId phone = ZoneId.systemDefault();
        long now = System.currentTimeMillis();
        String aggregate;
        try (Cursor c = db.query("SELECT _id FROM hihealth_dataclient WHERE user_id=? AND app_id=0 AND device_id=0", Long.toString(user))) {
            if (!c.moveToFirst()) return;
            aggregate = c.getString(0);
            if (c.moveToNext()) throw new IllegalStateException("DAILY_AGGREGATE_AMBIGUOUS");
        }
        Map<String, long[]> days = new LinkedHashMap<>();
        Map<String, ZoneId[]> zones = new HashMap<>();
        try (Cursor c = db.query("SELECT date,stat_type,value,timeZone,unit_id FROM hihealth_stat_day WHERE user_id=?"
                + " AND client_id=? AND hihealth_type=0 AND date>=? AND date<=? AND stat_type IN (40002,40004,40003) ORDER BY modified_time",
                Long.toString(user), aggregate, Instant.ofEpochMilli(from).atZone(phone).toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE),Instant.ofEpochMilli(until-1).atZone(phone).toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE))) {
            while (c.moveToNext()) {
                String day = c.getString(0);
                long[] values = days.computeIfAbsent(day, ignored -> new long[]{-1,-1,-1});
                int index = switch(c.getInt(1)) { case 40002 -> 0; case 40004 -> 1; default -> 2; };
                values[index] = integer(c, 2);
                zones.computeIfAbsent(day, ignored -> new ZoneId[3])[index] = ZoneId.of(zone(c.getString(3)));
            }
        }
        for (var entry : days.entrySet()) {
            ZoneId zone = ActivityMinutes.aggregateZone(zones.get(entry.getKey()), phone);
            LocalDate date = LocalDate.parse(entry.getKey(), DateTimeFormatter.BASIC_ISO_DATE);
            var record = ActivityMinutes.day(date, zone, phone, from, until, now, entry.getValue());
            if (record != null) add(rows, record);
        }
    }
    private List<SyncRecord> minuteRows(String scoped, long from, long until, boolean stepsOnly) throws Exception {
        var samples = new ActivityMinutes.Window();
        String types = stepsOnly ? "type_id=2" : "type_id IN (2,3,4,7)";
        try(Cursor c=db.query("SELECT client_id,type_id,start_time,end_time,value,unit_id,timeZone FROM sample_point WHERE"+scoped
                +" AND "+types+" AND sync_status!=2 AND start_time>=? AND start_time<? AND end_time<=? ORDER BY modified_time LIMIT 50001",Long.toString(from),Long.toString(until),Long.toString(System.currentTimeMillis()))) {
            int count = 0;
            while (c.moveToNext()) {
                if (++count > 50000) throw new IllegalStateException("ACTIVITY_MINUTE_LIMIT");
                long start = c.getLong(2);
                try {
                    samples.add(new ActivityMinutes.Sample(c.getLong(0),c.getInt(1),start,c.getLong(3),
                            integer(c,4),c.getInt(5),zone(c.getString(6))));
                } catch (IllegalArgumentException | DateTimeException invalid) { samples.reject(start); }
            }
        }
        var result = samples.records();
        if (samples.skipped() > 0) io.github.watchlink.alarm.probe.ProbeLog.info(
                "HEALTH_SYNC_ACTIVITY_INVALID_MINUTES skipped="+samples.skipped()+" stepsOnly="+stepsOnly);
        return result;
    }
    private void minutes(List<SyncRecord> rows,String scoped,long from,long until)throws Exception {
        List<SyncRecord> normalized=minuteRows(scoped, from, until, false);
        // SportDataDetailStat groups absolute minute timestamps in the phone zone.
        ZoneId phone = ZoneId.systemDefault();
        Map<LocalDate,long[]> sums=ActivityMinutes.totals(normalized, phone);
        Map<LocalDate,SyncRecord> days=new HashMap<>();
        for (var r : rows) if (r.kind() == SyncRecord.ACTIVITY)
            days.put(Instant.ofEpochMilli(r.start()).atZone(ZoneId.of(r.zone())).toLocalDate(), r);
        int deferred=0;
        for (var r : normalized) {
            LocalDate date=Instant.ofEpochMilli(r.start()).atZone(phone).toLocalDate();
            var day=days.get(date);
            if (day != null && ActivityMinutes.conflicts(r, day, sums.get(date))) deferred++;
            else add(rows,r);
        }
        io.github.watchlink.alarm.probe.ProbeLog.info("HEALTH_SYNC_ACTIVITY_READ minutes="+(normalized.size()-deferred)+" totalDays="+days.size()+" deferredMinutes="+deferred);
    }
    static long integer(Cursor c, int index) {
        double value = c.getDouble(index);
        if (c.isNull(index) || !Double.isFinite(value) || value != Math.rint(value))
            throw new IllegalArgumentException("NON_INTEGER_METRIC");
        return (long)value;
    }
    public static String zone(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("SOURCE_TIMEZONE_MISSING");
        return ZoneId.of(value.trim()).getId();
    }
    private static void add(List<SyncRecord> rows, SyncRecord r) {
        if (rows.size() >= SyncBatch.MAX_RECORDS) throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");
        rows.add(r);
    }
    public static String hash(String value) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) result.append(String.format(Locale.ROOT, "%02x", b & 255));
        return result.toString();
    }
}
