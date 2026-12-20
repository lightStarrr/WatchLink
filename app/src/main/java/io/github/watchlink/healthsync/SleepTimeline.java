package io.github.watchlink.healthsync;

import java.time.*;
import java.util.*;

/** Source stages remain authoritative. Gaps and unstaged naps never become invented light sleep. */
public final class SleepTimeline {
    public record Night(LocalDate date, String zone, long start, long end, List<SyncRecord> stages,
                        long deepMs, long lightMs, long remMs, long awakeMs, long unstagedMs) {
        public long sleepMinutes() { return (deepMs + lightMs + remMs + unstagedMs) / 60000; }
        public int dateKey() { return date.getYear()*10000 + date.getMonthValue()*100 + date.getDayOfMonth(); }
        @Override public String toString() { return "Night(stages=" + stages.size() + ")"; }
    }
    public static LocalDate day(long millis, ZoneId zone) {
        ZonedDateTime time = Instant.ofEpochMilli(millis).atZone(zone);
        return time.getHour() >= 20 ? time.toLocalDate().plusDays(1) : time.toLocalDate();
    }
    static long dayStart(LocalDate sleepDay, ZoneId zone) {
        return sleepDay.minusDays(1).atTime(20, 0).atZone(zone).toInstant().toEpochMilli();
    }

    /** Choose the session before looking at any measurements. A missing measurement
     * on the main session must not promote a nap to the nightly trend. */
    static Map<Integer,Night> mainByDay(List<Night> nights) {
        Map<Integer,Night> result = new TreeMap<>();
        for (Night n : nights) {
            if (n.unstagedMs() != 0 || n.sleepMinutes() == 0) continue;
            result.merge(n.dateKey(), n, (first, next) ->
                    first.sleepMinutes() >= next.sleepMinutes() ? first : next);
        }
        return result;
    }

    public static long minuteOffset(long millis, ZoneId zone) {
        ZonedDateTime time = Instant.ofEpochMilli(millis).atZone(zone);
        return (time.getHour() < 20 ? time.getHour()+24 : time.getHour()) * 60L + time.getMinute();
    }
    public static List<Night> normalize(List<SyncRecord> records) {
        List<SyncRecord> stages = records.stream().filter(r -> r.kind() == SyncRecord.SLEEP)
                .distinct().sorted(Comparator.comparingLong(SyncRecord::start).thenComparingLong(SyncRecord::end)).collect(java.util.stream.Collectors.toList());
        List<SyncRecord> windows = records.stream().filter(r -> r.kind()==SyncRecord.SLEEP_WINDOW)
                .distinct().sorted(Comparator.comparingLong(SyncRecord::start)
                        .thenComparing(Comparator.comparingLong(SyncRecord::end).reversed()))
                .collect(java.util.stream.Collectors.toList());
        if(!windows.isEmpty()) {
            // Huawei can keep a shorter report inside the main night window. It adds no
            // independent sleep time and must not be mistaken for an overlapping session.
            List<SyncRecord> outer=new ArrayList<>(); long coveredEnd=Long.MIN_VALUE;
            for(SyncRecord w:windows){ if(w.end()<=coveredEnd) continue; outer.add(w); coveredEnd=w.end(); }
            windows=outer;
            List<Night> nights=new ArrayList<>(); long previousEnd=0;
            for(SyncRecord window:windows) {
                if(window.start()<previousEnd) throw new IllegalArgumentException("OVERLAPPING_SLEEP_WINDOWS");
                previousEnd=window.end(); List<SyncRecord> bounded=new ArrayList<>(); long stageEnd=0;
                for(SyncRecord stage:stages) {
                    long start=Math.max(window.start(),stage.start()),end=Math.min(window.end(),stage.end());
                    if(start>=end) continue;
                    if(start<stageEnd) throw new IllegalArgumentException("OVERLAPPING_SLEEP_STAGES");
                    if(!ZoneId.of(stage.zone()).getRules().equals(ZoneId.of(window.zone()).getRules()))
                        throw new IllegalArgumentException("SLEEP_TIMEZONE_CONFLICT");
                    bounded.add(new SyncRecord(SyncRecord.SLEEP,start,end,stage.value(),0,0,0,window.zone())); stageEnd=end;
                }
                if(bounded.isEmpty()) continue;
                Night n=summarize(bounded);
                nights.add(new Night(day(window.start(),ZoneId.of(window.zone())),window.zone(),window.start(),window.end(),
                        n.stages(),n.deepMs(),n.lightMs(),n.remMs(),n.awakeMs(),n.unstagedMs()));
            }
            // Short unstaged naps are independent records and may have no 700013 sleep report.
            List<SyncRecord> naps=new ArrayList<>();
            for(SyncRecord stage:stages) if(stage.value()==6) {
                long start=stage.start();
                for(SyncRecord window:windows) {
                    if(window.end()<=start || window.start()>=stage.end()) continue;
                    if(start<window.start()) naps.add(new SyncRecord(SyncRecord.SLEEP,start,window.start(),6,0,0,0,stage.zone()));
                    start=Math.max(start,window.end());
                }
                if(start<stage.end()) naps.add(new SyncRecord(SyncRecord.SLEEP,start,stage.end(),6,0,0,0,stage.zone()));
            }
            nights.addAll(normalize(naps));
            nights.sort(Comparator.comparingLong(Night::start));
            return List.copyOf(nights);
        }
        List<Night> result = new ArrayList<>();
        List<SyncRecord> session = new ArrayList<>();
        SyncRecord previous = null;
        for (SyncRecord r : stages) {
            if (previous != null && r.start() < previous.end())
                throw new IllegalArgumentException("OVERLAPPING_SLEEP_STAGES");
            if (previous != null && (r.start() - previous.end() > 30L*60000 || !r.zone().equals(previous.zone())
                    || !day(r.start(), ZoneId.of(r.zone())).equals(day(previous.start(), ZoneId.of(previous.zone()))))) {
                result.add(summarize(session)); session = new ArrayList<>();
            }
            session.add(r); previous = r;
        }
        if (!session.isEmpty()) result.add(summarize(session));
        return List.copyOf(result);
    }
    private static Night summarize(List<SyncRecord> stages) {
        long[] durations = new long[7];
        for (SyncRecord stage : stages) durations[(int)stage.value()] += stage.end()-stage.start();
        SyncRecord first = stages.get(0), last = stages.get(stages.size()-1);
        if (last.end()-first.start() > 24L*3600000) throw new IllegalArgumentException("SLEEP_SESSION_TOO_LONG");
        return new Night(day(first.start(), ZoneId.of(first.zone())), first.zone(), first.start(), last.end(),
                List.copyOf(stages), durations[3], durations[4], durations[5], durations[2], durations[6]);
    }
    private SleepTimeline() {}
}
