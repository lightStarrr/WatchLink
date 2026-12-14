package io.github.watchlink.healthsync;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Input is already scoped to one Huawei user and one physical watch. Adjacent reports
 * are context only: a stage in a neighboring report is not an independent session. */
final class SleepSourceWindow {
    private static final long DAY_MS = 86_400_000L;
    private final LocalDate first, last;
    private final Map<Interval, Revision> rows = new HashMap<>();
    final long readFrom, readUntil;

    SleepSourceWindow(long from, long until, long now, ZoneId phone) {
        first = SleepTimeline.day(from, phone);
        last = SleepTimeline.day(until - 1, phone);
        // Source and phone calendar offsets can differ by over a day. Read neighboring
        // intervals plus the tail of a full-day report, but never read future samples.
        readFrom = Math.max(1, from - 3 * DAY_MS);
        readUntil = Math.min(now, until + 3 * DAY_MS);
    }

    private record Interval(int kind, long start, long end) {
        Interval(SyncRecord row) { this(row.kind(), row.start(), row.end()); }
    }

    private static final class Revision {
        final SyncRecord row;
        final long modified;
        final String metadata;
        boolean conflict;

        Revision(SyncRecord row, long modified, String metadata) {
            this.row = row;
            this.modified = modified;
            this.metadata = metadata;
        }

        SyncRecord checked() {
            if (conflict) throw new IllegalArgumentException("SLEEP_REVISION_CONFLICT");
            return row;
        }
    }

    void add(SyncRecord row, long modified, String metadata) {
        var key = new Interval(row);
        var previous = rows.get(key);
        if (previous == null || modified > previous.modified) {
            rows.put(key, new Revision(row, modified, metadata));
        } else if (modified == previous.modified && (!previous.row.equals(row)
                || !Objects.equals(metadata, previous.metadata))) {
            previous.conflict = true;
        }
        if (rows.size() > SyncBatch.MAX_RECORDS) throw new IllegalStateException("SOURCE_WINDOW_TOO_LARGE");
    }

    String metadata(SyncRecord report) { return rows.get(new Interval(report)).metadata; }

    private boolean owns(SyncRecord row) {
        return owns(row.start(), row.zone());
    }

    private boolean owns(long start, String zone) {
        LocalDate day = SleepTimeline.day(start, ZoneId.of(zone));
        return !day.isBefore(first) && !day.isAfter(last);
    }

    private static boolean overlaps(SyncRecord row, SyncRecord report) {
        return row.start() < report.end() && row.end() > report.start();
    }

    // A nap may partly intersect a report across 20:00. The report owns only the
    // intersection. Each unreported fragment keeps its own start-based sleep day.
    private void nap(List<SyncRecord> selected, Revision revision, List<SyncRecord> reports) {
        SyncRecord row = revision.row;
        long cursor = row.start();
        for (var report : reports) {
            if (!overlaps(row, report)) continue;
            if (cursor < report.start() && owns(cursor, row.zone()))
                selected.add(fragment(revision.checked(), cursor, report.start()));
            if (owns(report)) selected.add(fragment(revision.checked(),
                    Math.max(row.start(), report.start()), Math.min(row.end(), report.end())));
            cursor = Math.max(cursor, report.end());
        }
        if (cursor < row.end() && owns(cursor, row.zone()))
            selected.add(fragment(revision.checked(), cursor, row.end()));
    }

    private static SyncRecord fragment(SyncRecord row, long start, long end) {
        return new SyncRecord(SyncRecord.SLEEP, start, end, row.value(), 0, 0, 0, row.zone());
    }

    List<SyncRecord> records() {
        List<SyncRecord> reports = new ArrayList<>(), adjacent = new ArrayList<>();
        for (Revision v : rows.values()) if (v.row.kind() == SyncRecord.SLEEP_WINDOW) {
            if (owns(v.row)) reports.add(v.checked());
            else adjacent.add(v.row);
        }
        List<SyncRecord> selected = new ArrayList<>(reports);
        List<SyncRecord> allReports = new ArrayList<>(reports);
        allReports.addAll(adjacent);
        allReports.sort(Comparator.comparingLong(SyncRecord::start));
        for (Revision v : rows.values()) if (v.row.kind() == SyncRecord.SLEEP) {
            SyncRecord row = v.row;
            if (row.value() == 6) {
                nap(selected, v, allReports);
            } else if (reports.stream().anyMatch(report -> overlaps(row, report))) {
                selected.add(v.checked());
            } else if (owns(row) && (v.conflict || reports.isEmpty())
                    && adjacent.stream().noneMatch(report -> overlaps(row, report))) {
                selected.add(v.checked());
            }
        }
        selected.sort(Comparator.comparingLong(SyncRecord::start).thenComparingLong(SyncRecord::end)
                .thenComparingInt(SyncRecord::kind));
        return selected;
    }
}
