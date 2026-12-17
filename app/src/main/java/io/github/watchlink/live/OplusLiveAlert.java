package io.github.watchlink.live;

import java.util.LinkedHashMap;
import java.util.Map;

/** ColorOS 17 also stores the visible card and capsule separately from the app config.
 * Read only the presentation slots, never action labels, resources or nested intents. */
final class OplusLiveAlert {
    private OplusLiveAlert() {}

    static Map<String, Object> presentation(String cardJson, String capsuleJson) {
        if ((cardJson == null || cardJson.isBlank()) && (capsuleJson == null || capsuleJson.isBlank()))
            return Map.of();
        var card = SimpleJson.parseObject(cardJson);
        var capsule = SimpleJson.parseObject(capsuleJson);
        Map<String, Object> result = new LinkedHashMap<>();
        for (String section : new String[]{"criticalData", "primaryData", "headerData"}) {
            String title = slot(card, section, "firstTitle");
            String body = slot(card, section, "firstContent");
            if (body.isEmpty()) body = slot(card, section, "lastTitle");
            if (!title.isEmpty()) result.putIfAbsent("title", title);
            if (!body.isEmpty()) result.putIfAbsent("text", body);
            if (result.size() == 2) break;
        }
        String left = slot(capsule, "capsuleData", "firstTitle");
        String right = slot(capsule, "capsuleData", "lastTitle");
        if (right.isEmpty()) right = slot(capsule, "capsuleData", "firstContent");
        if (!left.isEmpty()) result.put("capsuleTitle", left);
        if (!right.isEmpty()) result.put("capsuleContent", right);
        return result;
    }

    private static String slot(Map<String, Object> root, String section, String name) {
        if (root == null || !(root.get(section) instanceof Map<?, ?> data)
                || !(data.get(name) instanceof Map<?, ?> field) || !(field.get("text") instanceof String text))
            return "";
        return text.trim();
    }
}
