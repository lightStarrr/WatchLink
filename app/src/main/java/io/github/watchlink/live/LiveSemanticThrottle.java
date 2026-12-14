package io.github.watchlink.live;

import java.util.regex.Pattern;

/** Per-card decisions compared to the last emitted frame, never to a suppressed capture.
 * Signatures contain display text and must never be logged.
 */
public final class LiveSemanticThrottle {
    private static final Pattern MINUTES = Pattern.compile("(?<![A-Za-z\\d.])(\\d+)\\s*(分钟|min(?:utes)?)(?![a-zA-Z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern SECONDS = Pattern.compile("(?<![A-Za-z\\d.])\\d+\\s*(秒|seconds?|sec)(?![a-zA-Z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern PERCENT = Pattern.compile("(?<![A-Za-z\\d.])\\d+(?:\\.\\d+)?\\s*[%％]");

    public static boolean immediate(LiveWindowPayload previous, LiveWindowPayload next) {
        if (LiveWindowPayload.SOURCE_CLOCK_TIMER.equals(next.source())
                || !previous.businessKind().equals(next.businessKind())
                || !previous.eventType().equals(next.eventType())
                || !previous.packageName().equals(next.packageName())) return true;
        if (!skeleton(previous).equals(skeleton(next))) return true;
        if (previous.progress() < 0 != (next.progress() < 0)
                || Math.abs(previous.progress() - next.progress()) >= 5
                || (next.progress() == 100 && previous.progress() != 100)) return true;
        String kind = next.businessKind();
        if (kind.equals("NAVIGATION") || kind.equals("TAXI")) {
            double before = meters(previous), after = meters(next);
            if (before >= 0 && after >= 0) {
                if (before > 0 && Math.abs(after - before) / before >= .30) return true;
                if (kind.equals("NAVIGATION") && (crosses(before, after, 100) || crosses(before, after, 50))) return true;
                if (kind.equals("TAXI") && crosses(before, after, 200)) return true;
            }
        }
        if (kind.equals("TAXI") || kind.equals("DELIVERY")) {
            double before = minutes(previous), after = minutes(next);
            if (before >= 0 && after >= 0 && Math.abs(after - before) >= 2) return true;
        }
        return false;
    }

    private static boolean crosses(double before, double after, double limit) {
        return before > limit && after <= limit;
    }

    private static String content(LiveWindowPayload p) {
        return p.title() + "\n" + p.text() + "\n" + p.capsuleTitle() + "\n" + p.capsuleContent();
    }

    private static String skeleton(LiveWindowPayload p) {
        String text = content(p);
        // Identity numbers (codes, gates, road numbers, plates) remain verbatim.
        if (p.businessKind().equals("NAVIGATION") || p.businessKind().equals("TAXI") || p.businessKind().equals("DELIVERY")) {
            text = NavigationText.METERS.matcher(text).replaceAll("#distance");
            text = MINUTES.matcher(text).replaceAll("#minutes");
            text = PERCENT.matcher(text).replaceAll("#percent");
        } else if (p.isGameFlashback()) {
            text = SECONDS.matcher(text).replaceAll("#seconds");
        }
        return text.replaceAll("[ \\t]+", " ");
    }

    private static double meters(LiveWindowPayload p) {
        String guidance = p.businessKind().equals("NAVIGATION")
                ? NavigationText.maneuverForThrottle(p.title(), p.text()) : content(p);
        var match = NavigationText.METERS.matcher(guidance);
        if (!match.find()) return -1;
        double value = Double.parseDouble(match.group(1));
        String unit = match.group(2);
        return value * (unit.equalsIgnoreCase("km") || unit.equals("公里") || unit.equals("千米") ? 1000 : 1);
    }

    private static double minutes(LiveWindowPayload p) {
        var match = MINUTES.matcher(content(p));
        return match.find() ? Double.parseDouble(match.group(1)) : -1;
    }

    private LiveSemanticThrottle() {}
}
