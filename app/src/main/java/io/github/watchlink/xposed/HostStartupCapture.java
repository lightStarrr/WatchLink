package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.TargetProfile;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/** Early read-only capture for the verified Calendar, Clock, UMS and Health entry points.
 * Obfuscated fast candidates are never consumed until the full resolver confirms the same Method. */
@RequiresApi(34)
final class HostStartupCapture {
    record Event(Method method, Object owner, Object[] args, long at, long elapsed) {}
    private final XposedInterface module;
    private final ClassLoader loader;
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final StartupEventBuffer<String, Event> events = new StartupEventBuffer<>(24, 15_000);
    private Method primary, secondary;
    private volatile Object timerView, timerSound, calendarLock;
    private volatile boolean closed;
    private volatile java.util.function.BooleanSupplier captureEnabled = () -> true;
    void captureWhen(java.util.function.BooleanSupplier enabled) { captureEnabled = enabled; }

    private HostStartupCapture(XposedInterface module, ClassLoader loader) { this.module = module; this.loader = loader; }
    static HostStartupCapture install(XposedInterface module, ClassLoader loader, TargetProfile profile) {
        HostStartupCapture capture = new HostStartupCapture(module, loader);
        try {
            switch (profile) {
                case CALENDAR -> capture.calendar();
                case CLOCK -> capture.timer();
                case UMS -> capture.ums();
                case HEALTH -> capture.sleep();
                default -> { return null; }
            }
            ProbeLog.info("HOST_STARTUP_CAPTURE_READY source=" + profile);
            return capture;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            capture.close();
            ProbeLog.failure("HOST_STARTUP_CAPTURE_UNAVAILABLE source=" + profile, failure);
            return null;
        }
    }
    private Class<?> type(String name) throws ClassNotFoundException {
        Class<?> type = Class.forName(name, false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException("Startup defining loader");
        return type;
    }
    private interface Capture { void accept(Object owner, Object[] args, Object result, long at, long elapsed) throws Exception; }
    private void observe(Method method, String id, Capture capture) {
        var builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
        handles.add(builder.intercept(chain -> {
            long at = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
            Object result = chain.proceed();
            if (!closed) {
                try { capture.accept(chain.getThisObject(), chain.getArgs().toArray(), result, at, elapsed); }
                catch (Exception | LinkageError failure) { ProbeLog.failure("HOST_STARTUP_CAPTURE_FAILED", failure); }
            }
            return result;
        }));
    }
    private void emit(String key, Method method, Object owner, Object[] args, long at, long elapsed) {
        events.put(key, new Event(method, owner, args, at, elapsed), at, elapsed);
    }
    private void remove(String key, long at, long elapsed) { events.put(key, null, at, elapsed); }

    private void calendar() throws ReflectiveOperationException {
        try {
            Class<?> controller = type("m9.k");
            primary = controller.getDeclaredMethod("t", Context.class, type("m9.c"), type("m9.k$c"), type("m9.d"));
            secondary = controller.getDeclaredMethod("w", boolean.class);
            if (!Modifier.isStatic(primary.getModifiers()) || primary.getReturnType() != boolean.class)
                throw new NoSuchMethodException("Calendar startup shape");
            observe(primary, "calendar.early.show", (owner, args, result, at, elapsed) -> {
                if (Boolean.TRUE.equals(result) && args[1] != null) emit("ring", primary, owner, args, at, elapsed);
            });
        } catch (ClassNotFoundException | NoSuchMethodException inlined) {
            // 17.9.0. The full DEX resolver must confirm both hooks and the posted record before use.
            primary = type(CalendarSymbolResolver.FORCE_ALERT_SERVICE)
                    .getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class);
            secondary = type("vu2").getDeclaredMethod("f", boolean.class);
            if (Modifier.isStatic(primary.getModifiers()) || primary.getReturnType() != int.class)
                throw new NoSuchMethodException("Calendar service shape");
            observe(primary, "calendar.early.service", (owner, args, result, at, elapsed) -> {
                Object info = CalendarPostedAlert.info(args[0]);
                // A later deferred command must not replace the accepted one in the startup buffer.
                if (info != null) emit("service:" + java.util.UUID.randomUUID(), primary, null,
                        new Object[]{info}, at, elapsed);
            });
        }
        if (!Modifier.isStatic(secondary.getModifiers()) || secondary.getReturnType() != void.class)
            throw new NoSuchMethodException("Calendar stop shape");
        observe(secondary, "calendar.early.stop", (owner, args, result, at, elapsed) -> {
            if (Boolean.FALSE.equals(args[0])) remove("ring", at, elapsed);
        });
        Class<?> lock = type(CalendarSymbolResolver.LOCK_SCREEN);
        observe(lock.getDeclaredMethod("onCreate", Bundle.class), "calendar.early.lock.create",
                (owner, args, result, at, elapsed) -> { calendarLock = owner; emit("lock", null, owner, new Object[0], at, elapsed); });
        observe(lock.getDeclaredMethod("onDestroy"), "calendar.early.lock.destroy",
                (owner, args, result, at, elapsed) -> {
                    if (calendarLock == owner) { calendarLock = null; remove("lock", at, elapsed); }
                });
    }

    static Method unique(Class<?> type, Class<?> returns, boolean isStatic, Class<?>... args) {
        Method found = null;
        for (Method m : type.getDeclaredMethods()) {
            if (m.isSynthetic() || m.getReturnType() != returns || Modifier.isStatic(m.getModifiers()) != isStatic
                    || !java.util.Arrays.equals(m.getParameterTypes(), args)) continue;
            if (found != null) return null;
            found = m;
        }
        return found;
    }
    static Method timerShow(Class<?> view) {
        Method show = unique(view, void.class, false, view, Intent.class, String.class, String.class);
        if (show == null) {
            try { show = view.getDeclaredMethod("v", Context.class, Intent.class); }
            catch (NoSuchMethodException renamed) { show = unique(view, void.class, false, Context.class, Intent.class); }
        }
        return show != null && show.getReturnType() == void.class && !Modifier.isStatic(show.getModifiers())
                && Modifier.isPublic(show.getModifiers()) ? show : null;
    }

    private void timer() throws ReflectiveOperationException {
        Class<?> view = type(ClockTimerSymbolResolver.VIEW), sound = type(ClockTimerSymbolResolver.KLAXON);
        primary = timerShow(view);
        if (primary == null) throw new NoSuchMethodException("Timer show shape");
        observe(primary, "timer.early.show", (owner, args, result, at, elapsed) -> {
            if (!(args[1] instanceof Intent intent) || !"start_timer_action".equals(intent.getAction())) return;
            if (args.length == 4 && !ClockCountdownBridge.matchesDisplay(owner, args[0], intent, args[3])) return;
            timerView = owner;
            Intent copy = new Intent(intent.getAction()).putExtra("timer_index", intent.getStringExtra("timer_index"))
                    .putExtra("timer_first_start_time", intent.getLongExtra("timer_first_start_time", -1));
            emit("ring", primary, owner, new Object[]{copy}, at, elapsed);
        });
        observe(view.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class), "timer.early.stop",
                (owner, args, result, at, elapsed) -> {
                    if (owner == timerView && args[0] instanceof Intent intent && "stop_timer_action".equals(intent.getAction())) {
                        timerView = null;
                        if (timerSound == null) remove("ring", at, elapsed);
                    }
                });
        observe(sound.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class), "timer.early.sound",
                (owner, args, result, at, elapsed) -> { timerSound = owner; emit("sound", null, owner, new Object[0], at, elapsed); });
        observe(sound.getDeclaredMethod("onDestroy"), "timer.early.destroy", (owner, args, result, at, elapsed) -> {
            if (owner == timerSound) { timerSound = null; timerView = null; remove("ring", at, elapsed); remove("sound", at, elapsed); }
        });
    }
    private void ums() throws ReflectiveOperationException {
        Class<?> strategy = type("com.oplus.pantanal.ums.cardservice.valueobject.strategy.g");
        Class<?> id = type(UmsSymbolResolver.CARD_IDENTIFY);
        for (Method m : strategy.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.getReturnType() != void.class) continue;
            if (p.length == 3 && p[0] == id && p[1] == byte[].class) {
                if (primary != null) throw new NoSuchMethodException("Ambiguous UMS push"); primary = m;
            }
            if (p.length == 1 && p[0] == id) {
                if (secondary != null) throw new NoSuchMethodException("Ambiguous UMS remove"); secondary = m;
            }
        }
        if (primary == null || secondary == null) throw new NoSuchMethodException("UMS startup shape");
        Method cardType = id.getMethod("getCardType"), widget = id.getMethod("getWidgetCode");
        observe(primary, "ums.early.push", (owner, args, result, at, elapsed) -> {
            if (!captureEnabled.getAsBoolean() || args[0] == null || !(args[1] instanceof byte[] bytes) || bytes.length == 0 || bytes.length > 65_536) return;
            int kind = (Integer) cardType.invoke(args[0]);
            String code = (String) widget.invoke(args[0]);
            // Preserve individual startup pushes; type/widget may describe more than one instance.
            emit("push:" + java.util.UUID.randomUUID(), primary, null,
                    new Object[]{kind, code, bytes.clone()}, at, elapsed);
        });
        observe(secondary, "ums.early.remove", (owner, args, result, at, elapsed) -> {
            if (captureEnabled.getAsBoolean() && args[0] != null) {
                int kind = (Integer) cardType.invoke(args[0]);
                String code = (String) widget.invoke(args[0]);
                emit("remove:" + java.util.UUID.randomUUID(), secondary, null, new Object[]{kind, code}, at, elapsed);
            }
        });
    }
    private void sleep() throws ReflectiveOperationException {
        Class<?> callback = type(HealthSleepDndBridge.SLEEP_CALLBACK_CLASS);
        for (String name : List.of("nhv", "nhp")) {
            Method candidate;
            try {
                candidate = HealthSleepDndBridge.sleepAction(type(name), callback);
            } catch (ClassNotFoundException | NoClassDefFoundError absent) {
                continue;
            }
            if (candidate == null) continue;
            if (primary != null) throw new NoSuchMethodException("Ambiguous Health sleep manager");
            primary = candidate;
        }
        if (primary == null) throw new NoSuchMethodException("Health sleep shape");
        observe(primary, "health.early.sleep", (owner, args, result, at, elapsed) -> {
            int action = (Integer) args[1];
            if (action == io.github.watchlink.notify.SleepDndCoordinator.ACTION_FALL_ASLEEP
                    || action == io.github.watchlink.notify.SleepDndCoordinator.ACTION_WAKE_UP)
                emit("sleep", primary, null, new Object[]{action}, at, elapsed);
        });
    }
    boolean matches(Method first, Method second) {
        return !closed && first.equals(primary) && (second == null || second.equals(secondary));
    }
    void attach(BiConsumer<String, Event> listener) {
        events.attach(listener, System.currentTimeMillis(), SystemClock.elapsedRealtime());
    }
    boolean busy() { return events.pending(System.currentTimeMillis(), SystemClock.elapsedRealtime()); }
    void close() {
        closed = true; events.close(); timerView = null; timerSound = null; calendarLock = null;
        for (var handle : handles) { try { handle.unhook(); } catch (RuntimeException ignored) {} }
        handles.clear();
    }
}
