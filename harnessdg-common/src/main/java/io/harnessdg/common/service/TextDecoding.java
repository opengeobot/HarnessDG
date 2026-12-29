package io.harnessdg.common.service;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

public final class TextDecoding {
    private static final Charset GB18030 = Charset.forName("GB18030");

    private TextDecoding() {}

    public static String decodeUtf8OrGb18030(byte[] raw) {
        return decodeUtf8OrGb18030(raw, raw == null ? 0 : raw.length);
    }

    public static String decodeUtf8OrGb18030(byte[] raw, int maxBytes) {
        if (raw == null || raw.length == 0 || maxBytes <= 0) return "";
        int len = Math.min(raw.length, maxBytes);
        boolean truncated = len < raw.length;
        int utf8Len = truncated ? trimTrailingUtf8Continuation(raw, len) : len;
        String text;
        try {
            CharBuffer cb = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw, 0, utf8Len));
            text = cb.toString();
        } catch (Exception ex) {
            int gbLen = len;
            try {
                CharBuffer cb = GB18030.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE)
                        .decode(ByteBuffer.wrap(raw, 0, gbLen));
                text = cb.toString();
            } catch (Exception ignored) {
                text = new String(raw, 0, gbLen, StandardCharsets.UTF_8);
            }
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text;
    }

    private static int trimTrailingUtf8Continuation(byte[] raw, int len) {
        if (len <= 0) return 0;
        int i = len - 1;
        int back = 0;
        while (i >= 0 && back < 3 && (raw[i] & 0xC0) == 0x80) {
            i--;
            back++;
        }
        if (i >= 0) {
            int b = raw[i] & 0xFF;
            int need = (b & 0xE0) == 0xC0 ? 2 : (b & 0xF0) == 0xE0 ? 3 : (b & 0xF8) == 0xF0 ? 4 : 1;
            if (len - i < need) return i;
        }
        return len;
    }
}
