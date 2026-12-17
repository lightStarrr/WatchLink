package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import io.github.watchlink.wifi.WifiSyncWire;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeNotNull;

/** Offline checks for the ColorOS 17.0.2.301 APKs. No device or personal data required. */
public class UmsAndWirelessSettingsApkTest {
    @Test public void ums17266ResolvesLiveHooksAndDecoders() throws IOException {
        String apk = System.getenv("WATCHLINK_UMS_APK");
        assumeNotNull(apk);
        var symbols = UmsSymbolResolver.scanApk(apk);
        assertNotNull(symbols);
        // The early capture hook must still find the same strategy as the DEX scan.
        assertEquals("com.oplus.pantanal.ums.cardservice.valueobject.strategy.g", symbols.strategyClass());
        String card = "Lcom/oplus/pantanal/ums/cardservice/";
        String value = card + "valueobject/";
        String id = descriptor(UmsSymbolResolver.CARD_IDENTIFY);
        String strategy = descriptor(symbols.strategyClass());
        String policy = value + "policy/UiDataChannelPolicy;";
        String client = value + "model/UIDataClientProto;";
        String ui = value + "model/UIDataProto;";
        String provider = "Lcom/pantanal/server/decision/result/DecisionProvider;";
        var classes = readClasses(apk, Set.of(id, strategy, policy, client, ui, provider));

        require(classes.get(strategy), symbols.pushMethod() + "(" + id + "[B" + card + "domain/card/a;)V", false);
        require(classes.get(strategy), symbols.removeMethod() + "(" + id + ")V", false);
        require(classes.get(id), "getCardType()I", false);
        require(classes.get(id), "getWidgetCode()Ljava/lang/String;", false);
        require(classes.get(policy), "unObserve(Ljava/lang/String;)V", false);
        for (String owner : Set.of(client, ui)) {
            var proto = classes.get(owner);
            require(proto, "parseFrom([B)" + owner, true);
            require(proto, "getCardId()I", false);
            require(proto, "getName()Ljava/lang/String;", false);
            require(proto, "getLayoutName()Ljava/lang/String;", false);
            require(proto, "getValue()Lcom/google/protobuf/ByteString;", false);
        }
        require(classes.get(client), "getData()Ljava/lang/String;", false);
        require(classes.get(client), "getCompress()" + value + "model/UIDataClientProto$DataCompress;", false);
        require(classes.get(ui), "getData()Lcom/google/protobuf/ByteString;", false);

        Set<String> decision = new HashSet<>();
        for (Method method : classes.get(provider).getMethods()) {
            if (method.getImplementation() == null) continue;
            for (var instruction : method.getImplementation().getInstructions()) {
                if (instruction instanceof ReferenceInstruction ref && ref.getReference() instanceof StringReference s)
                    decision.add(s.getString());
            }
        }
        for (String key : Set.of("content://com.oplus.pantanal.ums.decision/systemui/services",
                "serviceId", "serviceInstanceId", "hostPackage", "domain", "subDomain", "businessData",
                "param", "available")) assertTrue("Missing DecisionProvider constant " + key, decision.contains(key));
    }

    @Test public void wireless1785StillDeclaresWakeReceiverHook() throws IOException {
        String apk = System.getenv("WATCHLINK_WIRELESS_APK");
        assumeNotNull(apk);
        String owner = descriptor(WifiSyncWire.WIRELESS_WAKE_RECEIVER);
        var receiver = readClasses(apk, Set.of(owner)).get(owner);
        assertEquals("Landroid/content/BroadcastReceiver;", receiver.getSuperclass());
        require(receiver, "onReceive(Landroid/content/Context;Landroid/content/Intent;)V", false);
    }

    private static String descriptor(String name) {
        return "L" + name.replace('.', '/') + ";";
    }

    private static Map<String, ClassDef> readClasses(String apk, Set<String> owners) throws IOException {
        Map<String, ClassDef> found = new HashMap<>();
        try (ZipFile zip = new ZipFile(apk)) {
            for (var entry : Collections.list(zip.entries())) {
                if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
                try (var input = new BufferedInputStream(zip.getInputStream(entry))) {
                    for (ClassDef type : DexBackedDexFile.fromInputStream(null, input).getClasses()) {
                        if (owners.contains(type.getType())) found.put(type.getType(), type);
                    }
                }
                if (found.size() == owners.size()) break;
            }
        }
        assertEquals(owners, found.keySet());
        return found;
    }

    private static void require(ClassDef owner, String signature, boolean isStatic) {
        String target = owner.getType() + "->" + signature;
        for (Method method : owner.getMethods()) {
            if (!target.equals(method.toString())) continue;
            assertTrue(target, AccessFlags.PUBLIC.isSet(method.getAccessFlags()));
            assertEquals(target, isStatic, AccessFlags.STATIC.isSet(method.getAccessFlags()));
            assertNotNull(target, method.getImplementation());
            return;
        }
        fail(target);
    }
}
