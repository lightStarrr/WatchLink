package io.github.watchlink.healthsync;

import java.time.*;
import java.util.*;
import java.util.regex.*;

/** Host-local upload exclusion ledger. Shared SQLite state protects every host process and retries. */
public final class CloudPolicy {
    public static final String LEDGER="WatchLinkLocalOnlyV1";
    public record Table(String name,String time,String source,boolean daily,boolean updated) {}
    // OPPO merges activity, workout, heart, oxygen and stress summaries across devices.
    // Those rows can contain local samples even with an unrelated or empty device ID.
    // The sleep, wrist and physical/mental entries below carry a source identifier.
    public static final List<Table> TABLES=List.of(
        new Table("DBSportDataDetail","start_time","device_unique_id",false,true),new Table("DBSportDataStat","date","",true,true),
        new Table("DBOneTimeSport","start_time","device_unique_id",false,true),new Table("DBOneTimeSportStat","date","",true,true),
        new Table("DBHeartRate","data_created_timestamp","device_unique_id",false,true),new Table("DBHeartRateDataStatTable","date","",true,true),
        new Table("DBBloodOxygenSaturation","data_created_timestamp","device_unique_id",false,true),new Table("DBBloodOxygenSaturationDataStat","date","",true,true),
        new Table("DBStressTable","data_created_timestamp","device_unique_id",false,true),new Table("DBStressDataStatTable","date","",true,true),
        new Table("DBSleepTable","start_time","device_unique_id",false,true),new Table("DBSleepDataStatTable","date","device_unique_id",true,true),new Table("DBSleepDayStat","date","device_unique_id",true,true),
        new Table("DBSleepIndex","data_created_timestamp","device_unique_id",false,true),new Table("DBSleepHeartRateStat","date","",true,false),
        new Table("DBPhysicalMentalStatus","start_timestamp","data_client",false,false),new Table("DBPhysicalMentalStat","date","data_client",true,false),
        new Table("DBWristTemperature","start_timestamp","data_client",false,false),new Table("DBWristTemperatureStat","date","data_client",true,false),
        new Table("DBOsaResult","date","",true,true),
        new Table("DBWeightBodyFatTable","measurement_timestamp","device_unique_id",false,false),new Table("DBECGRecord","start_time_stamp","device_unique_id",false,false));
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> MERGED = new HashSet<>();
    static { for (Table table : TABLES) if (table.source().isEmpty()) MERGED.add(table.name()); }
    public record Range(String account,String table,long from,long until,int first,int last,String source) {
        // Earlier ledgers have no device hash. Retain all WatchLink sources for those rows.
        public Range(String account,String table,long from,long until,int first,int last) {
            this(account,table,from,until,first,last,"");
        }
        public Range {
            if (account == null || account.isBlank() || account.length() > 256
                    || TABLES.stream().noneMatch(t -> t.name().equals(table))
                    || from < 0 || until < from || first < 19700101 || last < first
                    || source == null || !source.isEmpty() && !HASH.matcher(source).matches())
                throw new IllegalArgumentException("CLOUD_RANGE_INVALID");
            date(first); date(last);
            if (MERGED.contains(table)) source = "";
        }
    }
    private static volatile List<Range> ranges=List.of();
    private static volatile boolean loaded;
    public static synchronized void replace(Collection<Range> values){ranges=compact(values);loaded=true;}
    public static synchronized void merge(Collection<Range> values){List<Range> all=new ArrayList<>(ranges);all.addAll(values);ranges=compact(all);}
    /** Only join intervals that cover every intervening day/millisecond. Never fill gaps. */
    public static List<Range> compact(Collection<Range> values){
        Map<String,Boolean> daily=new HashMap<>();for(Table t:TABLES)daily.put(t.name(),t.daily());
        List<Range> sorted=new ArrayList<>(values);sorted.sort(Comparator.comparing(Range::account).thenComparing(Range::table).thenComparing(Range::source)
                .thenComparingLong(r->daily.get(r.table())?r.first():r.from()));
        List<Range> out=new ArrayList<>();
        for(Range next:sorted){
            if(!out.isEmpty()){
                Range last=out.get(out.size()-1);
                boolean same=last.account().equals(next.account())&&last.table().equals(next.table())&&last.source().equals(next.source());
                boolean touches=daily.get(next.table())? !date(next.first()).isAfter(date(last.last()).plusDays(1))
                        : next.from()<=last.until() || last.until()!=Long.MAX_VALUE&&next.from()==last.until()+1;
                if(same&&touches){out.set(out.size()-1,new Range(last.account(),last.table(),Math.min(last.from(),next.from()),Math.max(last.until(),next.until()),Math.min(last.first(),next.first()),Math.max(last.last(),next.last()),last.source()));continue;}
            }out.add(next);
        }return List.copyOf(out);
    }
    private static LocalDate date(int d){return LocalDate.of(d/10000,d/100%100,d%100);}
    public static void reset(){loaded=false;ranges=List.of();}
    public static boolean loaded(){return loaded;}
    public static List<Range> snapshot(){return ranges;}
    static final List<String> SLEEP_DAY_TABLES = List.of(
            "DBSleepDataStatTable", "DBSleepDayStat", "DBSleepHeartRateStat", "DBPhysicalMentalStat");

    public static List<Range> imported(String account,SyncBatch batch){
        return imported(account, batch, ZoneId.systemDefault());
    }
    static List<Range> imported(String account,SyncBatch batch,ZoneId phone){
        Map<String,Map<Integer,long[]>> affected=new HashMap<>();
        List<Range> result = new ArrayList<>();
        // The writer groups main sleep and naps by the normalized session's 20:00-based day.
        for (var night : SleepTimeline.normalize(batch.records())) {
            for (String table : SLEEP_DAY_TABLES)
                result.add(new Range(account, table, night.start(), night.end(), night.dateKey(), night.dateKey(), batch.source()));
        }
        // The OSA writer keys DBOsaResult by OPPO's 20:00-based sleep day.
        for (var r : batch.records()) if (r.kind() == SyncRecord.OSA) {
            LocalDate day = SleepTimeline.day(r.start(), ZoneId.of(r.zone()));
            int date = day.getYear()*10000 + day.getMonthValue()*100 + day.getDayOfMonth();
            result.add(new Range(account, "DBOsaResult", r.start(), r.end(), date, date, batch.source()));
        }
        for(var r:batch.records()){
            String[] tables=switch(r.kind()){
                case SyncRecord.ACTIVITY -> new String[]{"DBSportDataStat"};
                case SyncRecord.ACTIVITY_MINUTE -> new String[]{"DBSportDataDetail","DBSportDataStat"};
                // HeartRateStat also writes resting HR into native PhysicalMentalStat (1074).
                case SyncRecord.HEART -> new String[]{"DBHeartRate","DBHeartRateDataStatTable","DBPhysicalMentalStat"};
                case SyncRecord.OXYGEN -> new String[]{"DBBloodOxygenSaturation","DBBloodOxygenSaturationDataStat"};
                case SyncRecord.STRESS -> new String[]{"DBStressTable","DBStressDataStatTable"};
                case SyncRecord.SLEEP_HEART -> new String[]{"DBSleepTable","DBSleepIndex","DBHeartRate","DBHeartRateDataStatTable"};
                case SyncRecord.SLEEP,SyncRecord.SLEEP_WINDOW,SyncRecord.BREATH,SyncRecord.SLEEP_OXYGEN,SyncRecord.SLEEP_HRV -> new String[]{"DBSleepTable","DBSleepIndex"};
                case SyncRecord.HRV -> new String[]{"DBPhysicalMentalStatus","DBPhysicalMentalStat"};
                case SyncRecord.WRIST -> new String[]{"DBWristTemperature"};
                case SyncRecord.WRIST_NIGHT -> new String[]{"DBWristTemperatureStat"};
                default -> new String[0];};
            // The manually written day totals carry a source date. OPPO's native
            // stat workers and HrvStats use the phone's calendar for absolute samples.
            ZoneId zone = switch (r.kind()) {
                case SyncRecord.ACTIVITY, SyncRecord.WRIST_NIGHT -> ZoneId.of(r.zone());
                default -> phone;
            };
            long stamp = r.kind() == SyncRecord.SLEEP_HEART ? r.end() : r.start();
            add(affected,tables,r.start(),r.end(),stamp,zone);
            if(r.kind()==SyncRecord.SLEEP_HEART)add(affected,new String[]{"DBPhysicalMentalStat"},r.end(),r.end(),r.end(),phone);
        }
        // OneTimeSportStat can also update DBSportDataStat with calories/training minutes.
        for(var r:batch.workouts())add(affected,new String[]{"DBOneTimeSport","DBOneTimeSportStat","DBSportDataStat"},r.start(),r.end(),r.start(),phone);
        for (var r : batch.scales()) {
            int date = dayKey(r.time(), phone);
            result.add(new Range(account,"DBWeightBodyFatTable",r.time(),r.time(),date,date,r.source()));
        }
        for(var r:batch.ecgs())add(affected,new String[]{"DBECGRecord"},r.start(),r.end(),r.start(),phone);
        affected.forEach((table,days)->days.forEach((date,span)->result.add(new Range(account,table,span[0],span[1],date,date,batch.source()))));
        return compact(result);
    }
    private static int dayKey(long stamp, ZoneId zone) {
        LocalDate d = Instant.ofEpochMilli(stamp).atZone(zone).toLocalDate();
        return d.getYear()*10000+d.getMonthValue()*100+d.getDayOfMonth();
    }
    private static void add(Map<String,Map<Integer,long[]>> affected,String[] tables,long from,long until,long stamp,ZoneId zone){
        int date=dayKey(stamp, zone);
        for(String table:tables){long[] span=affected.computeIfAbsent(table,k->new HashMap<>()).computeIfAbsent(date,k->new long[]{from,until});span[0]=Math.min(span[0],from);span[1]=Math.max(span[1],until);}
    }
    // V2 recorded absolute intervals, but not the phone zone used by OPPO at the
    // time. Keep the old guards and cover possible civil dates for those intervals
    // only, including travel across the date line. Never fill gaps between intervals.
    static List<Range> legacyDays(Range r) {
        List<String> tables = switch (r.table()) {
            case "DBBloodOxygenSaturation" -> List.of("DBBloodOxygenSaturationDataStat");
            case "DBStressTable" -> List.of("DBStressDataStatTable");
            case "DBPhysicalMentalStatus" -> List.of("DBPhysicalMentalStat");
            case "DBSportDataDetail" -> List.of("DBSportDataStat");
            case "DBOneTimeSport" -> List.of("DBOneTimeSportStat","DBSportDataStat");
            default -> List.of();
        };
        if (tables.isEmpty()) return List.of();
        int first = Math.max(19700101, dayKey(r.from(), ZoneOffset.ofHours(-12)));
        int last = dayKey(r.until(), ZoneOffset.ofHours(14));
        List<Range> result = new ArrayList<>();
        for (String table : tables)
            result.add(new Range(r.account(),table,r.from(),r.until(),first,last,r.source()));
        return result;
    }
    private static final Pattern PENDING=Pattern.compile("(?i)\\b(?:sync_status\\s*=\\s*(?:0|\\?)|updated\\s*=\\s*1)(?=\\s|[);]|$)");
    private static final Pattern TAIL=Pattern.compile("(?i)\\s+(?:order\\s+by|group\\s+by|limit|having)\\b");
    private static final Map<String,Pattern> FROM;
    static {Map<String,Pattern> patterns=new HashMap<>();for(Table t:TABLES)patterns.put(t.name(),Pattern.compile("(?i)\\bfrom\\s+`?"+t.name()+"`?(?:\\s+(?:AS\\s+)?([A-Za-z_][A-Za-z0-9_]*))?\\s+where\\s+"));FROM=Map.copyOf(patterns);}
    public static boolean isUpload(String sql){return sql!=null&&PENDING.matcher(sql).find();}
    public static String adaptSql(String sql){
        if(sql==null||sql.contains("/*WatchLinkLocalOnly*/")||!sql.stripLeading().toLowerCase(Locale.ROOT).startsWith("select ")||!isUpload(sql))return sql;
        String lower=sql.toLowerCase(Locale.ROOT);
        for(Table t:TABLES){if(!lower.contains(t.name().toLowerCase(Locale.ROOT)))continue;Matcher from=FROM.get(t.name()).matcher(sql);if(!from.find())continue;
            String guard=loaded?protectedRow(t,from.group(1)==null?t.name():from.group(1)):"1";
            if(guard.equals("0"))return sql;int tail=tail(sql,from.end());return sql.substring(0,from.end())+"/*WatchLinkLocalOnly*/ NOT ("+guard+") AND ("+sql.substring(from.end(),tail)+")"+sql.substring(tail);
        }return sql;
    }
    private static int tail(String sql,int from){Matcher m=TAIL.matcher(sql);return m.find(from)?m.start():sql.length();}
    private static String quoted(String value){return "'"+value.replace("'","''")+"'";}
    private static String protectedRow(Table t,String alias){
        record Owner(String account, String source) {}
        Map<Owner,List<String>> byOwner = new LinkedHashMap<>();
        String column = alias+"."+t.time();
        for (Range r : ranges) if (r.table().equals(t.name())) {
            var owner = new Owner(r.account(),r.source());
            byOwner.computeIfAbsent(owner,k->new ArrayList<>()).add(column+" BETWEEN "
                    +(t.daily()?r.first():r.from())+" AND "+(t.daily()?r.last():r.until()));
        }
        if (byOwner.isEmpty()) return "0";
        List<String> clauses = new ArrayList<>();
        String source = alias+"."+t.source();
        byOwner.forEach((owner,spans) -> {
            String device = owner.source().isEmpty() ? "" : " AND "+source+"="+quoted("WatchLink:"+owner.source());
            clauses.add("("+alias+".ssoid="+quoted(owner.account())+device+" AND "+balancedOr(spans,0,spans.size())+")");
        });
        // COALESCE keeps unrelated native rows with a NULL identifier uploadable.
        String owned = t.source().isEmpty() ? "" : " AND COALESCE("+source+" GLOB 'WatchLink:*' AND length("+source+")=74,0)";
        return "("+balancedOr(clauses,0,clauses.size())+owned+")";
    }
    // Sparse histories also stay below SQLite's expression depth limit, without broadening dates.
    private static String balancedOr(List<String> terms,int from,int until){if(until-from==1)return "("+terms.get(from)+")";int mid=(from+until)/2;return "("+balancedOr(terms,from,mid)+" OR "+balancedOr(terms,mid,until)+")";}
    public static void settle(HostDatabase db,String account)throws Exception {
        Set<String> affected=new HashSet<>();for(Range r:ranges)if(r.account().equals(account))affected.add(r.table());
        for(Table t:TABLES)if(affected.contains(t.name()))db.execute("UPDATE "+t.name()+" SET sync_status=1"+(t.updated()?",updated=0":"")+" WHERE ssoid=? AND sync_status!=2 AND "+protectedRow(t,t.name()),account);
    }
    private CloudPolicy(){}
}
