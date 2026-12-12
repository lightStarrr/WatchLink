package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ClockInlinedActionsTest {
    private static final String SERVICE = "Lcom/oplus/alarmclock/alert/AlarmService;";
    private static final String CONTEXT = "Landroid/content/Context;";

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    @Test public void clock178ActionsOperateOnTheSameScheduleWithOppositeStopFlags() throws Exception {
        verifyResolvedActions(Clock178RingPathTest.clockApk(), "Lr7;", "Lh3;");
    }

    @Test public void clock179ActionsOperateOnTheSameScheduleWithOppositeStopFlags() throws Exception {
        verifyResolvedActions(Clock178RingPathTest.clock179Apk(), "Lt7;", "Li3;");
    }

    @Test public void clock1792ActionsOperateOnTheSameScheduleWithOppositeStopFlags() throws Exception {
        verifyResolvedActions(Clock178RingPathTest.clock1792Apk(), "Lr7;", "Lh3;");
    }

    private static void verifyResolvedActions(File apk, String occurrence, String model) throws Exception {
        var symbols = ClockSymbolResolver.scanApk(apk.getPath());
        assertNotNull(symbols);
        assertTrue(symbols.actionContractVerified());
        try (ZipFile archive = new ZipFile(apk)) {
            for (var entry : java.util.Collections.list(archive.entries())) {
                if (!entry.getName().matches("classes(?:[0-9]+)?\\.dex")) continue;
                try (var input = new BufferedInputStream(archive.getInputStream(entry))) {
                    var dex = DexBackedDexFile.fromInputStream(null, input);
                    for (ClassDef type : dex.getClasses()) {
                        if (!type.getType().equals("Lcom/oplus/alarmclock/alarmclock/AlarmStateManager;")) continue;
                        Method finish = nativeTransition(type, "A", occurrence);
                        Method snooze = nativeTransition(type, symbols.snoozeMethod(), occurrence);
                        Method dismiss = nativeTransition(type, symbols.dismissMethod(), occurrence);
                        assertTrue(verifiedDismiss(dismiss, finish, snooze));
                        var schedule = new ImmutableFieldReference(occurrence, "c", "J");
                        var snoozes = new ImmutableFieldReference(occurrence, "n", "I");
                        var state = new ImmutableFieldReference(occurrence, "o", "I");
                        var time = new ImmutableFieldReference(occurrence, "j", "J");
                        assertTrue(verifiedTransition(finish, schedule, snoozes, state, time, false));
                        assertTrue(verifiedTransition(snooze, schedule, snoozes, state, time, true));
                        assertOrdinarySnoozeLimit(dex, occurrence, model);
                        return;
                    }
                }
            }
        }
        fail("Missing native AlarmStateManager");
    }

    private static Method nativeTransition(ClassDef manager, String name, String occurrence) {
        for (Method method : manager.getDirectMethods()) {
            if (name.equals(method.getName()) && method.getParameterTypes().equals(List.of(CONTEXT, occurrence))
                    && "V".equals(method.getReturnType())) return method;
        }
        throw new AssertionError("Missing native transition " + name);
    }

    private static void assertOrdinarySnoozeLimit(DexBackedDexFile dex, String occurrence, String model) {
        var body = Clock178RingPathTest.body(dex, occurrence + "->f(" + model + ")Z");
        int limitIndex = Clock178RingPathTest.find(body, Opcode.IGET, model + "->I:I");
        int limit = ((TwoRegisterInstruction) body.get(limitIndex)).getRegisterA();
        int switchIndex = Clock178RingPathTest.find(body, Opcode.IGET, model + "->t:I");
        int enabled = ((TwoRegisterInstruction) body.get(switchIndex)).getRegisterA();
        int tail = body.size() - 6;
        assertTrue(limitIndex < switchIndex && switchIndex < tail);

        // The disabled switch and the exhausted repeat counter both branch to the same false return.
        assertEquals(Opcode.IF_EQZ, body.get(tail).getOpcode());
        assertEquals(enabled, ((OneRegisterInstruction) body.get(tail)).getRegisterA());
        assertEquals(Opcode.IGET, body.get(tail + 1).getOpcode());
        assertEquals(occurrence + "->n:I", reference(body.get(tail + 1)).toString());
        int used = ((TwoRegisterInstruction) body.get(tail + 1)).getRegisterA();
        var decrement = (TwoRegisterInstruction) body.get(tail + 2);
        assertEquals(Opcode.SUB_INT_2ADDR, decrement.getOpcode());
        assertEquals(limit, decrement.getRegisterA());
        Clock178RingPathTest.assertConstant(body, tail + 2, decrement.getRegisterB(), 1);
        var exhausted = (TwoRegisterInstruction) body.get(tail + 3);
        assertEquals(Opcode.IF_GE, exhausted.getOpcode());
        assertEquals(used, exhausted.getRegisterA());
        assertEquals(limit, exhausted.getRegisterB());
        for (int branch : new int[]{tail, tail + 3}) {
            int distance = body.subList(branch, tail + 5).stream().mapToInt(Instruction::getCodeUnits).sum();
            assertEquals(distance, ((OffsetInstruction) body.get(branch)).getCodeOffset());
        }
        for (int index : new int[]{tail + 4, tail + 5}) {
            assertEquals(Opcode.RETURN, body.get(index).getOpcode());
            int result = ((OneRegisterInstruction) body.get(index)).getRegisterA();
            Clock178RingPathTest.assertConstant(body, index, result, index == tail + 4 ? 1 : 0);
        }
    }

    private static boolean verifiedDismiss(Method dismiss, Method finish, Method snooze) {
        boolean callsFinish = false, dismissBroadcast = false;
        for (Instruction instruction : dismiss.getImplementation().getInstructions()) {
            Reference ref = reference(instruction);
            if (ref instanceof StringReference s && "com.oplus.alarmclock.action.repeat_alarm_dismiss".equals(s.getString()))
                dismissBroadcast = true;
            if (finish.equals(ref) && instruction.getOpcode() == Opcode.INVOKE_STATIC
                    && instruction instanceof FiveRegisterInstruction call && call.getRegisterCount() == 2
                    && call.getRegisterC() == dismiss.getImplementation().getRegisterCount() - 2
                    && call.getRegisterD() == dismiss.getImplementation().getRegisterCount() - 1) callsFinish = true;
            if (snooze.equals(ref)) return false;
        }
        return callsFinish && dismissBroadcast;
    }

    private static boolean verifiedTransition(Method method, FieldReference schedule, FieldReference snoozes,
            FieldReference state, FieldReference time, boolean snooze) {
        List<Instruction> code = new ArrayList<>();
        method.getImplementation().getInstructions().forEach(code::add);
        int instance = method.getImplementation().getRegisterCount() - 1;
        int scheduleRegister = -1, stopCount = 0;
        boolean wroteCount = false, wroteState = false, wroteTime = false, snoozeBroadcast = false;
        for (int i = 0; i < code.size(); i++) {
            Instruction op = code.get(i);
            Reference ref = reference(op);
            if (op instanceof TwoRegisterInstruction regs && regs.getRegisterB() == instance) {
                if (op.getOpcode() == Opcode.IGET_WIDE && schedule.equals(ref)) scheduleRegister = regs.getRegisterA();
                if (op.getOpcode() == Opcode.IPUT && snoozes.equals(ref)) wroteCount = true;
                if (op.getOpcode() == Opcode.IPUT && state.equals(ref)) wroteState = true;
                if (op.getOpcode() == Opcode.IPUT_WIDE && time.equals(ref)) wroteTime = true;
            }
            if (ref instanceof StringReference s && "android.intent.action.SNOOZE_ALARM".equals(s.getString()))
                snoozeBroadcast = true;
            if (!(ref instanceof MethodReference target) || !SERVICE.equals(target.getDefiningClass())
                    || !"j".equals(target.getName())) continue;
            if (op.getOpcode() != Opcode.INVOKE_STATIC || !(op instanceof FiveRegisterInstruction call)
                    || !target.getParameterTypes().equals(List.of(CONTEXT, "J", "Z")) || !"V".equals(target.getReturnType())
                    || call.getRegisterCount() != 4 || call.getRegisterC() != instance - 1
                    || call.getRegisterD() != scheduleRegister || call.getRegisterE() != scheduleRegister + 1) return false;
            int flagAt = i - (snooze ? 5 : 1);
            if (flagAt < 0 || !(code.get(flagAt) instanceof NarrowLiteralInstruction flag)
                    || !(flag instanceof OneRegisterInstruction reg) || code.get(flagAt).getOpcode() != Opcode.CONST_4
                    || reg.getRegisterA() != call.getRegisterF() || flag.getNarrowLiteral() != (snooze ? 0 : 1)) return false;
            // The tested binary branches to or past the snooze stop call after loading false.
            if (snooze && (code.get(i - 4).getOpcode() != Opcode.IF_NEZ || code.get(i - 3).getOpcode() != Opcode.INVOKE_STATIC
                    || code.get(i - 2).getOpcode() != Opcode.MOVE_RESULT || code.get(i - 1).getOpcode() != Opcode.IF_NEZ))
                return false;
            stopCount++;
        }
        return stopCount == 1 && wroteCount == snooze && wroteState == snooze && wroteTime == snooze
                && snoozeBroadcast == snooze;
    }

    private static Reference reference(Instruction op) {
        return op instanceof ReferenceInstruction ref ? ref.getReference() : null;
    }

    @Test public void unsignedRepackWithCodeInASplitKeepsVerifiedActions() throws Exception {
        File original = Clock178RingPathTest.clock179Apk();
        File base = tmp.newFile("base.apk");
        File split = tmp.newFile("feature.apk");
        try (ZipFile archive = new ZipFile(original)) {
            copyDexAsBase(archive, "classes.dex", base);
            copyDexAsBase(archive, "classes2.dex", split);
        }
        var expected = ClockSymbolResolver.scanApk(original.getPath());
        var actual = ClockSymbolResolver.scanApk(base.getPath(), split.getPath());
        assertNotNull(expected);
        assertNotNull(actual);
        assertTrue(actual.actionContractVerified());
        assertEquals(expected.toMap(), actual.toMap());
    }

    private static void copyDexAsBase(ZipFile source, String entry, File output) throws Exception {
        try (InputStream in = source.getInputStream(source.getEntry(entry));
             var out = new ZipOutputStream(Files.newOutputStream(output.toPath()))) {
            out.putNextEntry(new ZipEntry("classes.dex"));
            in.transferTo(out);
        }
    }
}
