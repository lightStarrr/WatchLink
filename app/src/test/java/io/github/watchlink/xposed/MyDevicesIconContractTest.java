package io.github.watchlink.xposed;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.mydevices.MyDevicesCardCodec;
import java.io.BufferedInputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeNotNull;

public class MyDevicesIconContractTest {
    interface Device {
        String getDeviceAppPackage();
        String getMyDeviceId();
    }

    record HostDevice(String getDeviceAppPackage, String getMyDeviceId) implements Device {}

    @Test public void requiresModulePackageAndCurrentWatchTogether() throws Exception {
        var identity = MyDevicesBridge.DeviceIdentity.resolve(Device.class);
        String pkg = BuildConfig.APPLICATION_ID;
        String id = MyDevicesCardCodec.DEVICE_ID_PREFIX + "123456abcdef";
        var watch = new MyDevicesCardCodec.CardSnapshot(id, "Watch", "", true, 70, false, 1);
        var current = new HostDevice(pkg, id);
        assertTrue(identity.matches(current, watch));
        assertFalse(identity.matches(new HostDevice("other.app", id), watch));
        assertFalse(identity.matches(new HostDevice(pkg, id + "2"), watch));
        assertFalse(identity.matches(current, null));
        assertFalse(identity.matches(null, watch));
        assertFalse(identity.matches(new Object(), watch));
    }

    @Test public void realMyDevicesUsesTheseGettersAndDecodesTheConvertedFile() throws Exception {
        String apk = System.getenv("WATCHLINK_MYDEVICES_APK");
        assumeNotNull(apk);
        String device = "Lcom/oplus/mydevices/domain/ports/device/IDevice;";
        String helper = "Lcom/oplus/mydevices/domain/entities/device/DeviceInfoKt;";
        String converter = "Lcom/heytap/mydevices/core/converter/product/DeviceIconConverter;";
        Set<String> owners = Set.of(device, helper, converter);
        Map<String, Method> methods = new HashMap<>();
        try (ZipFile zip = new ZipFile(apk)) {
            for (var entry : Collections.list(zip.entries())) {
                if (!entry.getName().matches("classes[0-9]*\\.dex")) continue;
                try (var input = new BufferedInputStream(zip.getInputStream(entry))) {
                    for (var type : DexBackedDexFile.fromInputStream(null, input).getClasses()) {
                        if (!owners.contains(type.getType())) continue;
                        for (var method : type.getMethods()) methods.put(method.toString(), method);
                    }
                }
            }
        }
        var identity = MyDevicesBridge.DeviceIdentity.resolve(Device.class);
        for (var getter : new java.lang.reflect.Method[]{identity.pkg(), identity.id()}) {
            String signature = device + "->" + getter.getName() + "()Ljava/lang/String;";
            Method method = methods.get(signature);
            assertNotNull(signature, method);
            assertTrue(AccessFlags.PUBLIC.isSet(method.getAccessFlags()));
            assertFalse(AccessFlags.STATIC.isSet(method.getAccessFlags()));
        }
        require(methods, helper + "->getPluginLookupPackage(" + device + ")Ljava/lang/String;", true);
        require(methods, converter + "->convertIconUri(" + device + ")Ljava/lang/String;", false);
        String file = converter + "->getIconFileByRawUri(" + device + ")Ljava/io/File;";
        require(methods, file, false);
        var bitmap = require(methods, converter + "->getDeviceBitmapIcon(" + device + "I)Landroid/graphics/Bitmap;", false);
        for (var instruction : bitmap.getImplementation().getInstructions()) {
            if (instruction instanceof ReferenceInstruction ref && file.equals(ref.getReference().toString())) return;
        }
        fail("Native bitmap decoder no longer calls getIconFileByRawUri");
    }

    private static Method require(Map<String, Method> methods, String signature, boolean isStatic) {
        Method method = methods.get(signature);
        assertNotNull(signature, method);
        assertEquals(signature, isStatic, AccessFlags.STATIC.isSet(method.getAccessFlags()));
        assertNotNull(signature, method.getImplementation());
        return method;
    }
}
