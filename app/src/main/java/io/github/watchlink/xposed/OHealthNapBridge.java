package io.github.watchlink.xposed;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.healthsync.HealthSyncConfig;
import io.github.watchlink.healthsync.HostDatabase;
import io.github.watchlink.healthsync.UnstagedNap;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** OPPO Health 6.11.11 main process. Append host-styled rows without fabricating stage models. */
@RequiresApi(34)
final class OHealthNapBridge implements AutoCloseable {
    private final XposedInterface module;
    private final ClassLoader applicationLoader;
    private ClassLoader definingLoader;
    private final Context app;
    private final SharedPreferences prefs;
    private final OHealthUiBridge owner;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), r -> {
                Thread t = new Thread(r, "WatchLink-naps");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private final List<XposedInterface.HookHandle> hooks = new ArrayList<>();
    private final Map<Object, Object> bindings = new WeakHashMap<>();
    private final Map<Object, Projection> projections = new LinkedHashMap<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (p, key) -> {
        if (key == null || HealthSyncConfig.ENABLED.equals(key) || HealthSyncConfig.SLEEP.equals(key))
            main.post(this::restoreAll);
    };
    private Field visible;
    private Method start, end, style;
    private boolean listening;
    private volatile boolean closed;
    private volatile String projectedAccount = "";
    private String phase = "NAP_SYMBOLS";
    private RowLayout rowLayout; // Resolved by the single worker for this host instance.

    private record RowLayout(int layout, int time, int minutes, int[] hidden) {}
    private record Projection(LinearLayout root, View nativePanel, int nativeVisibility, View extra, boolean shown) {}

    OHealthNapBridge(XposedInterface module, ClassLoader loader, Context app, SharedPreferences prefs, OHealthUiBridge owner) {
        this.module = module;
        this.applicationLoader = loader;
        this.app = app;
        this.prefs = prefs;
        this.owner = owner;
        worker.allowCoreThreadTimeOut(true);
    }

    private boolean enabled() {
        return !closed && HealthSyncConfig.option(prefs, HealthSyncConfig.ENABLED, false)
                && HealthSyncConfig.option(prefs, HealthSyncConfig.SLEEP, false);
    }

    void install(String[] sources, Method accountGetter) throws Exception {
        var symbols = OHealthNapSymbols.resolve(new ApkSymbolCache(app, "ohealth_naps"), sources);
        if (!OHealthNapSymbols.valid(symbols)) throw new IllegalStateException("NAP_CONTRACT_UNAVAILABLE");
        phase = "NAP_BINDING";
        // The Application can supply a delegating loader. Anchor every target to the
        // loader defining SleepDayBean and require the same class through both routes.
        Class<?> dayType = Class.forName(OHealthNapSymbols.DAY, false, applicationLoader);
        definingLoader = dayType.getClassLoader();
        if (definingLoader == null || host(OHealthNapSymbols.DAY) != dayType)
            throw new ClassNotFoundException("NAP_DAY_OWNER");
        Method bind = method(symbols.get("callback"), void.class, dayType);
        String[] flag = symbols.get("visible").split("#");
        visible = host(flag[0]).getDeclaredField(flag[1]);
        visible.setAccessible(true);
        style = method(symbols.get("style"), void.class);
        start = method(symbols.get("start"), long.class);
        end = method(symbols.get("end"), long.class);
        if (visible.getType() != boolean.class || Modifier.isStatic(visible.getModifiers())
                || !visible.getDeclaringClass().isAssignableFrom(bind.getDeclaringClass())
                || accountGetter.getDeclaringClass().getClassLoader() != definingLoader)
            throw new IllegalStateException("NAP_HOST_CONTRACT");

        phase = "NAP_ACCOUNT";
        hooks.add(HealthSyncHooks.hook(module, accountGetter, "healthsync.nap.account").intercept(chain -> {
            Object result = chain.proceed();
            String expected = projectedAccount;
            if (!expected.isEmpty()) {
                try {
                    if (!expected.equals(result == null ? null : HostDatabase.call(result, "getSsoid")))
                        main.post(this::restoreAll);
                } catch (Exception ignored) { main.post(this::restoreAll); }
            }
            return result;
        }));
        phase = "NAP_CARD";
        hooks.add(HealthSyncHooks.hook(module, bind, "healthsync.nap.card").intercept(chain -> {
            Object card = chain.getThisObject();
            bindings.remove(card);
            restore(card);
            Object result = chain.proceed();
            try {
                if (enabled() && !owner.family(card)) capture(card, chain.getArg(0));
            } catch (Exception | LinkageError error) { failed("CAPTURE", error); }
            return result;
        }));
        phase = "NAP_PREFS";
        prefs.registerOnSharedPreferenceChangeListener(listener);
        listening = true;
        ProbeLog.info("HEALTH_SYNC_NAP_UI_READY");
    }

    void unavailable(Throwable error) {
        ProbeLog.failure("HEALTH_SYNC_NAP_UI_UNAVAILABLE operation=" + phase, error);
        close();
    }

    private void capture(Object card, Object day) throws Exception {
        // j60.k0.m may bind during inflation. View.post also waits for the first attachment.
        View list = owner.find(card, "rv_analyze");
        if (list == null) return;
        long date = number(day, "getCurDayEndTime");
        if (date <= 0) return;
        String account = owner.account();
        var intervals = OHealthNapIntervals.read(visible.getBoolean(card), day, start, end);
        Object token = new Object();
        bindings.put(card, token);
        worker.execute(() -> {
            try {
                List<UnstagedNap> naps = intervals.missing(load(date, account));
                if (naps.isEmpty() || naps.size() > 32 || closed) return;
                RowLayout layout = rowLayout();
                list.post(() -> {
                    if (closed || bindings.get(card) != token || !list.isAttachedToWindow()) return;
                    try {
                        if (enabled() && !owner.family(card) && account.equals(owner.account())
                                && owner.find(card, "rv_analyze") == list && date == number(day, "getCurDayEndTime"))
                            apply(card, list, account, naps, layout);
                    } catch (Exception | LinkageError error) {
                        restore(card);
                        failed("BIND", error);
                    }
                });
            } catch (Exception | LinkageError error) { failed("READ", error); }
        });
    }

    private List<UnstagedNap> load(long date, String account) throws Exception {
        if (!enabled() || !account.equals(owner.account())) return List.of();
        Object day = null;
        for (Object row : owner.read(1052, date, date, account)) {
            Object device = HostDatabase.call(row, "getDeviceUniqueId");
            if (device instanceof String s && s.matches("WatchLink:[0-9a-f]{64}")
                    && account.equals(HostDatabase.call(row, "getSsoid"))) {
                if (day != null) throw new IllegalStateException("SLEEP_DAY_AMBIGUOUS");
                day = row;
            }
        }
        if (day == null || !account.equals(owner.account())) return List.of();
        List<UnstagedNap> naps = new ArrayList<>();
        for (Object part : (List<?>) HostDatabase.call(day, "getSleepDayFrgDataList")) {
            long duration = number(part, "getTotalSleepTime");
            if (duration > 0 && duration <= 1440 && number(part, "getTotalDeepSleepTime") == 0
                    && number(part, "getTotalLightlySleepTime") == 0 && number(part, "getTotalREMSleepTime") == 0)
                naps.add(new UnstagedNap(number(part, "getSleepInTime"), number(part, "getSleepOutTime"), (int) duration));
        }
        return naps;
    }

    private RowLayout rowLayout() {
        if (rowLayout == null) {
            rowLayout = new RowLayout(resourceId("health_sleep_analyze_item", "layout"),
                    resourceId("tv_sleep_frg_time", "id"), resourceId("tv_nap_sleep_time_value", "id"),
                    new int[]{resourceId("rl_deep_sleep_time", "id"), resourceId("rl_light_sleep_time", "id"),
                            resourceId("rl_rem_sleep_time", "id"), resourceId("rl_wake_sleep_time", "id"),
                            resourceId("ic_sleep_frg", "id"), resourceId("viewMarginTop", "id")});
        }
        return rowLayout;
    }

    private int resourceId(String name, String type) {
        int id = app.getResources().getIdentifier(name, type, app.getPackageName());
        if (id == 0) throw new IllegalStateException("NAP_ROW_LAYOUT");
        return id;
    }

    private void apply(Object card, View list, String account, List<UnstagedNap> naps, RowLayout layout) throws Exception {
        // health_sleep_day_segment_view has a vertical root with the native panel as its only child.
        if (!(list.getParent() instanceof ViewGroup panel) || !(panel.getParent() instanceof LinearLayout root)
                || root.getOrientation() != LinearLayout.VERTICAL || root.getChildCount() != 1
                || root.getChildAt(0) != panel || !(panel.getLayoutParams() instanceof LinearLayout.LayoutParams params))
            throw new IllegalStateException("NAP_CARD_LAYOUT");
        Context context = list.getContext();
        LinearLayout extra = new LinearLayout(context);
        extra.setOrientation(LinearLayout.VERTICAL);
        extra.setLayoutParams(new LinearLayout.LayoutParams(params));
        var background = panel.getBackground();
        if (background != null && background.getConstantState() != null)
            extra.setBackground(background.getConstantState().newDrawable(context.getResources(), context.getTheme()).mutate());
        extra.setPaddingRelative(panel.getPaddingStart(), panel.getPaddingTop(), panel.getPaddingEnd(), panel.getPaddingBottom());
        LayoutInflater inflater = LayoutInflater.from(context);
        for (UnstagedNap nap : naps) {
            View row = inflater.inflate(layout.layout(), extra, false);
            paintRow(row, nap, layout);
            extra.addView(row);
        }
        if (!projectedAccount.isEmpty() && !account.equals(projectedAccount)) restoreAll();
        while (projections.size() >= 8) restore(projections.keySet().iterator().next());
        boolean shown = visible.getBoolean(card);
        projections.put(card, new Projection(root, panel, panel.getVisibility(), extra, shown));
        projectedAccount = account;
        root.addView(extra);
        if (!shown) {
            // When the original card is hidden its adapter may contain another day's rows.
            panel.setVisibility(View.GONE);
            visible.setBoolean(card, true);
            style.invoke(card);
        }
        ProbeLog.info("HEALTH_SYNC_NAP_UI_VISIBLE");
    }

    private void paintRow(View row, UnstagedNap nap, RowLayout layout) {
        TextView label = row.findViewById(layout.time());
        TextView value = row.findViewById(layout.minutes());
        if (label == null || value == null) throw new IllegalStateException("NAP_ROW_LAYOUT");
        label.setText(time(nap.start()) + "–" + time(nap.end()) + " · 未分期");
        value.setText(nap.minutes() + " 分钟");
        // The layout is inflated fresh. No native stage-detail click handler is attached.
        for (int id : layout.hidden()) {
            View view = row.findViewById(id);
            if (view == null) throw new IllegalStateException("NAP_ROW_LAYOUT");
            view.setVisibility(View.GONE);
        }
    }

    private void restore(Object card) {
        Projection projection = projections.remove(card);
        if (projection == null) return;
        if (projections.isEmpty()) projectedAccount = "";
        try {
            projection.root.removeView(projection.extra);
            if (!projection.shown) {
                projection.nativePanel.setVisibility(projection.nativeVisibility);
                visible.setBoolean(card, false);
                style.invoke(card);
            }
        } catch (Exception | LinkageError error) { failed("RESTORE", error); }
    }

    private void restoreAll() {
        bindings.clear();
        for (Object card : new ArrayList<>(projections.keySet())) restore(card);
    }

    private Class<?> host(String name) throws Exception {
        return OHealthNapSymbols.hostType(name, applicationLoader, definingLoader);
    }

    private Method method(String symbol, Class<?> result, Class<?>... args) throws Exception {
        String[] parts = symbol.split("#");
        Method method = host(parts[0]).getDeclaredMethod(parts[1], args);
        if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers()))
            throw new NoSuchMethodException("NAP_METHOD_CONTRACT");
        method.setAccessible(true);
        return method;
    }

    private static long number(Object row, String method) throws Exception {
        return ((Number) HostDatabase.call(row, method)).longValue();
    }

    private static String time(long ms) {
        return DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()));
    }

    private static void failed(String stage, Throwable error) {
        ProbeLog.failure("HEALTH_SYNC_NAP_UI_" + stage + "_FAILED", error);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (listening) {
            try { prefs.unregisterOnSharedPreferenceChangeListener(listener); }
            catch (RuntimeException error) { failed("RESTORE", error); }
        }
        worker.shutdownNow();
        main.post(this::restoreAll);
        for (var hook : hooks) {
            try { hook.unhook(); }
            catch (RuntimeException error) { failed("RESTORE", error); }
        }
        hooks.clear();
    }
}
