package io.github.watchlink.xposed;

import android.content.Intent;
import android.util.LongSparseArray;
import androidx.annotation.RequiresApi;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** ForceAlertService returns the same start code for accepted, duplicate and deferred requests. */
@RequiresApi(34)
final class CalendarPostedAlert {
    private final Field showing, records, recordInfo;
    private final Method force;

    CalendarPostedAlert(AlarmObserverInstaller installer, CalendarSymbolResolver.Symbols symbols)
            throws ReflectiveOperationException {
        var binding = symbols.service();
        Class<?> info = installer.target(CalendarSymbolResolver.INFO);
        force = installer.method(info, "isForceAlert", boolean.class, false);
        showing = field(installer.target(symbols.controllerClass()), binding.showing(), boolean.class, true);
        records = field(installer.target(CalendarSymbolResolver.FORCE_ALERT_SERVICE), binding.records(),
                LongSparseArray.class, true);
        recordInfo = field(installer.target(binding.recordClass()), binding.recordInfo(), info, false);
    }

    private static Field field(Class<?> owner, String name, Class<?> type, boolean isStatic)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if (field.getType() != type || Modifier.isStatic(field.getModifiers()) != isStatic)
            throw new NoSuchFieldException("Calendar posted record");
        field.setAccessible(true);
        return field;
    }

    static Object info(Object argument) {
        return argument instanceof Intent intent
                ? intent.getSerializableExtra("notification_info", Serializable.class) : null;
    }

    // Read only the record that Calendar just installed. The UI flag is set after its power-save guard.
    boolean current(Object info) throws ReflectiveOperationException {
        if (!showing.getBoolean(null)) return false;
        if (!(records.get(null) instanceof LongSparseArray<?> posted) || posted.size() != 1) return false;
        return matches(posted.valueAt(0), info, recordInfo, force);
    }

    static boolean matches(Object record, Object info, Field recordInfo, Method force)
            throws ReflectiveOperationException {
        return recordInfo.getType().isInstance(info) && recordInfo.getDeclaringClass().isInstance(record)
                && recordInfo.get(record) == info
                && Boolean.TRUE.equals(force.invoke(info));
    }
}
