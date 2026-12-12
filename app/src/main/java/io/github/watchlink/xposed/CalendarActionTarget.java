package io.github.watchlink.xposed;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;

/** Ownership evidence from the native show callback and Calendar's own card model. */
final class CalendarActionTarget {
    record Occurrence(Class<?> type, long id, long alarmTime) {
        static Occurrence read(Object info) throws ReflectiveOperationException {
            if (info == null) return null;
            Class<?> type = info.getClass();
            long id = (long) type.getMethod("getTargetId").invoke(info);
            long at = (long) type.getMethod("getAlarmTime").invoke(info);
            return id > 0 && at > 0 ? new Occurrence(type, id, at) : null;
        }
    }

    interface CardOccurrence { Occurrence read(Object card) throws ReflectiveOperationException; }

    private final WeakReference<Object> nativeBean;
    private final WeakReference<Object> nativeListener;
    private final WeakReference<Object> postedInfo;
    final Occurrence occurrence;

    CalendarActionTarget(Object bean, Object listener, Occurrence occurrence) {
        this(bean, listener, occurrence, null);
    }

    CalendarActionTarget(Object bean, Object listener, Occurrence occurrence, Object info) {
        nativeBean = new WeakReference<>(bean);
        nativeListener = new WeakReference<>(listener);
        postedInfo = new WeakReference<>(info);
        this.occurrence = occurrence;
    }

    Object postedInfo() { return postedInfo.get(); }

    boolean sameArguments(Object bean, Object listener) {
        return nativeBean.get() == bean && nativeListener.get() == listener;
    }

    Object listener() {
        return nativeListener.get();
    }

    Object matchingCard(List<?> cards, CardOccurrence identify) throws ReflectiveOperationException {
        if (occurrence == null || cards == null) return null;
        Object match = null;
        for (Object card : cards) {
            Occurrence key = identify.read(card);
            if (key == null) return null;
            if (!occurrence.equals(key)) continue;
            if (match != null) return null;
            match = card;
        }
        return match;
    }

    record Binding(Object bean, Object listener) {}

    // Lock binds static fields. The top window holds instance fields, with a concrete
    // listener in 17.9.0. Reject multiple candidates, including hidden superclass fields.
    static Binding binding(Class<?> owner, Object ui, Class<?> listenerType, Class<?> beanType)
            throws IllegalAccessException {
        Field listener = null, bean = null;
        for (Class<?> type = owner; type != null && type.getClassLoader() == owner.getClassLoader();
             type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) != (ui == null)) continue;
                if (listenerType.isAssignableFrom(field.getType())) {
                    if (listener != null) return null;
                    listener = field;
                } else if (field.getType() == beanType) {
                    if (bean != null) return null;
                    bean = field;
                }
            }
        }
        if (listener == null || bean == null) return null;
        listener.setAccessible(true);
        bean.setAccessible(true);
        Object data = bean.get(ui), callback = listener.get(ui);
        return data == null || callback == null ? null : new Binding(data, callback);
    }

    boolean ownsUi(Object ui, Class<?> listenerType, Class<?> beanType, boolean staticFields) throws IllegalAccessException {
        if (ui == null) return false;
        Binding binding = binding(ui.getClass(), staticFields ? null : ui, listenerType, beanType);
        return binding != null && sameArguments(binding.bean, binding.listener);
    }
}
