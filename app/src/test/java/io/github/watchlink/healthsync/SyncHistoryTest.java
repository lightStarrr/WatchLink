package io.github.watchlink.healthsync;
import org.junit.Test;
import java.time.*;
import java.util.*;
import static org.junit.Assert.*;
public class SyncHistoryTest {
    private static long time(String text){return Instant.parse(text).toEpochMilli();}
    private static SyncHistory history(String start){return new SyncHistory("a".repeat(64),time(start));}
    @Test public void resumesEveryDaySinceOctoberWithoutGapsOrRecentDuplication(){
        var history=history("2026-10-01T02:00:00Z");long now=time("2026-12-06T12:00:00Z");
        Set<String> done=new HashSet<>();List<SyncWindowPlan.Window> all=new ArrayList<>();
        for(int i=0;i<100;i++){
            var page=history.pending(1<<SyncRecord.HEART,now,ZoneOffset.UTC,w->done.contains(w.key()));
            assertTrue(page.size()<=SyncHistory.PAGE_SIZE);if(page.isEmpty())break;
            for(var w:page){assertTrue(done.add(w.key()));all.add(w);}
        }
        all.sort(Comparator.comparingLong(SyncWindowPlan.Window::from));
        assertEquals(time("2026-10-01T00:00:00Z"),all.get(0).from());
        assertEquals(time("2026-11-29T00:00:00Z"),all.get(all.size()-1).until());
        for(int i=1;i<all.size();i++)assertEquals(all.get(i-1).until(),all.get(i).from());
        assertTrue(history.pending(1<<SyncRecord.HEART,now,ZoneOffset.UTC,w->done.contains(w.key())).isEmpty());
    }
    @Test public void disabledMetricsAreNotScheduledAndFailureRemainsRetryable(){
        var h=history("2026-10-01T00:00:00Z");long now=time("2026-12-06T12:00:00Z");
        assertTrue(h.pending(0,now,ZoneOffset.UTC,w->false).isEmpty());
        var a=h.pending(1<<SyncRecord.SLEEP,now,ZoneOffset.UTC,w->false);
        assertEquals((1<<SyncRecord.SLEEP)|(1<<SyncRecord.BREATH),a.get(0).mask());
        String failed=a.get(0).key();var b=h.pending(1<<SyncRecord.SLEEP,now,ZoneOffset.UTC,w->!w.key().equals(failed));
        assertEquals(1,b.size());assertEquals(failed,b.get(0).key());
        assertEquals(time("2026-11-27T20:00:00Z"),b.get(0).from());
        assertEquals(time("2026-11-28T20:00:00Z"),b.get(0).until());
    }
    @Test public void calendarDaysSurviveYearBoundaryAndDst(){
        var h=history("2026-10-30T00:00:00Z");long now=time("2027-01-15T12:00:00Z");
        var p=h.pending(1<<SyncRecord.HEART,time("2026-11-15T12:00:00Z"),ZoneId.of("America/New_York"),w->false);
        assertTrue(p.stream().anyMatch(w->w.until()-w.from()==25*3600000L));
        var y=history("2026-12-31T12:00:00Z").pending(1<<SyncRecord.ACTIVITY,now,ZoneOffset.UTC,w->false);
        assertEquals(y.get(1).until(),y.get(0).from());assertTrue(y.stream().anyMatch(w->w.key().contains("2026-12-31:2027-01-01")));
    }
    @Test public void recentSleepStartsAtTheExactEndOfHistoricalSleep() {
        var history = history("2026-01-01T01:00:00Z");
        int mask = 1 << SyncRecord.SLEEP;
        for (String date : List.of("2026-12-09T12:00:00Z", "2026-11-08T12:00:00Z")) {
            long now = time(date);
            for (ZoneId zone : List.of(ZoneOffset.UTC, ZoneId.of("America/New_York"), ZoneId.of("Asia/Shanghai"))) {
                var recent = SyncWindowPlan.create(mask, now, zone);
                var lastHistory = history.pending(mask, now, zone, w -> false).get(0);
                long edge = lastHistory.until();
                for (var slice : recent) {
                    assertEquals(edge, slice.from());
                    assertEquals(20, Instant.ofEpochMilli(slice.from()).atZone(zone).getHour());
                    assertTrue(slice.split().isEmpty());
                    edge = slice.until();
                }
                assertEquals(now, edge);
            }
        }
    }
    @Test public void sparseOldDomainDoesNotDelayRecentSleep(){
        var h=new SyncHistory("a".repeat(64),Map.of(SyncRecord.SLEEP,time("2026-10-01T00:00:00Z"),HealthSyncConfig.SCALE_BIT,time("2020-01-01T00:00:00Z")));
        var page=h.pending((1<<SyncRecord.SLEEP)|(1<<HealthSyncConfig.SCALE_BIT),time("2026-12-06T12:00:00Z"),ZoneOffset.UTC,w->false);
        assertEquals(SyncHistory.PAGE_SIZE,page.size());assertTrue(page.stream().allMatch(w->(w.mask()&(1<<SyncRecord.SLEEP))!=0));
        var scale=h.pending(1<<HealthSyncConfig.SCALE_BIT,time("2026-12-06T12:00:00Z"),ZoneOffset.UTC,w->false);
        assertEquals(7*86400000L,scale.get(0).until()-scale.get(0).from());
    }
    @Test public void sparseCheckpointsRemainStableOnTheNextDay(){
        var h=history("2020-01-01T00:00:00Z");
        var a=h.pending(1<<HealthSyncConfig.SCALE_BIT,time("2026-12-06T12:00:00Z"),ZoneOffset.UTC,w->false);
        var b=h.pending(1<<HealthSyncConfig.SCALE_BIT,time("2026-12-07T12:00:00Z"),ZoneOffset.UTC,w->false);
        var keys=b.stream().map(SyncWindowPlan.Window::key).toList();
        for(var w:a.subList(0,a.size()-1))assertTrue(keys.contains(w.key()));
    }
    @Test public void emptySourceAndStaleOrFutureCheckpoints(){
        long now=time("2026-12-06T12:00:00Z");
        assertTrue(new SyncHistory("a".repeat(64),0).pending(-1,now,ZoneOffset.UTC,w->false).isEmpty());
        assertFalse(SyncHistory.fresh(0,now));assertFalse(SyncHistory.fresh(now+1,now));
        assertFalse(SyncHistory.fresh(now-SyncHistory.RECHECK_MS,now));assertTrue(SyncHistory.fresh(now-1,now));
    }
}
