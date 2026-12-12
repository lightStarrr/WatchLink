package io.github.watchlink.xposed;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class CalendarActionTargetTest {
    static class Bean {}
    interface Listener {}
    record Card(CalendarActionTarget.Occurrence key) {}
    static class Window {
        Bean bean;
        Listener listener;
    }
    static class Lock {
        static Bean bean;
        static Listener listener;
    }
    static class NativeListener implements Listener {}
    static class ConcreteWindow {
        Bean bean = new Bean();
        NativeListener listener = new NativeListener();
    }
    static class AmbiguousWindow extends ConcreteWindow { Listener second; }
    record Info(boolean force) { public boolean isForceAlert() { return force; } }
    static class Posted { public Info info; }

    @Test public void serviceAcceptsOnlyThePostedStrongReminderInstance() throws Exception {
        var record = new Posted();
        var info = record.info = new Info(true);
        var field = Posted.class.getField("info");
        var force = Info.class.getMethod("isForceAlert");
        assertTrue(CalendarPostedAlert.matches(record, info, field, force));
        assertFalse(CalendarPostedAlert.matches(record, new Info(true), field, force));
        assertFalse(CalendarPostedAlert.matches(record, null, field, force));
        assertFalse(CalendarPostedAlert.matches(null, info, field, force));
        record.info = new Info(false);
        assertFalse(CalendarPostedAlert.matches(record, record.info, field, force));
    }

    @Test public void concreteListenerMustStayBoundToTheSameWindowAndBean() throws Exception {
        var window = new ConcreteWindow();
        var target = new CalendarActionTarget(window.bean, window.listener, null);
        assertTrue(target.ownsUi(window, Listener.class, Bean.class, false));
        window.bean = new Bean();
        assertFalse(target.ownsUi(window, Listener.class, Bean.class, false));
        assertNull(CalendarActionTarget.binding(AmbiguousWindow.class, new AmbiguousWindow(),
                Listener.class, Bean.class));
    }
    @Test public void selectsOnlyOneCardOfTheSameKindAndOccurrence() throws Exception {
        var key = new CalendarActionTarget.Occurrence(Bean.class, 7, 123);
        var target = new CalendarActionTarget(new Bean(), null, key);
        Card a = new Card(key);
        Card later = new Card(new CalendarActionTarget.Occurrence(Bean.class, 7, 456));
        Card otherType = new Card(new CalendarActionTarget.Occurrence(Window.class, 7, 123));
        CalendarActionTarget.CardOccurrence identify = c -> ((Card)c).key();
        assertSame(a, target.matchingCard(List.of(later, a, otherType), identify));
        assertNull(target.matchingCard(List.of(later, otherType), identify));
        assertNull(target.matchingCard(List.of(a, new Card(key)), identify));
        assertNull(target.matchingCard(List.of(a, new Card(null)), identify));
    }
    @Test public void requiresBothNativeObjectsAtExecutionTime() throws Exception {
        var window = new Window();
        window.bean = new Bean();
        window.listener = new Listener() {};
        var target = new CalendarActionTarget(window.bean, window.listener, null);
        assertTrue(target.ownsUi(window, Listener.class, Bean.class, false));
        Lock.bean = window.bean;
        Lock.listener = window.listener;
        assertTrue(target.ownsUi(new Lock(), Listener.class, Bean.class, true));
        window.listener = new Listener() {};
        assertFalse(target.ownsUi(window, Listener.class, Bean.class, false));
        Lock.bean = new Bean();
        assertFalse(target.ownsUi(new Lock(), Listener.class, Bean.class, true));
    }
}
