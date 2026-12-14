package io.github.watchlink.live;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Pure input recognition; no OEM field names or protocol values are inferred here. */
public final class NavigationText {
    private static final Set<String> MAPS = Set.of("com.autonavi.minimap", "com.baidu.baidumap",
            "com.tencent.map", "com.google.android.apps.maps");
    private static final Pattern SCENE = Pattern.compile("(?:^|[^a-z])(?:navigation|navi|route_guidance|turn_by_turn)(?:$|[^a-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION = Pattern.compile("到达目的地|即将到达终点|重新规划|左转|右转|直行|掉头|环岛|驶入|驶出|进入|靠左|靠右|偏航|turn left|turn right|straight|u-turn|destination", Pattern.CASE_INSENSITIVE);
    private static final Pattern ROAD = Pattern.compile("路|街|大道|高速|立交|隧道|桥|目的地|road|street|avenue|destination", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOISE = Pattern.compile("正在后台运行|正在使用位置|位置共享|足迹记录|领券|优惠|签到|background running|location sharing", Pattern.CASE_INSENSITIVE);
    // Chinese words can immediately precede a distance (e.g. 前方150米).
    static final Pattern METERS = Pattern.compile("(?<![A-Za-z\\d.])([0-9]+(?:\\.[0-9]+)?)\\s*(公里|千米|km|米|m)(?![a-zA-Z])", Pattern.CASE_INSENSITIVE);

    public static boolean isMapPackage(String pkg) {
        return pkg != null && MAPS.contains(pkg.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isNoise(String text) { return NOISE.matcher(text).find(); }

    private static final Pattern TOTAL = Pattern.compile("(?:剩余|还剩|剩下|全程|总(?:里程|长|距离)|距目的地|距离终点|remaining)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern BETWEEN = Pattern.compile("[\\s,，]*(?:后|处|以后|之后)?[\\s,，]*");
    private static final Pattern NEXT = Pattern.compile("[；;。\\n]|[,， ](?:然后|再行驶|剩余|全程|预计|下一步)");

    static boolean hasAction(String text) { return ACTION.matcher(text).find(); }

    public static boolean matches(String scene, String pkg, String text) {
        if (isNoise(text)) return false;
        if (!hasAction(text)) return false;
        return SCENE.matcher(scene).find() || (isMapPackage(pkg)
                && (METERS.matcher(text).find() || ROAD.matcher(text).find() || text.contains("导航")));
    }

    /** Isolate the next maneuver for refresh thresholds only. Display both source fields in full. */
    static String maneuverForThrottle(String title, String text) {
        boolean titleAction = hasAction(title)
                && !(hasAction(text) && METERS.matcher(text).find() && !METERS.matcher(title).find());
        String line = titleAction ? title : text;
        var action = ACTION.matcher(line);
        if (!action.find()) return line;
        int start = action.start();
        var distances = METERS.matcher(line).region(0, start);
        while (distances.find()) {
            if (BETWEEN.matcher(line.substring(distances.end(), action.start())).matches()
                    && !TOTAL.matcher(line.substring(0, distances.start())).find()) start = distances.start();
        }
        var next = NEXT.matcher(line);
        int end = next.find(action.end()) ? next.start() : line.length();
        String instruction = line.substring(start, end).trim();
        if (titleAction && text.matches("^(?:进入|驶入|onto |into ).+")) instruction += " " + text;
        return instruction;
    }

    private NavigationText() {}
}
