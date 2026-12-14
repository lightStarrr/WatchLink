package io.github.watchlink.healthsync;

import java.time.LocalDate;
import java.util.*;
import org.junit.Test;
import org.junit.After;
import static org.junit.Assert.*;

public class CloudPolicyTest {
    private static WorkoutRecord workout(long time) {
        return new WorkoutRecord(time, time + 60000, 257, 60000, 10, 1, 5, 70, 0, 0, "UTC");
    }

    @Test public void skippedWorkoutDoesNotPublishOrSettleAnUnrelatedNativeDay() throws Exception {
        long t = java.time.Instant.parse("2026-12-05T04:00:00Z").toEpochMilli();
        var row = workout(t);
        var window = new CloudWriteWindow(new SyncBatch("a".repeat(64), t, t + 60000, List.of(), List.of(row)));
        var existing = List.of(day("owner", 20261201, 20261201));
        CloudPolicy.replace(existing);
        CloudWriteWindow.Publisher publisher = b -> CloudPolicy.merge(CloudPolicy.imported("owner", b));
        window.beforeWrite(false, null, publisher);
        // Conflict found at preflight, or between preflight and the first mutation.
        for (int failAt : new int[]{1, 2}) {
            int[] checks = {0};
            assertThrows(IllegalStateException.class, () -> window.withWorkout(row, () -> {
                if (++checks[0] == failAt) throw new IllegalStateException("WORKOUT_OVERLAPS_OTHER_DEVICE");
            }, () -> window.beforeWrite(false, null, publisher)));
            assertEquals(failAt, checks[0]);
        }
        // Native readback already matches. There is no write to protect.
        window.withWorkout(row, () -> {}, () -> {});
        assertEquals(existing, CloudPolicy.snapshot());
        String sql = "SELECT * FROM DBOneTimeSportStat WHERE sync_status=0";
        assertEquals(sql, CloudPolicy.adaptSql(sql));
    }

    @Test public void sameDayPartialSuccessProtectsOnlyAcceptedWorkoutsAndKeepsOptOutLatched() throws Exception {
        long t = java.time.Instant.parse("2026-12-05T04:00:00Z").toEpochMilli();
        var skip = workout(t);
        var accepted = workout(t + 3600000);
        var later = workout(t + 7200000);
        var window = new CloudWriteWindow(new SyncBatch("a".repeat(64), t, later.end(), List.of(),
                List.of(skip, accepted, later)));
        var published = new ArrayList<SyncBatch>();
        window.beforeWrite(true, null, published::add);
        window.withWorkout(skip, () -> {}, () -> {});
        window.withWorkout(accepted, () -> {}, () -> {
            window.beforeWrite(false, null, published::add);
            assertEquals(List.of(accepted), published.get(0).workouts());
            window.beforeWrite(true, null, published::add);
        });
        window.withWorkout(later, () -> {}, () -> window.beforeWrite(true, null, published::add));
        assertEquals(2, published.size());
        assertEquals(List.of(later), published.get(1).workouts());
        var ranges = CloudPolicy.compact(published.stream().flatMap(b -> CloudPolicy.imported("owner", b).stream()).toList());
        assertEquals(1, ranges.stream().filter(r -> r.table().equals("DBOneTimeSportStat")).count());
        assertFalse(ranges.stream().anyMatch(r -> r.table().equals("DBOneTimeSport") && r.from() <= t));
    }

    @Test public void nativeSummaryDatesUsePhoneCalendarAcrossMidnight() {
        long at=java.time.Instant.parse("2026-12-31T18:00:00Z").toEpochMilli();
        var samples=List.of(new SyncRecord(SyncRecord.OXYGEN,at,at+1,95,0,0,10,"UTC"),
                new SyncRecord(SyncRecord.STRESS,at,at+1,35,0,0,0,"UTC"),
                new SyncRecord(SyncRecord.HRV,at,at+1,70,0,0,0,"UTC"),
                new SyncRecord(SyncRecord.ACTIVITY_MINUTE,at,at+60000,50,20,100,0,"UTC"));
        var workout=new WorkoutRecord(at,at+60000,258,60000,10,1,5,70,0,0,"UTC");
        var batch=new SyncBatch("a".repeat(64),at,at+60000,samples,List.of(workout));
        var ranges=CloudPolicy.imported("owner",batch,java.time.ZoneId.of("Asia/Shanghai"));
        for (String table : List.of("DBBloodOxygenSaturationDataStat","DBStressDataStatTable",
                "DBPhysicalMentalStat","DBSportDataStat","DBOneTimeSportStat")) {
            var day=ranges.stream().filter(r -> r.table().equals(table)).findFirst().orElseThrow();
            assertEquals(table,20270101,day.first());
            assertEquals(table,day.first(),day.last());
        }
        var totals = new SyncRecord(SyncRecord.ACTIVITY,at,at+60000,100,40,1000,0,"UTC");
        var sourceDay = CloudPolicy.imported("owner",new SyncBatch(batch.source(),at,at+60000,
                List.of(totals)),java.time.ZoneId.of("Asia/Shanghai"));
        assertEquals(20261231,sourceDay.get(0).first());
    }
    @Test public void sourceBoundRowsKeepNativeAndSecondWatchUploadable() {
        String source="a".repeat(64), other="b".repeat(64);
        for (String table : List.of("DBSleepDayStat","DBSleepDataStatTable","DBPhysicalMentalStat",
                "DBWristTemperatureStat","DBHeartRate")) {
            var own=new CloudPolicy.Range("owner",table,1,2,20261201,20261201,source);
            var second=new CloudPolicy.Range("owner",table,1,2,20261201,20261201,other);
            assertEquals(2,CloudPolicy.compact(List.of(own,second)).size());
            CloudPolicy.replace(List.of(own));
            String sql=CloudPolicy.adaptSql("SELECT * FROM "+table+" AS x WHERE sync_status=0");
            String field=table.contains("Physical")||table.contains("Wrist")?"data_client":"device_unique_id";
            assertTrue(sql,sql.contains("x."+field+"='WatchLink:"+source+"'"));
            assertFalse(sql,sql.contains(other));
            assertTrue(sql,sql.contains("COALESCE"));
        }
        CloudPolicy.replace(List.of(new CloudPolicy.Range("owner","DBSportDataStat",1,2,20261201,20261201,source)));
        String sql=CloudPolicy.adaptSql("SELECT * FROM DBSportDataStat WHERE sync_status=0");
        assertTrue(sql.contains("BETWEEN 20261201 AND 20261201"));
        assertFalse(sql.contains("device_unique_id"));
    }
    @Test public void legacyProtectionIncludesTravelDatesWithoutFillingHistoryGaps() {
        long evening=java.time.Instant.parse("2026-12-31T18:00:00Z").toEpochMilli();
        long morning=java.time.Instant.parse("2027-01-08T06:00:00Z").toEpochMilli();
        var old=new CloudPolicy.Range("owner","DBStressTable",evening,evening+1,20261231,20261231);
        var later=new CloudPolicy.Range("owner","DBStressTable",morning,morning+1,20270108,20270108);
        var all=new ArrayList<>(CloudPolicy.legacyDays(old));
        all.addAll(CloudPolicy.legacyDays(later));
        assertEquals(2,CloudPolicy.compact(all).size());
        assertEquals(20261231,all.get(0).first());
        assertEquals(20270101,all.get(0).last());
        assertEquals(20270107,all.get(1).first());
        assertEquals(20270108,all.get(1).last());
        assertEquals("DBStressDataStatTable",all.get(1).table());
        assertTrue(CloudPolicy.legacyDays(all.get(1)).isEmpty());
        CloudPolicy.replace(List.of(new CloudPolicy.Range("owner","DBPhysicalMentalStat",1,2,20261201,20261201)));
        assertTrue(CloudPolicy.adaptSql("SELECT * FROM DBPhysicalMentalStat WHERE sync_status=0")
                .contains("data_client GLOB 'WatchLink:*'"));
    }
    @Test public void protectsActualNativeSleepDayAcrossEveningAndYearBoundary() {
        long at = java.time.Instant.parse("2026-12-31T21:00:00Z").toEpochMilli();
        long end = at + 3600000;
        var stage = new SyncRecord(SyncRecord.SLEEP, at, end, 3, 0, 0, 0, "UTC");
        var report = new SyncRecord(SyncRecord.SLEEP_WINDOW, at, end, 0, 0, 0, 0, "UTC");
        var batch = new SyncBatch("a".repeat(64), at, end, List.of(stage, report));
        CloudPolicy.replace(CloudPolicy.imported("owner", batch));
        for (String table : List.of("DBSleepDataStatTable", "DBSleepDayStat", "DBSleepHeartRateStat", "DBPhysicalMentalStat")) {
            String filter = CloudPolicy.adaptSql("SELECT * FROM " + table + " WHERE sync_status=0");
            assertTrue(filter, filter.contains("BETWEEN 20270101 AND 20270101"));
            assertFalse(filter, filter.contains("20261231"));
        }
        assertTrue(CloudPolicy.adaptSql("SELECT * FROM DBSleepTable WHERE sync_status=0")
                .contains("BETWEEN " + at + " AND " + end));
    }
    @Test public void sleepOnlyImportProtectsHeartAndWakingDayWithoutAdjacentDates(){
        long start=java.time.Instant.parse("2026-12-31T22:00:00Z").toEpochMilli(),end=java.time.Instant.parse("2027-01-01T06:00:00Z").toEpochMilli();
        var hr=new SyncRecord(SyncRecord.SLEEP_HEART,start,end,60,50,80,0,"UTC");
        var ranges=CloudPolicy.imported("owner",new SyncBatch("a".repeat(64),start,end,List.of(hr)));
        var raw=ranges.stream().filter(r->r.table().equals("DBHeartRate")).findFirst().orElseThrow();
        assertTrue(raw.from()<=end&&raw.until()>=end);
        var day=ranges.stream().filter(r->r.table().equals("DBHeartRateDataStatTable")).findFirst().orElseThrow();
        var local=java.time.Instant.ofEpochMilli(end).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        int nativeDay=local.getYear()*10000+local.getMonthValue()*100+local.getDayOfMonth();
        assertEquals(nativeDay,day.first());assertEquals(day.first(),day.last());
        CloudPolicy.replace(ranges);
        assertTrue(CloudPolicy.adaptSql("SELECT * FROM DBHeartRate WHERE sync_status=0").contains("GLOB 'WatchLink:*'"));
        assertTrue(CloudPolicy.adaptSql("SELECT * FROM DBHeartRateDataStatTable WHERE sync_status=0").contains("BETWEEN "+nativeDay+" AND "+nativeDay));
    }
    @Test public void disablingUploadsBetweenWritesPublishesBeforeTheNextWriteAndStaysLocal() throws Exception {
        var batch = new SyncBatch("a".repeat(64), 1, 2, List.of());
        var superseded = new SyncBatch("a".repeat(64), 3, 4, List.of());
        var session = new CloudWriteWindow(batch);
        var protectedBatches = new ArrayList<SyncBatch>();
        session.beforeWrite(true, null, protectedBatches::add);
        assertTrue(protectedBatches.isEmpty());
        assertThrows(IllegalStateException.class, () -> session.beforeWrite(false, null,
                b -> { throw new IllegalStateException("publication failed"); }));
        // Even if uploads are re-enabled while publication is retrying, admit this window only
        // after its protection has reached the host, including any rows an update will retire.
        session.beforeWrite(true, superseded, protectedBatches::add);
        session.beforeWrite(false, null, protectedBatches::add);
        assertEquals(List.of(batch, superseded), protectedBatches);
    }
    @Test public void optingOutWhileWaitingForRoomRollsBackBeforeFirstWrite() throws Exception {
        assertRoomOptOut(true);
    }

    @Test public void optingOutDuringRoomWriteRollsBackBeforeCommit() throws Exception {
        assertRoomOptOut(false);
    }

    private void assertRoomOptOut(boolean disableBeforeWrite) throws Exception {
        var batch = new SyncBatch("a".repeat(64), 1, 2, List.of());
        var superseded = new SyncBatch("a".repeat(64), 3, 4, List.of());
        var session = new CloudWriteWindow(batch);
        Object lock = new Object();
        var allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
        List<SyncBatch> published = new ArrayList<>();
        List<String> events = new ArrayList<>();

        session.inTransaction(allowed::get, superseded, rows -> {
            assertFalse(Thread.holdsLock(lock));
            published.add(rows);
            events.add("publish");
        }, task -> {
            synchronized (lock) {
                if (disableBeforeWrite) allowed.set(false);
                try {
                    task.run();
                    events.add("commit");
                } catch (RuntimeException abort) {
                    events.add("rollback");
                    allowed.set(true); // Turning uploads back on cannot undo the observed opt-out.
                    throw abort;
                }
            }
        }, () -> {}, () -> {
            assertTrue(Thread.holdsLock(lock));
            events.add("write");
            if (!disableBeforeWrite) allowed.set(false);
        });

        var expected = new ArrayList<String>();
        if (!disableBeforeWrite) expected.add("write");
        expected.addAll(List.of("rollback", "publish", "publish", "write", "commit"));
        assertEquals(expected, events);
        assertEquals(List.of(batch, superseded), published);
    }
    @Test public void restingHeartProtectsNativePhysicalMentalDerivedStat(){
        long at=1_800_000_000_000L;var heart=new SyncRecord(SyncRecord.HEART,at,at+1,70,0,0,1,"Pacific/Honolulu");
        var ranges=CloudPolicy.imported("owner",new SyncBatch("a".repeat(64),at,at+1,List.of(heart)));
        assertTrue(ranges.stream().anyMatch(r->r.table().equals("DBPhysicalMentalStat")));
        var day=java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        assertTrue(ranges.stream().allMatch(r->r.first()==day.getYear()*10000+day.getMonthValue()*100+day.getDayOfMonth()));
    }
    private CloudPolicy.Range day(String account,int first,int last){return new CloudPolicy.Range(account,"DBSportDataStat",1,2,first,last);}
    @After public void reset(){CloudPolicy.reset();}
    @Test public void joinsCalendarBoundariesAndOverlapButNeverGaps(){
        var result=CloudPolicy.compact(List.of(day("a",20270101,20270101),day("a",20261230,20261231),day("a",20261231,20261231),day("a",20270103,20270103),day("b",20270102,20270102)));
        assertEquals(3,result.size());assertEquals(20261230,result.get(0).first());assertEquals(20270101,result.get(0).last());
        assertEquals(1,CloudPolicy.compact(List.of(day("a",20260228,20260228),day("a",20260301,20260301))).size());
        assertEquals(2,CloudPolicy.compact(List.of(day("a",20240228,20240228),day("a",20240301,20240301))).size());
    }
    @Test public void yearsOfDailyImportsProduceOnePredicate(){
        List<CloudPolicy.Range> days=new ArrayList<>();LocalDate d=LocalDate.of(2024,1,1);
        for(int i=0;i<1500;i++){var v=d.plusDays(i);int n=v.getYear()*10000+v.getMonthValue()*100+v.getDayOfMonth();days.add(day("a",n,n));}
        CloudPolicy.replace(days);assertEquals(1,CloudPolicy.snapshot().size());
        assertEquals(1,CloudPolicy.adaptSql("SELECT * FROM DBSportDataStat WHERE sync_status=0").split(" BETWEEN ",-1).length-1);
    }
    @Test public void timeIntervalsDoNotCoverUnrelatedMilliseconds(){
        var result=CloudPolicy.compact(List.of(raw(100,200),raw(201,250),raw(190,240),raw(252,300)));
        assertEquals(2,result.size());assertEquals(100,result.get(0).from());assertEquals(250,result.get(0).until());
    }
    private CloudPolicy.Range raw(long a,long b){return new CloudPolicy.Range("a","DBHeartRate",a,b,20261201,20261201);}
    @Test public void sparseHistoryUsesBalancedExpressionTree(){
        List<CloudPolicy.Range> rows=new ArrayList<>();for(int i=0;i<4000;i++)rows.add(raw(i*3L,i*3L));CloudPolicy.replace(rows);
        String sql=CloudPolicy.adaptSql("SELECT * FROM DBHeartRate WHERE sync_status=0");int depth=0,max=0;
        for(char c:sql.toCharArray()){if(c=='(')max=Math.max(max,++depth);if(c==')')depth--;}
        assertEquals(0,depth);assertTrue(max<25);assertEquals(4000,CloudPolicy.snapshot().size());
    }
    @Test public void disabledStartupDoesNotPollOrForgetHistory(){
        assertEquals(-1,CloudPolicyStartup.retryDelay(1,false));assertEquals(-1,CloudPolicyStartup.retryDelay(5,true));
        assertFalse(CloudPolicyStartup.canLoad(false,false));assertTrue(CloudPolicyStartup.canLoad(true,false));assertTrue(CloudPolicyStartup.canLoad(false,true));
        CloudPolicy.reset();String sql="SELECT * FROM DBSportDataStat WHERE sync_status=0";assertTrue(CloudPolicy.adaptSql(sql).contains("NOT (1)"));
        CloudPolicy.replace(List.of(day("old",20261231,20261231)));assertTrue(CloudPolicy.adaptSql(sql).contains("ssoid='old'"));
        CloudPolicy.replace(List.of());assertEquals(sql,CloudPolicy.adaptSql(sql));
    }
}
