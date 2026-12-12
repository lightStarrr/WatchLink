package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.immutable.*;
import com.android.tools.smali.dexlib2.immutable.instruction.*;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import java.io.BufferedInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.Test;
import static org.junit.Assert.*;

public class ClockSnoozePredicateTest {
    private static final String SCHEDULE = "LSchedule;", PARENT = "LAlarm;";
    private static final ImmutableFieldReference USED = new ImmutableFieldReference(SCHEDULE, "used", "I");
    private static final ClassDef EMPTY_SERVICE = type("LService;");

    @Test public void usesTheActualReceiverAndTheConfiguredLimitAcrossRenamedGetters() {
        var candidate = predicate("check", "readCounter", Opcode.IF_GE);
        assertEquals("check", resolve(type(SCHEDULE, candidate, predicate("other", "readDifferent", Opcode.IF_GE))));
        assertNull(resolve(type(SCHEDULE, predicate("check", "readDifferent", Opcode.IF_GE))));
        assertNull(resolve(type(SCHEDULE, predicate("check", "readCounter", Opcode.IF_LT))));
        assertNull(resolve(type(SCHEDULE, candidate, predicate("alsoChecks", "readCounter", Opcode.IF_GE))));
    }

    @Test public void refusesAnAlarmMutationAndAnUnreadableBranch() {
        var candidate = predicate("check", "readCounter", Opcode.IF_GE);
        List<Instruction> body = new ArrayList<>();
        candidate.getImplementation().getInstructions().forEach(body::add);
        body.set(6, new ImmutableInstruction22t(Opcode.IF_GE, 0, 4, 5000));
        assertNull(resolve(type(SCHEDULE, method("badBranch", body))));
        body.set(6, new ImmutableInstruction22t(Opcode.IF_GE, 0, 4, 3));
        body.add(3, new ImmutableInstruction22c(Opcode.IPUT, 1, 3, USED));
        assertNull(resolve(type(SCHEDULE, method("incrementsCounter", body))));
    }

    @Test public void reads178PredicateAndItsRoleInTheActualAlarmService() throws Exception {
        checkApk(Clock178RingPathTest.clockApk(), "Lr7;", "Lh3;");
    }

    @Test public void reads179PredicateAndItsRoleInTheActualAlarmService() throws Exception {
        checkApk(Clock178RingPathTest.clock179Apk(), "Lt7;", "Li3;");
    }

    @Test public void reads1792PredicateAndItsRoleInTheActualAlarmService() throws Exception {
        checkApk(Clock178RingPathTest.clock1792Apk(), "Lr7;", "Lh3;");
    }

    private static void checkApk(File apk, String occurrence, String parent) throws Exception {
        try (var zip = new ZipFile(apk); var in = new BufferedInputStream(zip.getInputStream(zip.getEntry("classes2.dex")))) {
            var dex = DexBackedDexFile.fromInputStream(null, in);
            ClassDef schedule = null, service = null;
            for (var type : dex.getClasses()) {
                if (occurrence.equals(type.getType())) schedule = type;
                if ("Lcom/oplus/alarmclock/alert/AlarmService;".equals(type.getType())) service = type;
            }
            assertNotNull(schedule);
            assertNotNull(service);
            assertEquals("f", ClockSnoozePredicate.resolve(schedule, parent,
                    new ImmutableFieldReference(occurrence, "n", "I"), "field:n", EMPTY_SERVICE));
            assertEquals("f", ClockSnoozePredicate.resolve(schedule, parent, USED, "different", service));
        }
    }

    private static String resolve(ClassDef schedule) {
        return ClockSnoozePredicate.resolve(schedule, PARENT, USED, "readCounter", EMPTY_SERVICE);
    }

    private static Method predicate(String name, String countGetter, Opcode branch) {
        var count = new ImmutableMethodReference(SCHEDULE, countGetter, List.of(), "I");
        var limit = new ImmutableMethodReference(PARENT, "configuredRepeats", List.of(), "I");
        List<Instruction> code = List.of(
                new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 4, 0, 0, 0, 0, limit),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 4),
                new ImmutableInstruction11n(Opcode.CONST_4, 1, 1),
                new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 3, 0, 0, 0, 0, count),
                new ImmutableInstruction11x(Opcode.MOVE_RESULT, 0),
                new ImmutableInstruction12x(Opcode.SUB_INT_2ADDR, 4, 1),
                new ImmutableInstruction22t(branch, 0, 4, 3),
                new ImmutableInstruction11x(Opcode.RETURN, 1),
                new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                new ImmutableInstruction11x(Opcode.RETURN, 0));
        return method(name, code);
    }

    private static Method method(String name, List<Instruction> code) {
        var body = new ImmutableMethodImplementation(5, code, List.of(), List.of());
        return new ImmutableMethod(SCHEDULE, name, List.of(new ImmutableMethodParameter(PARENT, Set.of(), null)),
                "Z", 1, Set.of(), Set.of(), body);
    }

    private static ClassDef type(String name, Method... methods) {
        return new ImmutableClassDef(name, 1, "Ljava/lang/Object;", List.of(), null,
                Set.of(), List.of(), List.of(methods));
    }
}
