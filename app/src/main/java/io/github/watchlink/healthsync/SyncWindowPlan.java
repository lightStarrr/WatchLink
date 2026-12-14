package io.github.watchlink.healthsync;

import java.time.*;
import java.util.*;

/** Bounded domains/days: a busy week is never a single Binder transaction or native write batch. */
public final class SyncWindowPlan {
    public record Window(int mask,long from,long until,String key) {
        public List<Window> split() {
            // A sleep day is one native row, even on a 25-hour DST day.
            if ((mask & (1 << SyncRecord.SLEEP)) != 0) return List.of();
            long minimum=(mask&(1<<SyncRecord.ACTIVITY))!=0?86400000L:60000L;
            if(until-from<=minimum)return List.of();long middle=from+(until-from)/2;
            return List.of(new Window(mask,from,middle,key+":L"),new Window(mask,middle,until,key+":R"));
        }
    }
    // A paused cycle contains dates, domain masks and split paths only. Preserve the original
    // bounds (including today's moving end) so a resumed child has the same checkpoint key.
    public static String saveRemaining(Collection<Window> windows) {
        StringJoiner rows = new StringJoiner("\n");
        for (Window w : windows) rows.add(w.mask() + " " + w.from() + " " + w.until() + " " + w.key());
        return rows.toString();
    }

    public static List<Window> loadRemaining(String saved, long now) {
        if (saved == null || saved.isEmpty()) return List.of();
        List<Window> remaining = new ArrayList<>();
        try {
            for (String row : saved.split("\n")) {
                String[] parts = row.split(" ", 4);
                if (parts.length != 4 || parts[3].isEmpty()) return List.of();
                var window = new Window(Integer.parseInt(parts[0]), Long.parseLong(parts[1]),
                        Long.parseLong(parts[2]), parts[3]);
                if (window.mask() <= 0 || window.from() <= 0 || window.until() <= window.from()
                        || window.until() > now) return List.of();
                // Before the 20:00 boundary fix recent sleep keys started with the numeric mask.
                // Replan those pending slices, including split children, using their new bounds.
                if (window.mask() == ((1 << SyncRecord.SLEEP) | (1 << SyncRecord.BREATH))
                        && window.key().startsWith(window.mask() + ":")) return List.of();
                remaining.add(window);
            }
        } catch (NumberFormatException invalid) {
            return List.of();
        }
        return remaining;
    }

    public static List<Window> create(int mask,long now,ZoneId zone) {
        LocalDate today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();List<Window> result=new ArrayList<>();
        for(int kind:new int[]{SyncRecord.ACTIVITY,SyncRecord.HEART,SyncRecord.OXYGEN,SyncRecord.STRESS,SyncRecord.HRV})if((mask&(1<<kind))!=0)
            for(int ago=7;ago>=0;ago--)add(result,1<<kind,today.minusDays(ago),today.minusDays(ago).plusDays(1),now,zone);
        if ((mask & (1 << SyncRecord.SLEEP)) != 0) {
            int sleep = (1 << SyncRecord.SLEEP) | (1 << SyncRecord.BREATH);
            // Separate checkpoints also isolate an ambiguous revision to its owning day.
            for (LocalDate d = today.minusDays(7); ; d = d.plusDays(1)) {
                long from = SleepTimeline.dayStart(d, zone);
                if (from >= now) break;
                long until = Math.min(now, SleepTimeline.dayStart(d.plusDays(1), zone));
                if (until > from) result.add(new Window(sleep, from, until, "sleep-start-v2:" + d));
            }
        }
        if((mask&(1<<SyncRecord.WRIST))!=0)add(result,1<<SyncRecord.WRIST,today.minusDays(365),today.plusDays(1),now,zone);
        for(int bit:new int[]{HealthSyncConfig.WORKOUT_BIT,HealthSyncConfig.SCALE_BIT,HealthSyncConfig.ECG_BIT})if((mask&(1<<bit))!=0)
            for(int ago=90;ago>=0;ago-=7)add(result,1<<bit,today.minusDays(ago),today.minusDays(ago).plusDays(7),now,zone);
        return List.copyOf(result);
    }
    private static void add(List<Window> out,int mask,LocalDate start,LocalDate end,long now,ZoneId zone){long from=start.atStartOfDay(zone).toInstant().toEpochMilli(),until=Math.min(now,end.atStartOfDay(zone).toInstant().toEpochMilli());if(until>from)out.add(new Window(mask,from,until,mask+":"+start+":"+end));}
    private SyncWindowPlan(){}
}
