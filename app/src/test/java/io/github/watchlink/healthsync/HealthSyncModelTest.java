package io.github.watchlink.healthsync;

import org.junit.Test;
import java.io.IOException;
import java.time.*;
import java.util.*;
import static org.junit.Assert.*;

public class HealthSyncModelTest {
    @Test public void sourceWindowKeepsIndependentNapAndOnlyTheRequiredAdjacentStages() {
        long hour = 3600000, from = 20 * hour;
        SyncRecord olderNap = new SyncRecord(SyncRecord.SLEEP, hour, 2 * hour, 6, 0, 0, 0, "UTC");
        SyncRecord earlierStage = new SyncRecord(SyncRecord.SLEEP, from - hour, from + hour, 3, 0, 0, 0, "UTC");
        SyncRecord report = new SyncRecord(SyncRecord.SLEEP_WINDOW, from, from + 2 * hour, 0, 0, 0, 0, "UTC");
        SyncRecord nap = new SyncRecord(SyncRecord.SLEEP, 30 * hour, 30 * hour + 20 * 60000, 6, 0, 0, 0, "UTC");
        var window = new SleepSourceWindow(from, from + 24 * hour, from + 30 * hour, ZoneOffset.UTC);
        for (var row : List.of(olderNap, earlierStage, report, nap)) window.add(row, 1, null);
        var rows = window.records();
        assertEquals(List.of(earlierStage, report, nap), rows);
        var sessions = SleepTimeline.normalize(rows);
        assertEquals(2, sessions.size());
        assertEquals(20, sessions.get(1).sleepMinutes());
    }

    @Test public void containedSleepReportKeepsOuterNightWindowAndOsaLevelIsBounded() {
        long hour = 3600000, start = 20 * hour;
        SyncRecord main = new SyncRecord(SyncRecord.SLEEP_WINDOW, start, start + 10 * hour, 0, 0, 0, 0, "Asia/Shanghai");
        SyncRecord nested = new SyncRecord(SyncRecord.SLEEP_WINDOW, start + hour, start + 2 * hour, 0, 0, 0, 0, "Asia/Shanghai");
        SyncRecord stage = new SyncRecord(SyncRecord.SLEEP, start + hour, start + 2 * hour, 3, 0, 0, 0, "Asia/Shanghai");
        var nights = SleepTimeline.normalize(List.of(main, nested, stage));
        assertEquals(1, nights.size());
        assertEquals(start + 10 * hour, nights.get(0).end());
        long osaStart = start + 9 * hour;
        assertEquals(3, new SyncRecord(SyncRecord.OSA, osaStart, osaStart + 1, 3, 0, 0, 0, "Asia/Shanghai").value());
        assertThrows(IllegalArgumentException.class,
                () -> new SyncRecord(SyncRecord.OSA, osaStart, osaStart + 1, 4, 0, 0, 0, "Asia/Shanghai"));
    }

    private static final String SOURCE = "a".repeat(64);
    private static long at(String value) { return Instant.parse(value).toEpochMilli(); }
    private static SyncRecord stage(long start, long end, int value) {
        return new SyncRecord(SyncRecord.SLEEP, start, end, value, 0, 0, 0, "Asia/Shanghai");
    }
    @Test public void wristPreservesAbsoluteCelsiusAndRejectsUnsupportedTemperatures() throws Exception {
        assertEquals(3245,WristTemperature.centiCelsius(32.445));
        assertEquals(4200,WristTemperature.centiCelsius(42));
        assertThrows(IllegalArgumentException.class,()->WristTemperature.centiCelsius(Double.NaN));
        assertThrows(IllegalArgumentException.class,()->WristTemperature.centiCelsius(19.9));
        long until=at("2026-12-04T00:00:00Z");
        var point=new SyncRecord(SyncRecord.WRIST,until-1000,until-999,3245,0,0,0,"Asia/Shanghai");
        var batch=new SyncBatch(SOURCE,until-86400000,until,List.of(point));
        assertEquals(batch,SyncBatch.decode(batch.encode()));
        assertThrows(IllegalArgumentException.class,()->new SyncRecord(SyncRecord.WRIST,1000,1001,3245,0,0,1,"UTC"));
    }
    @Test public void scaleUnitsAndOptionalCompositionSurviveTransport() throws Exception {
        long until=at("2026-12-04T00:00:00Z");
        var scale=new ScaleRecord(SOURCE,until-20L*86400000,Map.of(2004,65.125,2001,23.45,2023,41.2,2022,22.1));
        assertEquals("65125",scale.grams());
        assertEquals(7,ScaleRecord.metric(2023)); // muscle MASS, never muscle rate.
        assertEquals(1,ScaleRecord.metric(2001));
        var batch=new SyncBatch(SOURCE,until-7L*86400000,until,List.of(),List.of(),List.of(scale));
        assertEquals(batch,SyncBatch.decode(batch.encode()));
        assertThrows(IllegalArgumentException.class,()->new ScaleRecord(SOURCE,until,Map.of(2004,Double.NaN)));
        assertThrows(IllegalArgumentException.class,()->new ScaleRecord(SOURCE,until,Map.of(2004,65.0,2001,101.0)));
        assertThrows(IllegalArgumentException.class,()->new SyncBatch(SOURCE,until-7L*86400000,until,List.of(),List.of(),Collections.nCopies(513,scale)));
        assertFalse(scale.toString().contains("65.125"));
    }
    @Test public void wirePreservesUnitsAndRejectsTruncationOrTrailingData() throws Exception {
        long start = at("2026-12-01T00:00:00Z");
        SyncRecord r = new SyncRecord(SyncRecord.ACTIVITY, start, start+86400000, 9999, 6500, 123456, 0, "Asia/Shanghai");
        SyncBatch batch = new SyncBatch(SOURCE, start, start+86400000, List.of(r));
        byte[] bytes = batch.encode();
        assertEquals(batch, SyncBatch.decode(bytes));
        assertThrows(IOException.class, () -> SyncBatch.decode(Arrays.copyOf(bytes, bytes.length-1)));
        assertThrows(IOException.class, () -> SyncBatch.decode(Arrays.copyOf(bytes, bytes.length+1)));
    }
    @Test public void crossMidnightSleepKeepsGapsUncountedAndNapsUnstaged() {
        long start = at("2026-12-01T15:00:00Z");
        var nights = SleepTimeline.normalize(List.of(stage(start,start+3600000,3),
                stage(start+3900000,start+7200000,4), stage(start+15*3600000,start+16*3600000,6)));
        assertEquals(2,nights.size());
        assertEquals(LocalDate.of(2026,12,2),nights.get(0).date());
        assertEquals(115,nights.get(0).sleepMinutes());
        assertEquals(0,nights.get(1).lightMs());
        assertEquals(60,nights.get(1).sleepMinutes());
    }
    @Test public void overlapsFailInsteadOfDoubleCounting() {
        long t = at("2026-12-01T15:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> SleepTimeline.normalize(List.of(stage(t,t+120000,3),stage(t+60000,t+180000,4))));
        assertEquals(1,SleepTimeline.normalize(List.of(stage(t,t+60000,3),stage(t,t+60000,3))).size());
    }
    @Test public void dstUsesElapsedTimeAndLocalSleepDay() {
        long start = at("2026-11-01T05:30:00Z"), end = at("2026-11-01T07:30:00Z");
        var r = new SyncRecord(SyncRecord.SLEEP,start,end,3,0,0,0,"America/New_York");
        assertEquals(120,SleepTimeline.normalize(List.of(r)).get(0).sleepMinutes());
        assertEquals(LocalDate.of(2026,11,1),SleepTimeline.day(start,ZoneId.of(r.zone())));
    }
    @Test public void impossibleValuesAndForeignWindowAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new SyncRecord(SyncRecord.OXYGEN,1000,2000,101,0,0,10,"UTC"));
        assertThrows(IllegalArgumentException.class, () -> new SyncBatch(SOURCE,1500,3000,List.of(stage(1000,2000,3))));
    }
    @Test public void transportRejectsReplayGapsAndOversizeBeforeAcceptingBytes() throws Exception {
        ChunkAccumulator chunks=new ChunkAccumulator();
        assertThrows(IOException.class,()->chunks.append(1,new byte[]{1}));
        assertThrows(IOException.class,()->chunks.append(0,new byte[ChunkAccumulator.CHUNK_SIZE+1]));
        chunks.append(0,new byte[]{1,2});
        assertThrows(IOException.class,()->chunks.append(0,new byte[]{3}));
        assertThrows(IOException.class,()->chunks.finish(2));
        chunks.append(1,new byte[]{3});
        assertArrayEquals(new byte[]{1,2,3},chunks.finish(2));
        assertThrows(IOException.class,()->chunks.finish(2));
        assertThrows(IOException.class,()->chunks.append(2,new byte[]{4}));
    }
    @Test public void vendorMappingsMatchNativeStatisticsDefinitions() {
        // Huawei HiCoreSleepStat: 44102 deep <- 22103; 44103 light <- 22101;
        // 44101 REM <- 22102; 44104 awake <- 22104. OHealth SleepStat: 2/4/3/5.
        assertEquals(2,SleepStages.toOHealth(SleepStages.fromHuawei(22103)));
        assertEquals(4,SleepStages.toOHealth(SleepStages.fromHuawei(22101)));
        assertEquals(3,SleepStages.toOHealth(SleepStages.fromHuawei(22102)));
        assertEquals(5,SleepStages.toOHealth(SleepStages.fromHuawei(22104)));
        assertEquals(0,SleepStages.toPiece(SleepStages.fromHuawei(22104)));
        assertEquals(2,SleepStages.toPiece(SleepStages.fromHuawei(22103)));
        assertThrows(IllegalArgumentException.class,()->SleepStages.toOHealth(SleepStages.fromHuawei(22105)));
    }
    @Test public void nativeSleepWindowsOverrideGapHeuristicsAndTrimOutsideStages() {
        long t=at("2026-12-01T15:00:00Z");
        var window=new SyncRecord(SyncRecord.SLEEP_WINDOW,t,t+7200000,0,0,0,0,"Asia/Shanghai");
        var nights=SleepTimeline.normalize(List.of(window,stage(t-60000,t+60000,3),stage(t+3600000,t+7260000,4)));
        assertEquals(1,nights.size()); assertEquals(t,nights.get(0).start()); assertEquals(t+7200000,nights.get(0).end());
        assertEquals(61,nights.get(0).sleepMinutes());
    }
    @Test public void independentNapsSurviveMainSleepWindowsWithoutInventingStages() {
        long t=at("2026-12-01T15:00:00Z");
        var window=new SyncRecord(SyncRecord.SLEEP_WINDOW,t,t+3600000,0,0,0,0,"Asia/Shanghai");
        var nights=SleepTimeline.normalize(List.of(window,stage(t,t+3600000,3),stage(t+14*3600000,t+14*3600000+1200000,6)));
        assertEquals(2,nights.size()); assertEquals(20,nights.get(1).sleepMinutes());
        assertEquals(0,nights.get(1).lightMs()); assertEquals(1200000,nights.get(1).unstagedMs());
    }
    @Test public void workoutsHaveSeparateBoundedHistoryAndPreserveSourceUnits() throws Exception {
        long until=at("2026-12-04T00:00:00Z"),start=until-30L*86400000;
        var walk=new WorkoutRecord(start,start+3600000,257,3500000,4000,250000,5500,120,875,750,"Asia/Shanghai");
        var batch=new SyncBatch(SOURCE,until-7L*86400000,until,List.of(),List.of(walk));
        assertEquals(batch,SyncBatch.decode(batch.encode()));
        assertEquals(1,WorkoutRecord.mode(257)); assertEquals(211,WorkoutRecord.mode(140));
        assertEquals(35,WorkoutRecord.mode(999));
        assertThrows(IllegalArgumentException.class,()->WorkoutRecord.mode(-1));
        assertThrows(IllegalArgumentException.class,()->new SyncBatch(SOURCE,until-7L*86400000,until,List.of(),Collections.nCopies(129,walk)));
        assertThrows(IllegalArgumentException.class,()->new WorkoutRecord(start,start+1000,257,1000000,1,1,1,1,1,1,"UTC"));
    }
    @Test public void hrvUsesTargetCalendarWithoutShiftingInstantsAndRejectsConflicts() {
        long t=at("2026-12-01T00:00:00Z");
        var a=new SyncRecord(SyncRecord.HRV,t,t+1,30,0,0,0,"Asia/Shanghai");
        var b=new SyncRecord(SyncRecord.HRV,t+1000,t+1001,61,0,0,0,"Asia/Shanghai");
        var day=HrvStats.summarize(List.of(a,a,b),ZoneId.of("Asia/Shanghai")).get(0);
        assertEquals(46,day.average()); assertEquals(30,day.minimum()); assertEquals(61,day.maximum()); assertEquals(2,day.count());
        long boundary=at("2026-12-01T23:30:00Z");
        var point=new SyncRecord(SyncRecord.HRV,boundary,boundary+1,30,0,0,0,"UTC");
        assertEquals(20261202,HrvStats.summarize(List.of(point),ZoneId.of("Asia/Shanghai")).get(0).date());
        assertEquals(20261201,HrvStats.summarize(List.of(point),ZoneId.of("UTC")).get(0).date());
        var conflict=new SyncRecord(SyncRecord.HRV,t,t+1,40,0,0,0,"Asia/Shanghai");
        assertThrows(IllegalArgumentException.class,()->HrvStats.summarize(List.of(a,conflict),ZoneId.of("Asia/Shanghai")));
        String query=HrvQuery.includeImports(HrvQuery.FILTER);
        assertTrue(query.startsWith("ssoid = ? and (stress_state > 0 or"));
        assertEquals(3,query.chars().filter(c->c=='?').count());
        assertThrows(IllegalArgumentException.class,()->HrvQuery.includeImports("stress_state > 0"));
    }
}
