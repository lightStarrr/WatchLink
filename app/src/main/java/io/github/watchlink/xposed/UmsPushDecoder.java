package io.github.watchlink.xposed;

import io.github.watchlink.live.SimpleJson;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** UMS UI data decoding on the source worker. Never accept a truncated presentation. */
final class UmsPushDecoder {
    static final int MAX_BYTES = 65_536;
    record Data(int cardId, String cardName, String layoutName, String json) {}

    private UmsPushDecoder() {}

    static Data decode(byte[] raw, Method client, Method ui) {
        if (raw == null || raw.length == 0 || raw.length > MAX_BYTES) return null;
        Data result = proto(client, raw);
        if (result == null) result = proto(ui, raw);
        return result != null ? result : bytes(raw, -1, "", "");
    }

    private static Data proto(Method parse, byte[] raw) {
        if (parse == null) return null;
        try {
            Object proto = parse.invoke(null, (Object) raw);
            if (proto == null) return null;
            int id = get(proto, "getCardId") instanceof Integer n ? n : -1;
            String name = string(get(proto, "getName"));
            String layout = string(get(proto, "getLayoutName"));
            Object value = get(proto, "getData");
            Data result;
            if (value instanceof String text) {
                // UMS 17.26.6 GlobalStrategy$commitRequest$1 inflates FLATER string data
                // after Base64 decoding. UIDataProto instead exposes a binary ByteString.
                if (get(proto, "getCompress") instanceof Enum<?> kind && "FLATER".equals(kind.name())) {
                    text = flater(text);
                }
                result = presentation(text, id, name, layout);
            } else {
                result = byteString(value, id, name, layout);
            }
            // An incompatible protobuf can still parse with non-empty, non-JSON data.
            return result != null ? result : byteString(get(proto, "getValue"), id, name, layout);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    private static Object get(Object target, String method) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    private static String string(Object value) {
        return value instanceof String s ? s : "";
    }

    private static Data byteString(Object value, int id, String name, String layout) {
        return get(value, "toByteArray") instanceof byte[] data ? bytes(data, id, name, layout) : null;
    }

    private static Data bytes(byte[] data, int id, String name, String layout) {
        if (data.length == 0 || data.length > MAX_BYTES) return null;
        boolean gzip = data.length >= 2 && data[0] == 0x1f && (data[1] & 0xff) == 0x8b;
        return presentation(utf8(data, gzip, data[0] == 0x78), id, name, layout);
    }

    private static Data presentation(String text, int id, String name, String layout) {
        if (text == null || text.isEmpty() || text.length() > MAX_BYTES
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) return null;
        Object content = SimpleJson.parse(text);
        // UMS datachannel.c also reads a JSON envelope before constructing UIDataClientProto.
        if (content instanceof Map<?, ?> map && "1".equals(String.valueOf(map.get("compress")))
                && map.get("data") instanceof String encoded) {
            text = flater(encoded);
            if (text == null) return null;
            content = SimpleJson.parse(text);
            if (layout.isEmpty()) layout = string(map.get("layoutName"));
            if (name.isEmpty()) name = string(map.get("name"));
        }
        return content instanceof Map || content instanceof List ? new Data(id, name, layout, text) : null;
    }

    private static String flater(String encoded) {
        if (encoded.isEmpty() || encoded.length() > MAX_BYTES) return null;
        try {
            byte[] data = Base64.getDecoder().decode(encoded.replace("\r", "").replace("\n", ""));
            return utf8(data, false, true);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String utf8(byte[] data, boolean gzip, boolean zlib) {
        try {
            if (gzip || zlib) {
                var input = new ByteArrayInputStream(data);
                try (InputStream stream = gzip ? new GZIPInputStream(input) : new InflaterInputStream(input)) {
                    var out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[2048];
                    int n;
                    while ((n = stream.read(buffer)) != -1) {
                        if (n == 0 || out.size() + n > MAX_BYTES) return null;
                        out.write(buffer, 0, n);
                    }
                    data = out.toByteArray();
                }
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        } catch (IOException ignored) {
            return null;
        }
    }
}
