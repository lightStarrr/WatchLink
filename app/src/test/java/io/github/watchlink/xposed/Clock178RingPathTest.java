package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.instruction.*;
import java.io.BufferedInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class Clock178RingPathTest {
    private static final String SERVICE = "Lcom/oplus/alarmclock/alert/AlarmService;";
    private static final String KLAXON = "Lcom/oplus/alarmclock/alert/AlarmKlaxon;";
    private static final String MANAGER = "Lcom/oplus/alarmclock/alarmclock/AlarmStateManager;";

    static File clockApk() {
        return fixture("WATCHLINK_CLOCK_178_APK", "时钟_17.8.0-oneplus.apk");
    }

    static File clock179Apk() {
        return fixture("WATCHLINK_CLOCK_179_APK", "时钟_17.9.10.apk");
    }

    static File clock1792Apk() {
        return fixture("WATCHLINK_CLOCK_1792_APK", "时钟_17.9.2.apk");
    }

    private static File fixture(String variable, String file) {
        String path = System.getenv(variable);
        File apk = new File(path == null ? file : path);
        if (path == null && !apk.isFile()) apk = new File("..", apk.getName());
        assumeTrue("Missing Clock fixture " + file, apk.isFile());
        return apk;
    }

    @Test public void servicePassesItsActiveRingingInstanceToTheThreeArgumentKlaxon() throws Exception {
        assertRingPath(clockApk(), "Lr7;");
    }

    @Test public void clock179PassesItsActiveRingingInstanceToTheThreeArgumentKlaxon() throws Exception {
        assertRingPath(clock179Apk(), "Lt7;");
    }

    @Test public void clock1792PassesItsActiveRingingInstanceToTheThreeArgumentKlaxon() throws Exception {
        assertRingPath(clock1792Apk(), "Lr7;");
    }

    private static void assertRingPath(File file, String occurrence) throws Exception {
        String startSignature = KLAXON + "->start(Landroid/content/Context;" + occurrence;
        String activeField = SERVICE + "->g:" + occurrence;
        try (var apk = new ZipFile(file);
             var in = new BufferedInputStream(apk.getInputStream(apk.getEntry("classes2.dex")))) {
            var dex = DexBackedDexFile.fromInputStream(null, in);
            var command = body(dex, SERVICE + "->onStartCommand(Landroid/content/Intent;II)I");
            int state = find(command, Opcode.IPUT, occurrence + "->o:I");
            var writeState = (TwoRegisterInstruction) command.get(state);
            assertConstant(command, state, writeState.getRegisterA(), 2);
            // Service.g holds the very object whose in-memory state the service just marked as ringing.
            var install = (TwoRegisterInstruction) command.get(state - 2);
            assertEquals(Opcode.IPUT_OBJECT, command.get(state - 2).getOpcode());
            assertEquals(activeField, reference(command.get(state - 2)));
            assertEquals(install.getRegisterA(), writeState.getRegisterB());

            int start = find(command, Opcode.INVOKE_STATIC, startSignature + ")V");
            assertTrue(start > state);
            var read = (TwoRegisterInstruction) command.get(start - 1);
            assertEquals(Opcode.IGET_OBJECT, command.get(start - 1).getOpcode());
            assertEquals(activeField, reference(command.get(start - 1)));
            assertEquals(install.getRegisterB(), read.getRegisterB());
            assertEquals(read.getRegisterA(), ((FiveRegisterInstruction) command.get(start)).getRegisterD());

            var wrapper = body(dex, startSignature + ")V");
            assertEquals(3, wrapper.size());
            assertEquals("Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;", reference(wrapper.get(0)));
            assertEquals(1, find(wrapper, Opcode.INVOKE_STATIC, startSignature + "Ljava/lang/Boolean;)V"));
            var forward = (FiveRegisterInstruction) wrapper.get(1);
            int boxedFalse = ((OneRegisterInstruction) wrapper.get(0)).getRegisterA();
            // This static wrapper has one local and the two input registers.
            assertEquals(1, forward.getRegisterC());
            assertEquals(2, forward.getRegisterD());
            assertEquals(boxedFalse, forward.getRegisterE());
            assertEquals(Opcode.RETURN_VOID, wrapper.get(2).getOpcode());

            var update = body(dex, MANAGER + "->D(IJLandroid/content/Context;)V");
            int box = find(update, Opcode.INVOKE_STATIC, "Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;");
            assertConstant(update, box, ((FiveRegisterInstruction) update.get(box)).getRegisterC(), 0);
            int put = find(update, Opcode.INVOKE_VIRTUAL, "Landroid/content/ContentValues;->put(Ljava/lang/String;Ljava/lang/Integer;)V");
            assertEquals(box + 3, put);
            assertEquals("alarm_state", reference(update.get(put - 1)));
            var values = (FiveRegisterInstruction) update.get(put);
            assertEquals(((OneRegisterInstruction) update.get(box + 1)).getRegisterA(), values.getRegisterE());
            assertEquals(((OneRegisterInstruction) update.get(put - 1)).getRegisterA(), values.getRegisterD());
            assertTrue(find(update, Opcode.INVOKE_VIRTUAL, "Landroid/content/ContentResolver;->update(Landroid/net/Uri;Landroid/content/ContentValues;Ljava/lang/String;[Ljava/lang/String;)I") > put);
        }
    }

    static void assertConstant(List<Instruction> body, int before, int register, int expected) {
        for (int i = before - 1; i >= 0; i--) {
            var op = body.get(i);
            if (op.getOpcode().setsRegister() && op instanceof OneRegisterInstruction writer && writer.getRegisterA() == register) {
                assertEquals(Opcode.CONST_4, op.getOpcode());
                assertEquals(expected, ((NarrowLiteralInstruction) op).getNarrowLiteral());
                return;
            }
        }
        fail("Missing constant for register v" + register);
    }

    static List<Instruction> body(DexBackedDexFile dex, String signature) {
        for (var type : dex.getClasses()) {
            if (!signature.startsWith(type.getType() + "->")) continue;
            for (var method : type.getMethods()) if (method.toString().equals(signature)) {
                List<Instruction> instructions = new ArrayList<>();
                method.getImplementation().getInstructions().forEach(instructions::add);
                return instructions;
            }
        }
        throw new AssertionError("Missing method " + signature);
    }

    static int find(List<Instruction> body, Opcode opcode, String ref) {
        for (int i = 0; i < body.size(); i++)
            if (body.get(i).getOpcode() == opcode && ref.equals(reference(body.get(i)))) return i;
        throw new AssertionError("Missing " + opcode + " " + ref);
    }

    private static String reference(Instruction instruction) {
        return ((ReferenceInstruction) instruction).getReference().toString();
    }
}
