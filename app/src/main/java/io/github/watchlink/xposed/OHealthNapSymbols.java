package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.*;
import java.io.BufferedInputStream;
import java.util.*;
import java.util.zip.ZipFile;

/** OPPO Health 6.11.11, classes15.dex. Resolve the segmented day card and its read-only intervals. */
final class OHealthNapSymbols {
    static final String DAY = "com.heytap.health.sleep.bean.SleepDayBean";
    private static final String DAY_TYPE = "L" + DAY.replace('.', '/') + ";";
    private static final String UNIT = "Lcom/heytap/health/core/widget/charts/data/SleepUnitData;";
    private static final Set<String> KEYS = Set.of("callback", "visible", "style", "start", "end");

    static Map<String, String> resolve(ApkSymbolCache cache, String[] paths) {
        String fingerprint = ApkSymbolCache.fingerprint("nap-v2", paths);
        var saved = cache.read(fingerprint);
        if (valid(saved)) return saved;
        var found = scan(paths);
        if (!found.isEmpty()) cache.write(fingerprint, found);
        return found;
    }

    static Class<?> hostType(String name, ClassLoader application, ClassLoader defining)
            throws ClassNotFoundException {
        Class<?> cls = Class.forName(name, false, application);
        if (defining == null || cls.getClassLoader() != defining || Class.forName(name, false, defining) != cls)
            throw new ClassNotFoundException("NAP_CLASSLOADER");
        return cls;
    }

    static boolean valid(Map<String, String> fields) {
        if (!fields.keySet().equals(KEYS)) return false;
        for (String value : fields.values()) {
            if (value == null || !value.matches("[a-zA-Z0-9_.$]+#[a-zA-Z0-9_$]+")) return false;
        }
        return sameOwner(fields, "visible", "style") && sameOwner(fields, "start", "end")
                && !fields.get("start").equals(fields.get("end"));
    }

    private static boolean sameOwner(Map<String, String> fields, String a, String b) {
        String first = fields.get(a);
        return fields.get(b).startsWith(first.substring(0, first.indexOf('#') + 1));
    }

    static Map<String, String> scan(String... paths) {
        List<Map<String, String>> cards = new ArrayList<>(), beans = new ArrayList<>();
        try {
            for (String path : paths) try (ZipFile zip = new ZipFile(path)) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
                    try (var in = new BufferedInputStream(zip.getInputStream(entry))) {
                        for (var cls : DexBackedDexFile.fromInputStream(null, in).getClasses()) {
                            boolean model = false, layout = false;
                            var bounds = new HashMap<String, String>();
                            var callbacks = new ArrayList<Map<String, String>>();
                            for (Method m : cls.getVirtualMethods()) {
                                boolean day = m.getReturnType().equals("V") && m.getParameterTypes().equals(List.of(DAY_TYPE));
                                boolean getter = m.getParameterTypes().isEmpty() && m.getReturnType().equals("J");
                                boolean text = m.getName().equals("toString") && m.getParameterTypes().isEmpty();
                                boolean resource = m.getParameterTypes().isEmpty() && m.getReturnType().equals("I");
                                if (!(day || getter || text || resource) || m.getImplementation() == null) continue;
                                boolean timestamp = false, duration = false;
                                Set<String> calls = new HashSet<>(), flags = new HashSet<>(), styles = new HashSet<>();
                                for (var op : m.getImplementation().getInstructions()) {
                                    if (!(op instanceof ReferenceInstruction ref)) continue;
                                    if (text && ref.getReference() instanceof StringReference s) {
                                        model |= s.getString().equals("SleepFrgBean{date=");
                                    } else if (ref.getReference() instanceof FieldReference f) {
                                        if (resource && f.getDefiningClass().equals("Lcom/heytap/health/sleep/R$layout;")
                                                && f.getName().equals("health_sleep_day_segment_view")) layout = true;
                                        if (day && op.getOpcode() == Opcode.IPUT_BOOLEAN)
                                            flags.add(name(f.getDefiningClass()) + "#" + f.getName());
                                    } else if (ref.getReference() instanceof MethodReference call && call.getParameterTypes().isEmpty()) {
                                        if (day && call.getDefiningClass().equals(DAY_TYPE)
                                                && call.getReturnType().equals("Ljava/util/List;")) calls.add(call.getName());
                                        if (day && call.getReturnType().equals("V"))
                                            styles.add(name(call.getDefiningClass()) + "#" + call.getName());
                                        if (getter && call.getDefiningClass().equals(UNIT) && call.getReturnType().equals("J")) {
                                            timestamp |= call.getName().equals("getTimestamp");
                                            duration |= call.getName().equals("getDuration");
                                        }
                                    }
                                }
                                String symbol = name(cls.getType()) + "#" + m.getName();
                                if (timestamp && bounds.put(duration ? "end" : "start", symbol) != null)
                                    bounds.put("ambiguous", symbol);
                                if (day && calls.containsAll(Set.of("getSleepFrgBeanList", "getSleepFrgBeanList2"))
                                        && flags.size() == 1) {
                                    String flag = flags.iterator().next();
                                    styles.removeIf(s -> !s.startsWith(flag.substring(0, flag.indexOf('#') + 1)));
                                    if (styles.size() == 1) callbacks.add(Map.of("callback", symbol, "visible", flag,
                                            "style", styles.iterator().next()));
                                }
                            }
                            if (layout) cards.addAll(callbacks);
                            if (model && bounds.size() == 2 && bounds.containsKey("end") && bounds.containsKey("start"))
                                beans.add(bounds);
                        }
                    }
                }
            }
        } catch (Exception unreadable) { return Map.of(); }
        if (cards.size() != 1 || beans.size() != 1) return Map.of();
        var result = new HashMap<>(cards.get(0));
        result.putAll(beans.get(0));
        return valid(result) ? Map.copyOf(result) : Map.of();
    }

    private static String name(String type) { return type.substring(1, type.length() - 1).replace('/', '.'); }
}
