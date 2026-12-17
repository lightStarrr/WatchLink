package io.github.watchlink.xposed;

import io.github.watchlink.live.PantanalFluidParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.Test;
import static org.junit.Assert.*;

public class UmsPushDecoderTest {
    private static final String JSON = "{\"launchPackage\":\"com.jingdong.app.mall\",\"orderId\":\"fixture\","
            + "\"mainContent\":\"骑手正在配送\",\"subContent\":\"预计17分钟后送达\"}";

    private enum Compression { NONE, FLATER }
    public record Bytes(byte[] data) {
        public byte[] toByteArray() { return data; }
    }
    public record Proto(Object data, Compression compression, Bytes fallback) {
        public int getCardId() { return 42; }
        public String getName() { return "fixture"; }
        public String getLayoutName() { return "takeout"; }
        public Object getData() { return data; }
        public Compression getCompress() { return compression; }
        public Bytes getValue() { return fallback; }
    }

    public static Proto client(byte[] raw) {
        return new Proto(new String(raw, StandardCharsets.UTF_8), Compression.FLATER, null);
    }
    public static Proto plain(byte[] raw) {
        return new Proto(new String(raw, StandardCharsets.UTF_8), Compression.NONE, null);
    }
    public static Proto binary(byte[] raw) {
        return new Proto(new Bytes(raw), null, null);
    }
    public static Proto value(byte[] raw) {
        return new Proto("invalid", Compression.FLATER, new Bytes(raw));
    }

    private static Method parser(String name) throws Exception {
        return UmsPushDecoderTest.class.getMethod(name, byte[].class);
    }
    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
    private static byte[] compress(String text, boolean gzip) throws IOException {
        var result = new ByteArrayOutputStream();
        try (var stream = gzip ? new GZIPOutputStream(result) : new DeflaterOutputStream(result)) {
            stream.write(bytes(text));
        }
        return result.toByteArray();
    }
    private static String flater(String text) throws IOException {
        return Base64.getEncoder().withoutPadding().encodeToString(compress(text, false));
    }

    @Test public void clientFlaterPreservesFullDeliveryAndOrder() throws Exception {
        String data = flater(JSON);
        var p = UmsPushDecoder.decode(bytes(data.substring(0, 12) + "\r\n" + data.substring(12)), parser("client"), null);
        assertEquals(42, p.cardId());
        assertEquals(JSON, p.json());
        var card = PantanalFluidParser.parsePushData(1, p.cardId(), "widget", p.layoutName(), p.cardName(), p.json(), "", "");
        assertEquals("DELIVERY", card.eventType());
        assertEquals("com.jingdong.app.mall", card.packageName());
        assertEquals("预计17分钟后送达", card.text());
        assertFalse(card.deliveryIdentity().isEmpty());
    }

    @Test public void jsonEnvelopeAlsoCarriesFlaterAndLayout() throws Exception {
        String json = JSON.replace("com.jingdong.app.mall", "com.sankuai.meituan");
        String envelope = "{\"name\":\"fixture\",\"layoutName\":\"takeout\",\"compress\":1,\"data\":\"" + flater(json) + "\"}";
        var p = UmsPushDecoder.decode(bytes(envelope), null, null);
        assertEquals("fixture", p.cardName());
        assertEquals("takeout", p.layoutName());
        assertEquals(json, p.json());
    }

    @Test public void rawAndProtoAndAlternateValuePathsAcceptOnlyJson() throws Exception {
        assertEquals(JSON, UmsPushDecoder.decode(bytes(JSON), null, null).json());
        assertEquals(JSON, UmsPushDecoder.decode(bytes(JSON), parser("plain"), null).json());
        for (boolean gzip : new boolean[]{true, false}) {
            byte[] compressed = compress(JSON, gzip);
            assertEquals(JSON, UmsPushDecoder.decode(compressed, null, null).json());
            assertEquals(JSON, UmsPushDecoder.decode(compressed, parser("client"), parser("binary")).json());
            assertEquals(JSON, UmsPushDecoder.decode(compressed, parser("value"), null).json());
        }
        assertNull(UmsPushDecoder.decode(bytes(flater(JSON)), parser("plain"), null));
        assertNull(UmsPushDecoder.decode(bytes("not Base64"), parser("client"), null));
        assertNull(UmsPushDecoder.decode(bytes(flater("{")), parser("client"), null));
        assertNull(UmsPushDecoder.decode(bytes("{\"compress\":1,\"data\":\"invalid\"}"), null, null));
    }

    @Test public void neverAcceptOversizedRawOrExpandedDataEvenWithValidPrefix() throws Exception {
        String full = JSON + " ".repeat(UmsPushDecoder.MAX_BYTES - bytes(JSON).length);
        assertEquals(full, UmsPushDecoder.decode(bytes(full), null, null).json());
        assertEquals(full, UmsPushDecoder.decode(bytes(flater(full)), parser("client"), null).json());
        String over = full + " ";
        assertNull(UmsPushDecoder.decode(bytes(over), null, null));
        assertNull(UmsPushDecoder.decode(compress(over, true), null, null));
        assertNull(UmsPushDecoder.decode(compress(over, false), parser("binary"), null));
        assertNull(UmsPushDecoder.decode(bytes(flater(over)), parser("client"), null));
    }
}
