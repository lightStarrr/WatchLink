package io.github.watchlink.xposed;

import io.github.watchlink.healthsync.UnstagedNap;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Only the current SleepDayBean participates. A hidden native adapter can still hold yesterday's rows. */
final class OHealthNapIntervals {
    private record Interval(long start, long end) {}
    private final List<Interval> nativeRows = new ArrayList<>();

    static OHealthNapIntervals read(boolean shown, Object day, Method start, Method end)
            throws ReflectiveOperationException {
        var result = new OHealthNapIntervals();
        if (!shown) return result;
        List<?> rows = (List<?>) day.getClass().getMethod("getSleepFrgBeanList2").invoke(day);
        if (rows.isEmpty()) rows = (List<?>) day.getClass().getMethod("getSleepFrgBeanList").invoke(day);
        if (rows.size() > 32) throw new IllegalStateException("NAP_NATIVE_LIMIT");
        for (Object row : rows) {
            long from = (long) start.invoke(row), to = (long) end.invoke(row);
            if (from == 0 && to == 0) continue; // Empty stage list.
            if (from <= 0 || to <= from) throw new IllegalStateException("NAP_NATIVE_INTERVAL");
            result.nativeRows.add(new Interval(from, to));
        }
        return result;
    }

    List<UnstagedNap> missing(List<UnstagedNap> input) {
        return UnstagedNap.distinct(input).stream().filter(nap -> nativeRows.stream()
                .noneMatch(row -> nap.overlaps(row.start, row.end))).collect(java.util.stream.Collectors.toList());
    }
}
