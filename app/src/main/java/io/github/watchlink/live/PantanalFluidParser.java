package io.github.watchlink.live;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java parser turning ColorOS Pantanal UMS Fluid Cloud cards (Channel B) and
 * Android 16/17 promoted live notifications (Channel A) into normalized {@link LiveWindowPayload}.
 *
 * Only ongoing external service events qualify for a watch live window.
 */
public final class PantanalFluidParser {
    private static final int FLAG_ONGOING_EVENT = 0x00000002;
    private static final int FLAG_NO_CLEAR = 0x00000020;
    private static final int FLAG_GROUP_SUMMARY = 0x00000200;

    public static final String SOFTWARE_STORE = "com.heytap.market";

    public static boolean isExcludedPackage(String pkg) {
        return pkg != null && SOFTWARE_STORE.equals(pkg.trim().toLowerCase(Locale.ROOT));
    }

    /** Retain known identity even when an explicitly excluded source must close an existing card. */
    public record Capture(String stableKey, LiveWindowPayload payload, boolean excluded) {
        public Capture { stableKey = LiveWindowPayload.normalizeStableKey(stableKey); }
    }

    private static final Set<String> SOURCE_PACKAGE_FIELDS = Set.of(
            "hostPackage", "host_package", "launchPackage", "targetPackage", "appPackage", "pkgName", "packageName");

    private static final Set<String> IDENTITY_FIELDS = Set.of("serviceId", "service_id", "serviceInstanceId", "instanceId");

    private static final class Fields extends LinkedHashMap<String, Object> {
        boolean excludedSource;
        final Set<String> ambiguous = new java.util.HashSet<>();
        @Override public Object putIfAbsent(String key, Object value) {
            // Record every source occurrence before flattening discards duplicate field names.
            if (SOURCE_PACKAGE_FIELDS.contains(key) && value instanceof String pkg && isExcludedPackage(pkg)) {
                excludedSource = true;
            }
            if ((SOURCE_PACKAGE_FIELDS.contains(key) || ("orderId".equals(key) || IDENTITY_FIELDS.contains(key)))
                    && containsKey(key) && !java.util.Objects.equals(String.valueOf(get(key)), String.valueOf(value))) ambiguous.add(key);
            return super.putIfAbsent(key, value);
        }
    }

    private static final Set<String> EXCLUDED_PACKAGES = Set.of(
            SOFTWARE_STORE,
            "com.coloros.alarmclock",
            "com.android.deskclock",
            "com.oneplus.deskclock",
            "com.heytap.speechassist",
            "com.huawei.health",
            "io.github.maimaiguanfan.watchlink"
    );

    // Verified ColorOS 17 Clock Timer / Stopwatch Pantanal serviceIds from Clock.apk & live capture.
    private static final Set<Long> EXCLUDED_SERVICE_IDS = Set.of(
            268451854L,
            268451943L,
            268451930L,
            268451950L
    );

    private static final Set<String> EXCLUDED_CLOCK_KEYS = Set.of(
            "timer_time", "timer_runing", "timer_running", "timer_status", "timer_label",
            "stopwatch_time", "stopwatch_runing", "stopwatch_running", "stopwatch_status",
            "countdown_time", "countdown_status"
    );

    private static final Set<String> GENERIC_HOST_PACKAGES = Set.of(
            "com.oplus.pantanal.ums",
            "com.oplus.exsystemservice",
            "com.oplus.sceneservice",
            "com.oplus.cardservice"
    );

    private static final Set<String> GAME_FLASHBACK_PACKAGES = Set.of(
            "com.oplus.games",
            "com.coloros.gamespace",
            "com.coloros.gamespaceui",
            "com.nearme.gamecenter",
            "com.tencent.tmgp.sgame",
            "com.tencent.tmgp.pubgmhd",
            "com.tencent.af"
    );

    // Match complete scene tokens, including names such as "eleme_takeout_card".
    private static final Pattern PICKUP_SCENE = scenePattern("pickup|pick_up|meal_pickup|parcel_pickup");
    private static final Pattern TAXI_SCENE = scenePattern("taxi|ride_hailing|ridehailing");
    private static final Pattern DELIVERY_SCENE = scenePattern("takeout|takeaway|delivery|express|parcel|logistics");
    private static final Pattern QUEUE_SCENE = scenePattern("queue|queuing");
    private static final Pattern LOCAL_PROGRESS_SCENE = scenePattern(
            "download|downloading|install|installing|app_update|software_update");
    private static final Pattern FLIGHT_SCENE = scenePattern("flight|aviation|airport|boarding|baggage");
    private static final Pattern TRAIN_SCENE = scenePattern("train|railway|highspeed|high_speed_rail");
    private static final Pattern MOVIE_SCENE = scenePattern("movie|cinema|film");
    private static final Pattern GAME_FLASHBACK_SCENE = scenePattern(
            "game_flashback|game_revive|game_assistant|gamespace|flashback_game");
    private static final Pattern LOCAL_SCENE = scenePattern(
            "ringer|silent_mode|vibrate_mode|do_not_disturb|dnd|bookmark|favorite|collection");

    private static final Pattern FLIGHT_NO_PATTERN = Pattern.compile(
            "(?<![a-zA-Z0-9])((?:[A-Z][A-Z0-9]|\\d[A-Z])\\d{3,4})(?![a-zA-Z0-9])", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAIN_NO_PATTERN = Pattern.compile(
            "(?<![a-zA-Z0-9])([GDCZTKSY]\\d{1,4})(?![a-zA-Z0-9])", Pattern.CASE_INSENSITIVE);
    private static final String GATE_LABEL = "(?:登机口|检票口|行李转盘|行李盘|站台)";
    private static final String GATE_NUMBER = "[A-Za-z]{0,3}\\d{1,4}[A-Za-z]?";
    private static final Pattern GATE_PATTERN = Pattern.compile(GATE_LABEL
            + "\\s*(?:[由从]\\s*" + GATE_NUMBER + "\\s*)?(?:已)?(?:变更为|改为|更改为|调整为|调整至|改至|为)?\\s*[:：]?\\s*"
            + "(" + GATE_NUMBER + ")(?![A-Za-z0-9])");
    private static final Pattern NUMBER_BEFORE_GATE = Pattern.compile(
            "(?<![A-Za-z0-9])(" + GATE_NUMBER + ")\\s*号?\\s*" + GATE_LABEL);
    private static final Pattern BARE_GATE = Pattern.compile("(" + GATE_NUMBER + ")");
    private static final Pattern PLATE = Pattern.compile(
            "([京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-Z][·. -]?[A-Z0-9]{5,6})(?![A-Z0-9])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BARE_CODE = Pattern.compile("(?=[A-Za-z0-9·-]*[0-9])[A-Za-z0-9][A-Za-z0-9·-]{0,127}");
    private static final Pattern CLOCK_TEXT = Pattern.compile("(?<!\\d)(?:[01]?\\d|2[0-3])[:：][0-5]\\d(?!\\d)");
    private static final Pattern DELIVERY_ETA = Pattern.compile(
            "(?:预计|预估|还需|还有|约)\\s*(?:今天|明天)?\\s*(?:(?:[01]?\\d|2[0-3])[:：][0-5]\\d"
            + "(?:\\s*[-~至]\\s*(?:[01]?\\d|2[0-3])[:：][0-5]\\d)?|\\d{1,3}\\s*分钟)"
            + "\\s*(?:后|前|左右|内)?\\s*送达");

    private enum SceneKind {
        PICK_UP, TAXI, QUEUE, DELIVERY, FLIGHT, TRAIN, MOVIE, GAME_FLASHBACK, NAVIGATION
    }

    private static Pattern scenePattern(String terms) {
        return Pattern.compile("(?:^|[^a-z0-9])(?:" + terms + ")(?:$|[^a-z0-9])", Pattern.CASE_INSENSITIVE);
    }

    private PantanalFluidParser() {}

    /** Parses a row from content://com.oplus.pantanal.ums.decision/systemui/services. */
    public static LiveWindowPayload parseDecisionRow(long serviceId, String serviceInstanceId,
            String hostPackage, String domain, String subDomain, String businessDataJson, String paramJson) {
        return captureDecisionRow(serviceId, serviceInstanceId, hostPackage, domain, subDomain,
                businessDataJson, paramJson).payload();
    }

    public static Capture captureDecisionRow(
            long serviceId,
            String serviceInstanceId,
            String hostPackage,
            String domain,
            String subDomain,
            String businessDataJson,
            String paramJson) {
        Fields flat = displayLayers(businessDataJson, paramJson);

        flat.putIfAbsent("serviceId", serviceId);
        flat.putIfAbsent("serviceInstanceId", safe(serviceInstanceId));
        String launchPkg = targetPackage(flat);
        String resolvedPkg = pickDisplayPackage(launchPkg, hostPackage);
        String stableKey = buildDecisionStableKey(serviceId, serviceInstanceId, resolvedPkg);
        if (safe(serviceInstanceId).isBlank() && !flat.ambiguous.contains("orderId")) {
            String order = identifier(flat, "orderId");
            if (!order.isEmpty() && isConcretePackage(resolvedPkg))
                stableKey = "ums:order:" + DeliveryIdentity.digest(serviceId + "\0" + resolvedPkg + "\0" + order);
        }
        String scene = safe(domain) + " " + safe(subDomain);
        boolean excluded = flat.excludedSource
                || isExcludedSource(serviceId, hostPackage, launchPkg, subDomain, domain, "", flat)
                || rejectDisplay(scene, displayEvidence(flat)) || ambiguousPickup(flat);
        return new Capture(stableKey, excluded ? null : deliveryMetadata(extractFromFields(
                LiveWindowPayload.SOURCE_UMS, stableKey, resolvedPkg, scene, flat), flat, hostPackage), excluded);
    }

    /** Parses a decoded UIDataClientProto / UIDataProto JSON payload from UMS strategy push. */
    public static LiveWindowPayload parsePushData(int cardType, int cardId, String widgetCode,
            String layoutName, String cardName, String uiDataJson, String fallbackPackage, String fallbackStableKey) {
        return capturePushData(cardType, cardId, widgetCode, layoutName, cardName, uiDataJson,
                fallbackPackage, fallbackStableKey).payload();
    }

    public static Capture capturePushData(
            int cardType,
            int cardId,
            String widgetCode,
            String layoutName,
            String cardName,
            String uiDataJson,
            String fallbackPackage,
            String fallbackStableKey) {
        Fields flat = parseFields(uiDataJson);

        long serviceId = parseLongField(flat, "serviceId", "service_id");
        String hostPkg = firstNonEmpty(flat, "hostPackage", "host_package", "packageName", "pkgName");
        String launchPkg = targetPackage(flat);
        String domain = firstNonEmpty(flat, "domain");
        String subDomain = firstNonEmpty(flat, "subDomain", "sub_domain");
        String hints = safe(widgetCode) + " " + safe(layoutName) + " " + safe(cardName);

        String resolvedPkg = pickDisplayPackage(launchPkg, nonEmpty(hostPkg) ? hostPkg : fallbackPackage);
        String stableKey;
        String inst = identifier(flat, "serviceInstanceId", "instanceId");
        String order = flat.ambiguous.contains("orderId") ? "" : identifier(flat, "orderId");
        boolean ambiguousInstance = flat.ambiguous.stream().anyMatch(IDENTITY_FIELDS::contains);
        if (serviceId > 0 && !inst.isEmpty() && !ambiguousInstance) {
            stableKey = buildDecisionStableKey(serviceId, inst, resolvedPkg);
        } else if (!order.isEmpty() && isConcretePackage(resolvedPkg)) {
            stableKey = "ums:push:order:" + DeliveryIdentity.digest(resolvedPkg + "\0" + order);
        } else if (cardId > 0) {
            stableKey = "ums:push:cid:" + cardId + ":" + DeliveryIdentity.digest(resolvedPkg + "\0" + safe(widgetCode)).substring(0, 16);
        } else if (nonEmpty(widgetCode)) {
            stableKey = "ums:push:widget:" + DeliveryIdentity.digest(resolvedPkg + "\0" + widgetCode.trim());
        } else if (cardType > 0) {
            stableKey = "ums:push:type:" + cardType + ":" + DeliveryIdentity.digest(resolvedPkg).substring(0, 16);
        } else {
            return new Capture("", null, false);
        }
        boolean excluded = flat.excludedSource || isExcludedPackage(fallbackPackage)
                || isExcludedSource(serviceId, hostPkg, launchPkg, subDomain, domain, hints, flat)
                || rejectDisplay(domain + " " + subDomain + " " + hints, displayEvidence(flat)) || ambiguousPickup(flat);
        return new Capture(stableKey, excluded ? null : deliveryMetadata(extractFromFields(
                LiveWindowPayload.SOURCE_UMS, stableKey, resolvedPkg,
                domain + " " + subDomain + " " + hints, flat), flat,
                nonEmpty(hostPkg) ? hostPkg : fallbackPackage), excluded);
    }

    /** Parses an Android 16/17 promoted live notification captured in Health :DaemonService (Channel A). */
    public static LiveWindowPayload parsePromotedNotification(
            String sbnKey,
            String packageName,
            String appLabel,
            int flags,
            boolean promotedOngoing,
            String templateClass,
            String oplusLiveAlertConfig,
            String title,
            String text,
            String bigText,
            String subText,
            String shortCriticalText,
            int progress,
            int progressMax,
            boolean progressIndeterminate) {
        return parsePromotedNotification(sbnKey, packageName, appLabel, flags, promotedOngoing,
                templateClass, oplusLiveAlertConfig, title, text, bigText, subText, shortCriticalText,
                progress, progressMax, progressIndeterminate, "");
    }

    public static LiveWindowPayload parsePromotedNotification(
            String sbnKey,
            String packageName,
            String appLabel,
            int flags,
            boolean promotedOngoing,
            String templateClass,
            String oplusLiveAlertConfig,
            String title,
            String text,
            String bigText,
            String subText,
            String shortCriticalText,
            int progress,
            int progressMax,
            boolean progressIndeterminate, String bigTitle) {
        return parsePromotedNotification(sbnKey, packageName, appLabel, flags, promotedOngoing, templateClass,
                oplusLiveAlertConfig, title, text, bigText, subText, shortCriticalText, progress, progressMax,
                progressIndeterminate, bigTitle, null, null);
    }

    public static LiveWindowPayload parsePromotedNotification(
            String sbnKey, String packageName, String appLabel, int flags, boolean promotedOngoing,
            String templateClass, String oplusLiveAlertConfig, String title, String text, String bigText,
            String subText, String shortCriticalText, int progress, int progressMax, boolean progressIndeterminate,
            String bigTitle, String oplusCard, String oplusCapsule) {
        if (!nonEmpty(sbnKey) || !nonEmpty(packageName)) return null;
        if ((flags & FLAG_GROUP_SUMMARY) != 0) return null;
        if (EXCLUDED_PACKAGES.contains(packageName.trim().toLowerCase(Locale.US))) return null;

        boolean isProgressStyle = templateClass != null && templateClass.endsWith("ProgressStyle");
        boolean hasConfig = nonEmpty(oplusLiveAlertConfig) && oplusLiveAlertConfig.trim().startsWith("{");
        Map<String, Object> split = OplusLiveAlert.presentation(oplusCard, oplusCapsule);
        boolean hasOplusLive = hasConfig || !split.isEmpty();
        boolean isGamePkg = GAME_FLASHBACK_PACKAGES.contains(packageName.trim().toLowerCase(Locale.US));
        boolean ongoing = (flags & FLAG_ONGOING_EVENT) != 0;
        if (!promotedOngoing && !hasOplusLive
                && (!ongoing || (!isProgressStyle && !isGamePkg && !NavigationText.isMapPackage(packageName)))) {
            return null;
        }

        String originPackage = packageName;
        Fields config = hasConfig ? parseFields(oplusLiveAlertConfig) : new Fields();
        packageName = pickDisplayPackage(targetPackage(config), originPackage);
        if (config.excludedSource || EXCLUDED_PACKAGES.contains(packageName.toLowerCase(Locale.ROOT))) return null;
        if (!originPackage.equals(packageName)) {
            if (safe(title).equals(appLabel)) title = "";
            if (safe(bigTitle).equals(appLabel)) bigTitle = "";
            appLabel = "";
        }
        String baseKey = "daemon:" + sbnKey.trim();
        String header = firstNonEmptyStr(title, bigTitle);
        String evidence = String.join(" ", header, safe(text), safe(bigText), safe(subText), safe(shortCriticalText));
        if (rejectDisplay("", evidence) || (NavigationText.isMapPackage(packageName) && NavigationText.isNoise(evidence))) return null;

        // The current notification beats an older template. Use structure for missing facts only.
        SceneKind current = classifyScene("", packageName, evidence, Map.of());
        if (!split.isEmpty()) {
            String presentation = displayEvidence(split);
            if (rejectDisplay("", presentation)) return null;
            if (classifyScene("", packageName, presentation, split) == SceneKind.DELIVERY) {
                DISPLAY_KEYS.forEach(config::remove);
                config.putAll(split);
            }
        }
        SceneKind configured = classifyScene("", packageName, displayEvidence(config), config);
        if (!promotedOngoing && !ongoing) {
            // A real vendor delivery template can be posted without Android's ongoing flag.
            // An empty config, a progress style or a delivery phrase alone cannot opt in.
            boolean persistent = (flags & FLAG_NO_CLEAR) != 0 && hasConfig && config.containsKey("remindType");
            boolean template = configured == SceneKind.DELIVERY && hasDisplayText(config);
            if (current != null && current != SceneKind.DELIVERY) return null;
            if (!template && !(persistent && current == SceneKind.DELIVERY)) return null;
        }
        if (current == null && hasCurrentState(evidence)) current = classifyScene("", packageName, evidence, config);
        if (current == null && configured == SceneKind.GAME_FLASHBACK
                && GameReviveCoordinator.parseRemainingSeconds(evidence) >= 0) current = SceneKind.GAME_FLASHBACK;
        if (current == SceneKind.GAME_FLASHBACK || current == null && configured == SceneKind.GAME_FLASHBACK) {
            // The Android producer is authenticated separately from the package named in its JSON.
            if (!isGamePkg) return null;
        }
        if (current == null) {
            if (configured == null) return null;
            return deliveryMetadata(extractFromFields(LiveWindowPayload.SOURCE_DAEMON, baseKey, packageName, "", config),
                    config, originPackage);
        }
        if (current != SceneKind.GAME_FLASHBACK && !(current == SceneKind.NAVIGATION && ongoing
                && NavigationText.isMapPackage(packageName)) && !promotedOngoing && !isProgressStyle && !hasOplusLive) return null;

        String body = firstNonEmptyStr(text, bigText, subText, shortCriticalText);
        if (nonEmpty(bigText) && bigText.contains(body)) body = bigText;
        String capTitle = "", capContent = "";
        if (current == SceneKind.DELIVERY) {
            body = DeliveryStage.currentText(bigText, text, shortCriticalText, subText);
            if (DeliveryStage.of(header) > 0 && DeliveryStage.of(body) > DeliveryStage.of(header)) header = body;
            if (DeliveryStage.of(body) > 0 && DeliveryStage.of(body) < DeliveryStage.of(header)) body = header;
            // The expanded line may contain only the stage, while the collapsed line has the ETA.
            if (!DELIVERY_ETA.matcher(header + " " + body).find()) {
                for (String line : new String[]{text, bigText, subText, shortCriticalText}) {
                    if (!nonEmpty(line) || !DELIVERY_ETA.matcher(line).find() || DeliveryStage.of(line) > 0) continue;
                    body = body.equals(header) ? line : join(body, line);
                    break;
                }
            }
            if (nonEmpty(shortCriticalText) && originPackage.equals(packageName)
                    && (DeliveryStage.of(shortCriticalText) == 0 || DeliveryStage.of(shortCriticalText) >= DeliveryStage.of(body))) {
                capTitle = firstNonEmptyStr(appLabel, header);
                capContent = shortCriticalText;
            }
        } else if (current == SceneKind.NAVIGATION) {
            body = firstAction(body, bigText, shortCriticalText, subText);
        } else if (current == SceneKind.PICK_UP || current == SceneKind.MOVIE) {
            String code = WatchLiveTextFormatter.labeledCode(evidence);
            if (conflictingCodes(evidence)) return null;
            if (!code.isEmpty() && !header.contains(code)) {
                for (String detail : new String[]{body, bigText, subText, shortCriticalText}) {
                    if (nonEmpty(detail) && detail.contains(code)) { body = detail; break; }
                }
            }
        } else if (current == SceneKind.GAME_FLASHBACK) {
            if (configured == current && !containsAny(evidence, "复活", "起飞", "跳伞", "航线")) {
                capTitle = GameReviveCoordinator.inferActionLabel(displayEvidence(config));
            }
            for (String part : new String[]{body, bigText, shortCriticalText, subText}) {
                if (GameReviveCoordinator.parseRemainingSeconds(part) >= 0 || GameReviveCoordinator.isCompletionText(part)) {
                    body = part;
                    break;
                }
            }
        } else if (nonEmpty(bigText) && hasCurrentState(bigText) && !hasCurrentState(body)) {
            body = bigText;
        }

        // A status may be on the collapsed line and the new location/plate only in
        // expanded text. Never fill that gap with an older configuration value.
        if (current == SceneKind.TAXI || current == SceneKind.FLIGHT || current == SceneKind.TRAIN) {
            boolean taxi = current == SceneKind.TAXI;
            String shown = header + " " + body;
            if (taxi ? !PLATE.matcher(shown).find() : gateNumber(shown).isEmpty()) {
                for (String part : new String[]{bigText, subText, shortCriticalText}) {
                    if (!nonEmpty(part) || (taxi ? !PLATE.matcher(part).find() : gateNumber(part).isEmpty())) continue;
                    body = appendMissing(body, header, part);
                    break;
                }
            }
        }

        Fields merged = new Fields();
        if (configured == null || current == configured) {
            merged.putAll(config);
            for (String key : DISPLAY_KEYS) merged.remove(key);
            for (String key : List.of("reviveTime", "reviveSeconds", "countdown", "countdownSeconds", "remainTime",
                    "leftTime", "remainSec", "progressPercent")) merged.remove(key);
        }
        merged.put("title", firstNonEmptyStr(header, appLabel));
        merged.put("text", body);
        merged.put("capsuleTitle", capTitle);
        merged.put("capsuleContent", capContent);
        if (!progressIndeterminate && progressMax > 0 && progress >= 0)
            merged.put("progressPercent", Math.min(100, Math.round((progress * 100.0) / progressMax)));
        return deliveryMetadata(buildPayload(LiveWindowPayload.SOURCE_DAEMON, baseKey, packageName, current, merged),
                config, originPackage);
    }

    private static String firstAction(String fallback, String... alternatives) {
        if (NavigationText.hasAction(fallback)) return fallback;
        for (String part : alternatives) if (nonEmpty(part) && NavigationText.hasAction(part)) return part;
        return fallback;
    }

    private static boolean conflictingCodes(String evidence) {
        var match = WatchLiveTextFormatter.LABELED_CODE.matcher(evidence);
        if (!match.find()) return false;
        String code = match.group(1);
        while (match.find()) if (!code.equalsIgnoreCase(match.group(1))) return true;
        return false;
    }

    private static boolean hasCurrentState(String evidence) {
        return containsAny(evidence, "已到达", "抵达", "已接单", "登机", "检票", "站台", "起飞", "延误", "晚点",
                "取消", "停运", "候车", "即将开始", "改为", "还有", "即将叫号", "前面", "前方", "上车", "接驾")
                || GameReviveCoordinator.parseRemainingSeconds(evidence) >= 0;
    }

    private static final Set<String> DISPLAY_KEYS = Set.of(
            "fluidTitle", "fluidContent", "capsuleTitle", "capsuleContent", "capsuleTextLeft", "capsuleTextRight",
            "mainContent", "subContent", "capsuleContent1", "capsuleContent2", "bigCardTitle", "smallCardTitle",
            "cardTitle", "mainTitle", "bigCardDescription", "smallCardDescription", "cardDescription", "subTitle",
            "title", "text", "content", "statusText", "desc", "description", "primaryText", "secondaryText",
            "extra_title", "extra_content", "waitTime", "waitText", "waitInfo", "waitCount", "etaText", "currentProgress", "totalProgress",
            "progress", "progressCount", "bigCardProgress", "bigCardProgressMax", "smallCardProgress", "smallCardProgressMax");

    private static Fields displayLayers(String business, String param) {
        Fields current = parseFields(business);
        Fields fallback = parseFields(param);
        current.excludedSource |= fallback.excludedSource;
        if (conflictingOrder(current, fallback)) return current;
        boolean hasCurrentDisplay = hasDisplayText(current);
        if (hasCurrentDisplay && deliveryDetailsMissing(current, fallback)) {
            supplementHeading(current, fallback);
        }
        // Preserve one current presentation schema. A stale fluidTitle must not outrank a new mainContent.
        for (var item : fallback.entrySet()) {
            if (current.containsKey(item.getKey()) || (hasCurrentDisplay && DISPLAY_KEYS.contains(item.getKey()))) continue;
            current.putIfAbsent(item.getKey(), item.getValue());
            if (fallback.ambiguous.contains(item.getKey())) current.ambiguous.add(item.getKey());
        }
        return current;
    }

    private static boolean conflictingOrder(Fields a, Fields b) {
        String order = identifier(a, "orderId"), other = identifier(b, "orderId");
        return a.ambiguous.contains("orderId") || b.ambiguous.contains("orderId")
                || !order.isEmpty() && !other.isEmpty() && !order.equals(other);
    }

    private static boolean hasDisplayText(Map<String, Object> display) {
        // Numeric progress values are sometimes serialized as strings.
        for (var entry : display.entrySet()) {
            if (entry.getValue() instanceof String value && !value.isBlank() && DISPLAY_KEYS.contains(entry.getKey())
                    && !entry.getKey().toLowerCase(Locale.ROOT).contains("progress")) return true;
        }
        return false;
    }

    private static boolean deliveryDetailsMissing(Map<String, Object> heading, Map<String, Object> detail) {
        if (primaryTitle(heading).isEmpty() || !primaryText(heading).isEmpty()
                || !firstNonEmpty(heading, "statusText", "etaText", "capsuleContent", "capsuleContent2",
                        "capsuleTextRight").isEmpty()) return false;
        String title = primaryTitle(heading);
        return !rejectDisplay("", title) && !hasCurrentState(title)
                && classifyScene("", "", title, Map.of()) == null
                && classifyScene("", "", displayEvidence(detail), detail) == SceneKind.DELIVERY;
    }

    private static void supplementHeading(Map<String, Object> heading, Map<String, Object> detail) {
        String status = primaryTitle(detail);
        String body = firstNonEmptyStr(primaryText(detail), firstNonEmpty(detail, "statusText", "etaText"));
        if (!status.isEmpty() && !status.equals(primaryTitle(heading)) && !body.contains(status)) body = join(status, body);
        if (!body.isEmpty()) heading.put("text", body);
        for (String key : List.of("capsuleTitle", "capsuleContent", "capsuleContent1", "capsuleContent2",
                "capsuleTextLeft", "capsuleTextRight")) {
            if (detail.containsKey(key)) heading.putIfAbsent(key, detail.get(key));
        }
    }

    /** Prefer one shallow presentation object to a mixture of current and nested historical schemas. */
    private static Fields parseFields(String json) {
        Fields flat = new Fields();
        if (json == null || json.isBlank() || !looksLikeJsonContainer(json.trim())) return flat;
        Object root = SimpleJson.parse(json);
        flattenObject(root, flat, 0);
        Map<String, Object> display = displayObject(root, 0);
        if (display != null) {
            for (String key : DISPLAY_KEYS) flat.remove(key);
            flat.putAll(display);
        }
        return flat;
    }

    private static Map<String, Object> displayObject(Object node, int depth) {
        if (depth > 5 || node == null) return null;
        if (node instanceof String text && looksLikeJsonContainer(text.trim()))
            return displayObject(SimpleJson.parse(text), depth + 1);
        Map<String, Object> selected = null;
        Iterable<?> children;
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> display = new LinkedHashMap<>();
            for (var item : map.entrySet()) {
                if (!(item.getKey() instanceof String key) || !DISPLAY_KEYS.contains(key)) continue;
                Object value = item.getValue();
                if (value instanceof String text && !text.isBlank() && !looksLikeJsonContainer(text.trim())) {
                    display.put(key, text);
                } else if (value instanceof Number || value instanceof Boolean) display.put(key, value);
            }
            if (hasDisplayText(display)) {
                // Only inspect known live data wrappers. History, actions and sibling templates
                // must not replace a current status, cancelled order or pickup code.
                for (String key : List.of("ui_data", "initData")) {
                    Map<String, Object> details = displayObject(map.get(key), depth + 1);
                    if (details != null && deliveryDetailsMissing(display, details)) {
                        supplementHeading(display, details);
                        break;
                    }
                }
                return display;
            }
            children = map.values();
        } else if (node instanceof List<?> list) children = list.subList(0, Math.min(8, list.size()));
        else return null;
        for (Object child : children) {
            Map<String, Object> candidate = displayObject(child, depth + 1);
            if (candidate == null) continue;
            // Do not guess which sibling is current when neither has explicit precedence.
            if (selected != null && !selected.equals(candidate)) return null;
            selected = candidate;
        }
        return selected;
    }

    private static String targetPackage(Fields flat) {
        String chosen = "";
        for (String key : List.of("launchPackage", "targetPackage", "appPackage")) {
            if (flat.ambiguous.contains(key)) return "";
            String value = firstNonEmpty(flat, key);
            if (!isConcretePackage(value)) continue;
            if (!chosen.isEmpty() && !chosen.equals(value)) return "";
            chosen = value;
        }
        if (!chosen.isEmpty()) return chosen;
        for (String key : List.of("pkgName", "packageName")) {
            if (flat.ambiguous.contains(key)) return "";
            String value = firstNonEmpty(flat, key);
            if (!isConcretePackage(value)) continue;
            if (!chosen.isEmpty() && !chosen.equals(value)) return "";
            chosen = value;
        }
        return chosen;
    }

    private static LiveWindowPayload deliveryMetadata(LiveWindowPayload p, Fields flat, String origin) {
        if (p == null) return null;
        // A decision row always has its own service instance. A corresponding push/notification
        // may not carry it. Only an explicit order can disambiguate otherwise identical pickups.
        String task = taskIdentity(flat, p.packageName(), "PICK_UP".equals(p.businessKind()));
        p = p.withTaskIdentity(task).withDeliveryIdentity(p.deliveryIdentity(), nonEmpty(origin) ? origin : p.packageName());
        if (!"DELIVERY".equals(p.businessKind())) return p;
        String order = flat.ambiguous.contains("orderId") ? "" : identifier(flat, "orderId");
        String identity = isConcretePackage(p.packageName()) ? DeliveryIdentity.order(p.packageName(), order) : "";
        return p.withDeliveryIdentity(identity, nonEmpty(origin) ? origin : p.packageName());
    }

    private static String taskIdentity(Fields fields, String pkg, boolean orderOnly) {
        if (!isConcretePackage(pkg)) return "";
        String order = fields.ambiguous.contains("orderId") ? "" : identifier(fields, "orderId");
        if (!order.isEmpty()) return DeliveryIdentity.digest(pkg + "\0order:" + order);
        if (orderOnly || fields.ambiguous.stream().anyMatch(IDENTITY_FIELDS::contains)) return "";
        long service = parseLongField(fields, "serviceId", "service_id");
        String instance = identifier(fields, "serviceInstanceId", "instanceId");
        return service > 0 && !instance.isEmpty()
                ? DeliveryIdentity.digest(pkg + "\0service:" + service + ":" + instance) : "";
    }

    private static boolean isExcludedSource(
            long serviceId,
            String hostPackage,
            String launchPackage,
            String subDomain,
            String domain,
            String extraHints,
            Map<String, Object> flatKeys) {
        if (serviceId > 0 && EXCLUDED_SERVICE_IDS.contains(serviceId)) return true;
        if (hostPackage != null && EXCLUDED_PACKAGES.contains(hostPackage.trim().toLowerCase(Locale.US))) return true;
        if (launchPackage != null && EXCLUDED_PACKAGES.contains(launchPackage.trim().toLowerCase(Locale.US))) return true;

        String combined = (safe(subDomain) + " " + safe(domain) + " " + safe(extraHints)).toLowerCase(Locale.US);
        if (combined.contains("alarmclock") || combined.contains("timer_card")
                || combined.contains("stopwatch_card") || combined.contains("clock_timer")
                || combined.contains("clock_stopwatch") || combined.equals("timer")
                || combined.equals("stopwatch")) {
            return true;
        }
        if (flatKeys != null) {
            for (String key : flatKeys.keySet()) {
                String low = key.toLowerCase(Locale.US);
                if (EXCLUDED_CLOCK_KEYS.contains(low)
                        || low.startsWith("timer_") || low.startsWith("stopwatch_")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static LiveWindowPayload extractFromFields(
            String source, String stableKey, String packageName, String scene, Map<String, Object> flat) {
        SceneKind kind = classifyScene(scene, packageName, displayEvidence(flat), flat);
        return kind == null ? null : buildPayload(source, stableKey, packageName, kind, flat);
    }

    private static String primaryTitle(Map<String, Object> flat) {
        return firstNonEmpty(flat, "fluidTitle", "mainContent", "bigCardTitle", "smallCardTitle",
                "cardTitle", "mainTitle", "title", "primaryText", "extra_title");
    }

    private static String primaryText(Map<String, Object> flat) {
        return firstNonEmpty(flat, "fluidContent", "subContent", "bigCardDescription", "smallCardDescription",
                "cardDescription", "subTitle", "content", "text", "desc", "description", "secondaryText", "extra_content");
    }

    // A contradictory current code must retire the previous card. A null payload
    // alone means an incomplete UMS observation and would retain its old code.
    private static boolean ambiguousPickup(Map<String, Object> flat) {
        String display = primaryTitle(flat) + " " + primaryText(flat);
        if (!WatchLiveTextFormatter.labeledCode(display).isEmpty()) return conflictingCodes(display);
        return conflictingCodes(firstNonEmpty(flat, "capsuleTitle", "capsuleTextLeft", "capsuleContent1")
                + " " + firstNonEmpty(flat, "capsuleContent", "capsuleTextRight", "capsuleContent2"));
    }

    /** UMS display fields are authoritative. Reconstruct missing presentation only from matching business fields. */
    private static LiveWindowPayload buildPayload(String source, String key, String pkg, SceneKind kind, Map<String, Object> flat) {
        String title = primaryTitle(flat);
        String text = primaryText(flat);
        String left = firstNonEmpty(flat, "capsuleTitle", "capsuleTextLeft", "capsuleContent1");
        String right = firstNonEmpty(flat, "capsuleContent", "capsuleTextRight", "capsuleContent2");
        boolean ums = LiveWindowPayload.SOURCE_UMS.equals(source);
        boolean fillLeft = !ums || left.isEmpty();
        boolean fillRight = !ums || right.isEmpty();
        String status = firstNonEmpty(flat, "statusText", "etaText");
        String display = title + " " + text;
        String merchant = firstNonEmpty(flat, "merchantName", "shopName", "appName", "brandName");
        String fallbackTitle = firstNonEmpty(flat, "appName", "name", "merchantName", "shopName");
        String fallbackText = status;
        String pickupIdentity = "";
        int progress = progress(flat);
        switch (kind) {
            case GAME_FLASHBACK -> {
                int seconds = extractCountdownSecondsField(flat);
                if (seconds >= 0 && fillRight && GameReviveCoordinator.parseRemainingSeconds(text, title, right, status) < 0
                        && !GameReviveCoordinator.isCompletionText(text, title, right, status)) {
                    right = seconds + "秒";
                }
                return buildGameFlashbackPayload(source, withGameFlashbackPrefix(key), pkg,
                        firstNonEmptyStr(title, fallbackTitle), firstNonEmptyStr(text, status), left, right, progress);
            }
            case NAVIGATION -> {
                title = firstNonEmptyStr(title, left);
                text = firstNonEmptyStr(text, status, right);
                if (!NavigationText.hasAction(title + " " + text)
                        && !(ums && NavigationText.hasAction(left + " " + right))) return null;
            }
            case FLIGHT, TRAIN -> {
                boolean flight = kind == SceneKind.FLIGHT;
                String journey = match(flight ? FLIGHT_NO_PATTERN : TRAIN_NO_PATTERN, display);
                String stored = flight ? firstNonEmpty(flat, "flightNo", "flightNumber")
                        : firstNonEmpty(flat, "trainNo", "trainNumber");
                String number = firstNonEmptyStr(journey, stored);
                String gate = gateNumber(display);
                if (!gate.isEmpty() && conflictsWithGate(status, gate)) status = "";
                if (gate.isEmpty()) gate = gateNumber(status);
                boolean changed = !journey.isEmpty() && !stored.isEmpty() && !journey.equalsIgnoreCase(stored);
                boolean cancelled = containsAny(display + " " + status, "取消", "停运", "停飞");
                boolean changing = containsAny(display + " " + status, "变更", "已改", "改为", "调整", "待定");
                // A concrete source update outranks an older capsule. Preserve a change
                // announcement verbatim, including the old and new location in context.
                boolean staleLocation = changed || changing && gate.isEmpty();
                if (staleGate(left, gate, number, staleLocation)) {
                    left = "";
                    fillLeft = true;
                }
                if (staleGate(right, gate, number, staleLocation)) {
                    right = "";
                    fillRight = true;
                }
                if (gate.isEmpty() && !changed && !cancelled && !changing && gateNumber(left + " " + right).isEmpty()) {
                    gate = flight ? identifier(flat, "boardingGate", "gate", "baggageBelt", "carousel", "luggageCarousel")
                            : identifier(flat, "checkPort", "ticketGate", "gate", "platform");
                }
                fallbackTitle = number;
                fallbackText = appendMissing(status, title, gate);
                if (cancelled) {
                    // An old gate or boarding cue must not survive a cancellation.
                    String state = containsAny(status, "取消", "停运", "停飞") ? status
                            : containsAny(text, "取消", "停运", "停飞") ? text : title;
                    if (!containsAny(display, "取消", "停运", "停飞") || !gate.isEmpty()) {
                        title = firstNonEmptyStr(number, state);
                        text = state;
                    }
                    if (!ums || !containsAny(left + " " + right, "取消", "停运", "停飞")
                            || !gateNumber(left + " " + right).isEmpty()) {
                        left = title;
                        right = text;
                    }
                } else {
                    if (fillRight) {
                        String details = appendMissing(firstNonEmptyStr(right, text, fallbackText), title, gate);
                        right = appendMissing(details, title, status);
                    }
                    if (fillLeft) left = appendMissing(firstNonEmptyStr(left, title), right, number);
                }
            }
            case MOVIE, PICK_UP -> {
                if (conflictingCodes(display)) return null;
                String present = WatchLiveTextFormatter.labeledCode(display);
                if (present.isEmpty() && conflictingCodes(left + " " + right)) return null;
                if (!present.isEmpty() && (conflictingCodes(display + " " + left + " " + right)
                        || differentBareCode(left, present) || differentBareCode(right, present))) {
                    left = title;
                    right = text;
                }
                boolean movie = kind == SceneKind.MOVIE;
                String code = movie ? identifier(flat, "ticketCode", "verifyCode", "pickupCode", "pickUpCode")
                        : identifier(flat, "pickupCode", "pickUpCode", "takeCode", "mealCode", "parcelCode", "orderCode", "verifyCode");
                code = firstNonEmptyStr(present, WatchLiveTextFormatter.labeledCode(left + " " + right),
                        WatchLiveTextFormatter.cleanPickupCode(code));
                if (movie) {
                    fallbackTitle = firstNonEmptyStr(firstNonEmpty(flat, "movieName", "filmName"), "电影票");
                    fallbackText = join(code, firstNonEmpty(flat, "showTime", "startTime", "statusText"));
                } else {
                    fallbackTitle = firstNonEmptyStr(firstNonEmpty(flat, "goodsName", "productName", "dishName", "itemName"),
                            merchant, "取件提醒");
                    fallbackText = join(code, firstNonEmpty(flat, "waitTime", "waitText", "statusText"));
                    if (!code.isEmpty() && !merchant.isEmpty()) pickupIdentity = PickupIdentity.structured(pkg, code, merchant);
                }
                if (!code.isEmpty() && fillRight && present.isEmpty() && !left.contains(code)) {
                    right = appendMissing(firstNonEmptyStr(right, text), left, code);
                }
            }
            case TAXI -> {
                String plate = firstNonEmpty(flat, "plateNumber", "licensePlate", "carNo", "carNumber", "plateNo");
                String currentPlate = match(PLATE, display);
                if (!currentPlate.isEmpty()) {
                    if (differentPlate(left, currentPlate)) left = title;
                    if (differentPlate(right, currentPlate)) right = text;
                    if (differentPlate(status, currentPlate)) status = "";
                }
                if (!currentPlate.isEmpty() || display.contains("车牌")
                        || PLATE.matcher(left + " " + right + " " + status).find()) plate = "";
                fallbackTitle = firstNonEmptyStr(status, fallbackTitle, left, "网约车");
                fallbackText = join(plate, status);
                if (fillRight && !plate.isEmpty() && !display.contains(plate) && !text.isEmpty()) {
                    right = appendMissing(firstNonEmptyStr(right, text), left, plate);
                }
            }
            case QUEUE -> {
                String queue = identifier(flat, "queueNo", "waitNo", "queueNumber", "tableNo");
                fallbackTitle = firstNonEmptyStr(merchant, "排队进度");
                fallbackText = join(queue.isEmpty() ? "" : "排号 " + queue,
                        identifier(flat, "waitInfo", "waitTime", "waitCount", "statusText"));
                if (fillRight && !queue.isEmpty() && !display.contains(queue))
                    right = appendMissing(firstNonEmptyStr(right, text), left, queue);
            }
            case DELIVERY -> {
                String eta = firstNonEmpty(flat, "etaText");
                if (!eta.isEmpty() && !display.contains(eta) && !status.contains(eta)
                        && !DELIVERY_ETA.matcher(display + " " + status).find()) {
                    if (text.isEmpty()) fallbackText = join(status, eta);
                    else text = join(text, eta);
                }
            }
        }
        title = firstNonEmptyStr(title, fallbackTitle, left);
        text = firstNonEmptyStr(text, fallbackText, right);
        LiveWindowPayload payload = new LiveWindowPayload(source, key, pkg, title, text, left, right,
                toSmartEdgeEvent(kind), progress, LiveWindowPayload.OP_CREATE, pickupIdentity, kind.name());
        return payload.isValidForOpenOrUpdate() ? payload : null;
    }

    private static int progress(Map<String, Object> flat) {
        int value = extractProgress(flat, "currentProgress", "totalProgress");
        if (value < 0) value = extractProgress(flat, "bigCardProgress", "bigCardProgressMax");
        if (value < 0) value = extractProgress(flat, "smallCardProgress", "smallCardProgressMax");
        if (value < 0) value = extractProgress(flat, "progress", "progressCount");
        return value >= 0 ? value : extractProgress(flat, "progressPercent", "");
    }

    private static String match(Pattern pattern, String text) {
        var match = pattern.matcher(text);
        return match.find() ? match.group(1) : "";
    }

    private static String gateNumber(String text) {
        String after = match(GATE_PATTERN, text);
        return after.isEmpty() ? match(NUMBER_BEFORE_GATE, text) : after;
    }

    private static boolean conflictsWithGate(String field, String current) {
        if (current.isEmpty()) return false;
        String other = BARE_GATE.matcher(field).matches() ? field : gateNumber(field);
        return !other.isEmpty() && !other.equalsIgnoreCase(current);
    }

    private static boolean staleGate(String field, String gate, String journey, boolean uncertain) {
        if (field.isEmpty() || field.equalsIgnoreCase(journey)) return false;
        if (uncertain && (!gateNumber(field).isEmpty() || BARE_GATE.matcher(field).matches())) return true;
        return conflictsWithGate(field, gate);
    }

    private static boolean differentBareCode(String field, String current) {
        return BARE_CODE.matcher(field).matches() && !field.equalsIgnoreCase(current);
    }

    private static boolean differentPlate(String field, String current) {
        String other = match(PLATE, field);
        return !other.isEmpty() && !other.equalsIgnoreCase(current);
    }

    private static String join(String primary, String detail) {
        return (primary + " " + detail).trim();
    }

    private static String appendMissing(String field, String other, String detail) {
        return detail.isEmpty() || field.contains(detail) || other.contains(detail) ? field : join(field, detail);
    }

    private static final List<String> DISPLAY_FIELDS = List.of(
            "title", "text", "content", "desc", "description", "statusText", "etaText", "name", "appName",
            "mainTitle", "subTitle", "mainContent", "subContent", "primaryText", "secondaryText",
            "fluidTitle", "fluidContent", "bigCardTitle", "smallCardTitle", "cardTitle",
            "bigCardDescription", "smallCardDescription", "cardDescription", "capsuleTitle",
            "capsuleContent", "capsuleContent1", "capsuleContent2", "capsuleTextLeft", "capsuleTextRight",
            "extra_title", "extra_content", "flightNo", "flightNumber", "trainNo", "trainNumber",
            "gate", "boardingGate", "checkPort", "ticketGate", "baggageBelt", "movieName", "filmName");

    private static String displayEvidence(Map<String, Object> flat) {
        StringBuilder evidence = new StringBuilder();
        for (String key : DISPLAY_FIELDS) {
            if (flat.get(key) instanceof String value) evidence.append(value).append(' ');
        }
        return evidence.toString();
    }

    private static boolean isLocalProgress(String scene, String text) {
        // Match explicit task state, not a bare word in an itinerary such as “下载登机牌”.
        return LOCAL_PROGRESS_SCENE.matcher(scene).find() || containsAny(text.toLowerCase(Locale.ROOT),
                "等待下载", "正在下载", "排队下载", "下载中", "下载进度", "下载完成", "下载失败", "暂停下载",
                "等待安装", "正在安装", "安装中", "安装进度", "安装完成", "安装失败", "应用更新", "软件更新",
                "download queued", "waiting to download", "downloading", "download complete", "installing");
    }

    private static boolean rejectDisplay(String scene, String text) {
        String s = text.toLowerCase(Locale.ROOT);
        if (LOCAL_SCENE.matcher(scene).find() || isLocalProgress(scene, text)) return true;
        if (containsAny(s, "帮我取餐", "帮取餐码", "帮忙取餐", "帮我取件", "帮忙取件", "转发的取件码")) return true;
        if (!containsAny(s, "骑手", "配送员", "外卖员")
                && containsAny(s, "已取走", "取件成功", "取餐成功", "已被取走", "已取件", "已取餐")) return true;
        if (containsAny(s, "响铃模式", "振动模式", "震动模式", "静音模式", "免打扰", "勿扰模式", "收藏", "摘录",
                "剪藏", "识屏", "小布助手", "文件传输", "文件已送达", "传输完成", "do not disturb", "ringer mode",
                "saved post", "bookmark", "已核销", "已过期", "已失效",
                "已过号", "行程结束", "行程已结束", "导航已结束", "导航结束", "结束导航", "已到达目的地")) return true;
        return (containsAny(s, "已取消", "订单取消", "行程取消", "取消成功", "已退款", "已退票")
                && !containsAny(s, "航班", "列车", "车次") && !FLIGHT_SCENE.matcher(scene).find()
                && !TRAIN_SCENE.matcher(scene).find());
    }

    /** Classify the task, independently of the layout used to render it. */
    private static SceneKind classifyScene(String scene, String packageName, String text, Map<String, Object> flat) {
        if (isExcludedPackage(packageName) || rejectDisplay(scene, text)) return null;
        if (NavigationText.isMapPackage(packageName) && NavigationText.isNoise(text)) return null;
        if (NavigationText.matches(scene, packageName, text)) return SceneKind.NAVIGATION;
        String context = text.toLowerCase(Locale.ROOT);
        boolean flight = !firstNonEmpty(flat, "flightNo", "flightNumber").isEmpty() || FLIGHT_NO_PATTERN.matcher(text).find();
        boolean train = !firstNonEmpty(flat, "trainNo", "trainNumber").isEmpty() || TRAIN_NO_PATTERN.matcher(text).find();
        boolean flightScene = FLIGHT_SCENE.matcher(scene).find();
        boolean trainScene = TRAIN_SCENE.matcher(scene).find();
        boolean airport = containsAny(context, "航班", "登机", "值机", "航站楼", "行李转盘", "行李盘", "起飞", "降落");
        boolean rail = containsAny(context, "检票", "候车", "发车", "站台", "高铁", "动车", "列车", "车次");
        boolean gate = !identifier(flat, "gate", "boardingGate", "checkPort", "ticketGate", "platform", "baggageBelt").isEmpty()
                || !gateNumber(text).isEmpty();
        boolean state = gate || containsAny(context, "登机中", "登机口", "正在登机", "即将登机", "开始登机", "起飞", "已降落",
                "已到达", "值机", "检票", "发车", "候车", "站台", "取消", "停运", "延误", "晚点", "改签", "行李转盘", "行李盘",
                "到站", "正点", "准点", "预计", "已出发", "已开车") || CLOCK_TEXT.matcher(text).find();
        if (state && (flight && (airport || flightScene || !firstNonEmpty(flat, "flightNo", "flightNumber").isEmpty())
                || flightScene && gate)) return SceneKind.FLIGHT;
        if (state && (train && (rail || trainScene || !firstNonEmpty(flat, "trainNo", "trainNumber").isEmpty())
                || trainScene && gate)) return SceneKind.TRAIN;

        boolean game = packageName != null && GAME_FLASHBACK_PACKAGES.contains(packageName.trim().toLowerCase(Locale.ROOT));
        if (game && !flight && !flightScene && !trainScene && !containsAny(context, "航班", "登机", "机票")
                && (containsAny(context, "复活", "起飞", "跳伞", "航线准备", "revived")
                || GAME_FLASHBACK_SCENE.matcher(scene).find() && extractCountdownSecondsField(flat) >= 0
                || readNumber(flat, "reviveTime") != null || readNumber(flat, "reviveSeconds") != null)) {
            return SceneKind.GAME_FLASHBACK;
        }

        boolean code = !WatchLiveTextFormatter.labeledCode(text).isEmpty();
        boolean movie = MOVIE_SCENE.matcher(scene).find() || !firstNonEmpty(flat, "movieName", "filmName").isEmpty()
                || containsAny(context, "电影票", "电影", "影院", "放映厅", "取票码");
        if (movie && (!identifier(flat, "ticketCode", "verifyCode", "pickupCode", "showTime", "startTime").isEmpty()
                || code && context.contains("取票码") || containsAny(context, "即将开场", "即将开始", "即将放映")
                || CLOCK_TEXT.matcher(text).find() && context.contains("放映厅"))) return SceneKind.MOVIE;

        boolean rider = containsAny(context, "骑手", "配送员", "外卖员");
        if (rider && containsAny(context, "取餐", "取货", "等餐", "到店", "备餐", "已取走")) return SceneKind.DELIVERY;
        if (!identifier(flat, "pickupCode", "pickUpCode", "takeCode", "mealCode", "parcelCode").isEmpty()
                || PICKUP_SCENE.matcher(scene).find() && !identifier(flat, "orderCode", "verifyCode").isEmpty()
                || code && !context.contains("取票码")
                || containsAny(context, "请取餐", "等待取餐", "待取餐", "可取餐", "待取件", "请取件", "可取件", "ready for pickup")) {
            return SceneKind.PICK_UP;
        }
        boolean progress = containsAny(context, "分钟", "公里", "已接单", "即将到达", "已到达", "预计", "已抵达", "还需");
        boolean plate = !firstNonEmpty(flat, "plateNumber", "licensePlate", "carNo", "carNumber", "plateNo").isEmpty();
        if (TAXI_SCENE.matcher(scene).find() && (progress || plate || containsAny(context, "行程已开始", "行程中"))
                || progress && containsAny(context, "打车", "网约车", "专车", "司机")
                || containsAny(context, "司机已", "司机距", "司机正", "司机即将", "司机还有", "司机接单",
                        "正在叫车", "等待上车", "请上车", "正在接驾", "接驾中", "driver is arriving",
                        "driver has arrived", "driver is on the way")
                || plate && containsAny(context, "司机", "接驾", "上车", "网约车")) return SceneKind.TAXI;

        boolean queueNumber = !identifier(flat, "queueNo", "waitNo", "queueNumber").isEmpty();
        boolean merchant = !firstNonEmpty(flat, "merchantName", "shopName").isEmpty();
        boolean waiting = containsAny(context, "等位", "候位", "等待叫号", "前方还有", "前面还有", "前方等待", "叫号", "排队中",
                "排队号", "排号", "queue number");
        if (queueNumber && (merchant || waiting || QUEUE_SCENE.matcher(scene).find())
                || waiting && (merchant || containsAny(context, "餐厅", "餐饮", "火锅", "门店"))) return SceneKind.QUEUE;

        if (containsAny(context, "外卖优惠券", "领取优惠券", "下单立享", "立即下单", "下单预计")) return null;
        boolean deliveryScene = DELIVERY_SCENE.matcher(scene).find();
        boolean delivery = deliveryScene || containsAny(context, "外卖", "骑手", "配送", "快递", "派件", "订单");
        if (DELIVERY_ETA.matcher(text).find() || containsAny(context, "商家备餐中", "商家正在制作", "等待商家接单")
                || deliveryScene && CLOCK_TEXT.matcher(firstNonEmpty(flat, "etaText")).find()
                || delivery && (progress || DeliveryStage.of(text) > 0 || containsAny(context, "已送达", "已签收", "送达中", "派送中"))
                || containsAny(context, "骑手已", "骑手正", "骑手距", "骑手即将", "骑手接单", "配送中", "正在配送", "预计送达",
                        "正在派送", "正在备餐", "商家已接单", "正在派件", "派件中", "快递派送", "快递员正", "快递员已",
                        "快递即将送达", "out for delivery", "order is on the way", "order is being prepared")) return SceneKind.DELIVERY;
        return null;
    }

    private static String toSmartEdgeEvent(SceneKind kind) {
        return switch (kind) {
            case DELIVERY -> LiveWindowPayload.EVENT_DELIVERY;
            case TAXI, FLIGHT, TRAIN -> LiveWindowPayload.EVENT_TAXI;
            case QUEUE, GAME_FLASHBACK, NAVIGATION -> LiveWindowPayload.EVENT_QUEUE;
            case PICK_UP, MOVIE -> LiveWindowPayload.EVENT_PICK_UP;
        };
    }

    private static String withGameFlashbackPrefix(String stableKey) {
        if (stableKey == null || stableKey.isEmpty()) return "";
        return stableKey.startsWith(LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX)
                ? stableKey
                : LiveWindowPayload.GAME_FLASHBACK_KEY_PREFIX + stableKey;
    }

    private static int extractCountdownSecondsField(Map<String, Object> flat) {
        if (flat == null || flat.isEmpty()) return -1;
        for (String key : List.of("reviveTime", "reviveSeconds", "countdown", "countdownSeconds", "remainTime", "leftTime", "remainSec")) {
            Double val = readNumber(flat, key);
            if (val != null && val >= 0 && val <= 600) return (int) Math.round(val);
        }
        return -1;
    }

    private static LiveWindowPayload buildGameFlashbackPayload(
            String source, String stableKey, String packageName,
            String rawTitle, String rawText, String rawCapTitle, String rawCapContent, int progress) {
        String action = GameReviveCoordinator.inferActionLabel(rawTitle, rawText, rawCapTitle, rawCapContent);
        String title = firstNonEmptyStr(rawTitle, rawCapTitle, action);
        String text = firstNonEmptyStr(rawText, rawCapContent, rawTitle);
        LiveWindowPayload payload = new LiveWindowPayload(
                source, stableKey, packageName, title, text, rawCapTitle, rawCapContent,
                LiveWindowPayload.EVENT_QUEUE, progress, LiveWindowPayload.OP_CREATE);
        return payload.isValidForOpenOrUpdate() ? payload : null;
    }

    private static boolean containsAny(String text, String... phrases) {
        for (String phrase : phrases) {
            if (text.contains(phrase)) return true;
        }
        return false;
    }

    private static String identifier(Map<String, Object> flat, String... keys) {
        for (String key : keys) {
            Object value = flat.get(key);
            if (value instanceof Number number) return number.toString();
            String id = firstNonEmpty(flat, key);
            if (!id.isEmpty()) return id;
        }
        return "";
    }

    private static String buildDecisionStableKey(long serviceId, String serviceInstanceId, String pkg) {
        String inst = serviceInstanceId == null ? "" : serviceInstanceId.trim();
        if (serviceId > 0) {
            return "ums:" + serviceId + ":" + (inst.isEmpty() ? "default" : inst);
        }
        return "ums:pkg:" + DeliveryIdentity.digest(pkg + "\0" + (inst.isEmpty() ? "default" : inst));
    }

    private static String pickDisplayPackage(String launchPkg, String hostPkg) {
        if (isConcretePackage(launchPkg)) return launchPkg.trim();
        if (isConcretePackage(hostPkg)) return hostPkg.trim();
        if (isValidPackage(launchPkg)) return launchPkg.trim();
        if (isValidPackage(hostPkg)) return hostPkg.trim();
        return LiveWindowPayload.DEFAULT_PACKAGE;
    }

    public static boolean isConcretePackage(String pkg) {
        return isValidPackage(pkg) && !GENERIC_HOST_PACKAGES.contains(pkg.trim().toLowerCase(Locale.US));
    }

    private static boolean isValidPackage(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        return trimmed.length() <= 96 && trimmed.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");
    }

    private static int extractProgress(Map<String, Object> flat, String valueKey, String maxKey) {
        Double val = readNumber(flat, valueKey);
        if (val == null || val < 0) return -1;
        Double max = nonEmpty(maxKey) ? readNumber(flat, maxKey) : null;
        if (max != null && max > 0) {
            if (max <= 1.0 && val <= 1.0) {
                return clampPct((int) Math.round(val * 100.0));
            }
            if (val <= max) {
                return clampPct((int) Math.round((val * 100.0) / max));
            }
        }
        if (val <= 1.0 && valueKey.toLowerCase(Locale.US).contains("ratio")) {
            return clampPct((int) Math.round(val * 100.0));
        }
        if (val <= 100.0) {
            return clampPct((int) Math.round(val));
        }
        return -1;
    }

    private static int clampPct(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static Double readNumber(Map<String, Object> flat, String key) {
        if (!nonEmpty(key)) return null;
        Object raw = flat.get(key);
        if (raw instanceof Number n) return n.doubleValue();
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.endsWith("%")) trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
            if (trimmed.isEmpty()) return null;
            try { return Double.parseDouble(trimmed); }
            catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static long parseLongField(Map<String, Object> flat, String... keys) {
        for (String k : keys) {
            Double d = readNumber(flat, k);
            if (d != null && d > 0) return d.longValue();
        }
        return -1L;
    }

    private static String firstNonEmpty(Map<String, Object> flat, String... keys) {
        for (String k : keys) {
            Object raw = flat.get(k);
            if (raw instanceof String s) {
                String trimmed = s.trim();
                if (!trimmed.isEmpty() && !looksLikeJsonContainer(trimmed) && !"null".equalsIgnoreCase(trimmed)) {
                    return trimmed;
                }
            }
        }
        return "";
    }

    private static String firstNonEmptyStr(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static boolean looksLikeJsonContainer(String s) {
        return (s.startsWith("{") && s.endsWith("}")) || (s.startsWith("[") && s.endsWith("]"));
    }

    private static void flattenJson(String raw, Map<String, Object> out, int depth) {
        if (raw == null || raw.isEmpty() || depth > 4) return;
        String trimmed = raw.trim();
        if (!looksLikeJsonContainer(trimmed)) return;
        Object parsed = SimpleJson.parse(trimmed);
        flattenObject(parsed, out, depth);
    }

    @SuppressWarnings("unchecked")
    private static void flattenObject(Object node, Map<String, Object> out, int depth) {
        if (node == null || depth > 5) return;
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) continue;
                Object value = entry.getValue();
                if (value instanceof String text && !text.isBlank() && !looksLikeJsonContainer(text.trim()))
                    out.putIfAbsent(key, text.trim());
                else if (value instanceof Number || value instanceof Boolean) out.putIfAbsent(key, value);
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) continue;
                Object val = entry.getValue();
                if (val == null) continue;
                if (val instanceof String s) {
                    String st = s.trim();
                    if (depth < 4 && looksLikeJsonContainer(st)) {
                        flattenJson(st, out, depth + 1);
                    } else if (!st.isEmpty()) {
                        out.putIfAbsent(key, st);
                    }
                } else if (val instanceof Map<?, ?> || val instanceof List<?>) {
                    flattenObject(val, out, depth + 1);
                } else {
                    out.putIfAbsent(key, val);
                }
            }
        } else if (node instanceof List<?> list) {
            int limit = Math.min(list.size(), 8);
            for (int i = 0; i < limit; i++) {
                flattenObject(list.get(i), out, depth + 1);
            }
        }
    }

    private static boolean nonEmpty(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
