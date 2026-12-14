package io.github.watchlink.healthsync;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class SleepSourceWindowTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MASK = (1 << SyncRecord.SLEEP) | (1 << SyncRecord.BREATH);
    private static final String SOURCE = "a".repeat(64);

    private static long at(String value) {
        return LocalDateTime.parse(value).atZone(ZONE).toInstant().toEpochMilli();
    }
    private static SyncRecord row(String start, int minutes, int value) {
        long t = at(start);
        return new SyncRecord(value == 0 ? SyncRecord.SLEEP_WINDOW : SyncRecord.SLEEP,
                t, t + minutes * 60000L, value, 0, 0, 0, ZONE.getId());
    }
    private static SleepSourceWindow read(SyncWindowPlan.Window w, long now, List<SyncRecord> rows) {
        var window = new SleepSourceWindow(w.from(), w.until(), now, ZONE);
        for (var row : rows) if (row.start() >= window.readFrom && row.end() <= window.readUntil)
            window.add(row, 1, null);
        return window;
    }

    @Test public void lateNapAndMainAreOneSnapshotOnBothSidesOfTheHistoryBoundary() {
        var data = List.of(row("2026-12-05T23:00", 420, 0), row("2026-12-05T23:00", 420, 3),
                row("2026-12-06T19:50", 20, 6));
        var history = new SyncHistory(SOURCE, Map.of(SyncRecord.SLEEP, data.get(0).start()));
        for (String day : List.of("13", "14", "15")) {
            long now = at("2026-12-" + day + "T12:00");
            var windows = new ArrayList<>(SyncWindowPlan.create(MASK, now, ZONE));
            // A previously verified end-based checkpoint must not suppress the repair.
            windows.addAll(history.pending(MASK, now, ZONE, w -> w.key().startsWith("history:96:")));
            for (int order = 0; order < 2; order++) {
                Map<Integer, Long> totals = new HashMap<>();
                for (var w : windows) {
                    var nights = SleepTimeline.normalize(read(w, now, data).records());
                    if (nights.isEmpty()) continue;
                    assertEquals(420, SleepTimeline.mainByDay(nights).get(20261206).sleepMinutes());
                    assertNull(totals.put(20261206, nights.stream().mapToLong(SleepTimeline.Night::sleepMinutes).sum()));
                }
                assertEquals(Map.of(20261206, 440L), totals);
                Collections.reverse(windows);
            }
        }
    }

    @Test public void stageInCrossingReportDoesNotReappearAsAnotherDaysSession() {
        long now = at("2026-12-14T22:00");
        var windows = SyncWindowPlan.create(MASK, now, ZONE);
        var data = List.of(row("2026-12-14T19:50", 20, 0), row("2026-12-14T19:50", 10, 3),
                row("2026-12-14T20:00", 10, 4));
        var sessions = windows.stream().flatMap(w -> SleepTimeline.normalize(read(w, now, data).records()).stream()).toList();
        assertEquals(1, sessions.size());
        assertEquals(20261214, sessions.get(0).dateKey());
        assertEquals(20, sessions.get(0).sleepMinutes());
    }

    @Test public void anUnstagedIntervalIsClippedAtAnAdjacentReportWithoutLosingItsOtherHalf() {
        long now = at("2026-12-14T22:00");
        var windows = SyncWindowPlan.create(MASK, now, ZONE);
        var data = List.of(row("2026-12-14T19:50", 20, 6), row("2026-12-14T20:00", 10, 0));
        var days = new HashMap<Integer, Long>();
        for (var w : windows) {
            var nights = SleepTimeline.normalize(read(w, now, data).records());
            for (var n : nights) {
                assertEquals(SleepTimeline.day(w.from(), ZONE), n.date());
                assertNull(days.put(n.dateKey(), n.sleepMinutes()));
            }
        }
        assertEquals(Map.of(20261214, 10L, 20261215, 10L), days);
    }

    @Test public void newestRevisionWinsRegardlessOfOrderingAndUnresolvedConflictsStayOnOneDay() {
        long now = at("2026-12-14T12:00");
        var days = SyncWindowPlan.create(MASK, now, ZONE);
        var earlier = row("2026-12-13T03:00", 120, 3);
        var later = row("2026-12-13T03:00", 120, 4);
        var report = row("2026-12-13T03:00", 120, 0);
        var other = row("2026-12-14T03:00", 120, 5);
        for (var w : days.subList(days.size() - 2, days.size())) {
            var source = read(w, now, List.of(earlier, later, other, report));
            if (w == days.get(days.size() - 1)) {
                assertEquals(List.of(other), source.records());
                continue;
            }
            assertThrows(IllegalArgumentException.class, source::records);
            source.add(later, 3, null);
            source.add(earlier, 2, null);
            source.add(report, 2, "revised");
            assertEquals("revised", source.metadata(report));
            var nights = SleepTimeline.normalize(source.records());
            assertEquals(1, nights.size());
            assertEquals(120L * 60000, nights.get(0).lightMs());
            source.add(row("2026-12-13T04:00", 30, 3), 4, null);
            assertThrows(IllegalArgumentException.class, () -> SleepTimeline.normalize(source.records()));
        }
    }

    @Test public void measurementsFromLongerNapNeverReplaceMissingMainSessionMeasurements() {
        var nap = row("2026-12-06T14:00", 60, 6);
        var main = row("2026-12-06T04:00", 45, 3);
        var points = List.of(new SyncRecord(SyncRecord.HEART, nap.start(), nap.start()+1, 64, 0, 0, 0, nap.zone()),
                new SyncRecord(SyncRecord.HRV, nap.start(), nap.start()+1, 52, 0, 0, 0, nap.zone()));
        assertTrue(SleepTimeline.mainByDay(SleepTimeline.normalize(List.of(nap))).isEmpty());
        var records = List.of(main, nap);
        var vitals = SleepVitals.summarize(records, points, List.of());
        assertEquals(2, vitals.size());
        var selected = SleepTimeline.mainByDay(SleepTimeline.normalize(records)).get(20261206);
        assertEquals(main.start(), selected.start());
        assertFalse(vitals.stream().anyMatch(r -> r.end() == selected.end()));
    }
}
