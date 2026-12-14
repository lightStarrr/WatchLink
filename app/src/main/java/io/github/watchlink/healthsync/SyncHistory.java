package io.github.watchlink.healthsync;

import java.time.*;
import java.util.*;
import java.util.function.Predicate;

/** Source-owned history, checkpointed separately from the frequently refreshed recent windows. */
public record SyncHistory(String source, Map<Integer,Long> bounds) {
    public static final int PAGE_SIZE = 24;
    public static final long RECHECK_MS = 7L * 86400000;
    public static final List<Integer> BITS=List.of(SyncRecord.SLEEP,SyncRecord.ACTIVITY,SyncRecord.HEART,
            SyncRecord.OXYGEN,SyncRecord.STRESS,SyncRecord.HRV,SyncRecord.WRIST,
            HealthSyncConfig.WORKOUT_BIT,HealthSyncConfig.SCALE_BIT,HealthSyncConfig.ECG_BIT);
    public SyncHistory {
        if(source==null||!source.matches("[0-9a-f]{64}")||bounds==null||!BITS.containsAll(bounds.keySet())
                ||bounds.values().stream().anyMatch(v->v==null||v<0))throw new IllegalArgumentException("INVALID_HISTORY_BOUNDS");
        bounds=Map.copyOf(bounds);
    }
    public SyncHistory(String source,long earliest){this(source,uniform(earliest));}
    private static Map<Integer,Long> uniform(long earliest){Map<Integer,Long> out=new HashMap<>();for(int bit:BITS)out.put(bit,earliest);return out;}
    public List<SyncWindowPlan.Window> pending(int mask,long now,ZoneId zone,Predicate<SyncWindowPlan.Window> verified) {
        LocalDate today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        List<SyncWindowPlan.Window> candidates=new ArrayList<>();
        for(int bit:BITS) {
            long earliest=bounds.getOrDefault(bit,0L);
            if((mask&(1<<bit))==0||earliest==0||earliest>=now)continue;
            LocalDate first=Instant.ofEpochMilli(earliest).atZone(zone).toLocalDate();
            // A watch can report a different civil date than the phone after travel.
            if (bit == SyncRecord.SLEEP) first = first.minusDays(2);
            boolean sparse=bit==SyncRecord.WRIST||bit==HealthSyncConfig.WORKOUT_BIT||bit==HealthSyncConfig.SCALE_BIT||bit==HealthSyncConfig.ECG_BIT;
            int recent=bit==SyncRecord.WRIST?365:sparse?90:7;
            LocalDate end=today.minusDays(recent);int count=0;
            while(end.isAfter(first)&&count<PAGE_SIZE) {
                // Calendar-anchored weeks keep completed sparse windows stable as today advances.
                LocalDate start=sparse?end.minusDays(1).with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)):end.minusDays(1);
                if(start.isBefore(first))start=first;
                int domain=1<<bit;if(bit==SyncRecord.SLEEP)domain|=1<<SyncRecord.BREATH;
                // Sleep's native day is previous 20:00 to current 20:00.
                long from=bit==SyncRecord.SLEEP?SleepTimeline.dayStart(start,zone):start.atStartOfDay(zone).toInstant().toEpochMilli();
                long until=bit==SyncRecord.SLEEP?SleepTimeline.dayStart(end,zone):end.atStartOfDay(zone).toInstant().toEpochMilli();
                String key = bit == SyncRecord.SLEEP ? "history:sleep-start-v2:" + start
                        : "history:"+domain+":"+start+":"+end;
                var w=new SyncWindowPlan.Window(domain,from,until,key);
                if(!verified.test(w)){candidates.add(w);count++;}
                end=start;
            }
        }
        // Recent history first; an older scale/profile must not delay October sleep and heart data.
        candidates.sort(Comparator.comparingLong(SyncWindowPlan.Window::until).reversed()
                .thenComparingInt(w->w.mask()==((1<<SyncRecord.SLEEP)|(1<<SyncRecord.BREATH))?0:w.mask()));
        return List.copyOf(candidates.subList(0,Math.min(PAGE_SIZE,candidates.size())));
    }
    public static boolean fresh(long checked, long now) { return checked > 0 && checked <= now && now - checked < RECHECK_MS; }
}
