package io.harnessdg.common;

import io.harnessdg.common.service.TextDecoding;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TextDecodingTest {
    @Test
    void decodesUtf8BomAndGb18030ChineseText() {
        String sample = "患者姓名：陈洪梅\r\n病历号：GYGZ017\r\n检测日期：2026/1/26\r\n餐前数据（单位uV）：";
        assertEquals(sample, TextDecoding.decodeUtf8OrGb18030(sample.getBytes(StandardCharsets.UTF_8)));
        assertEquals(sample, TextDecoding.decodeUtf8OrGb18030(("\uFEFF" + sample).getBytes(StandardCharsets.UTF_8)));
        byte[] gbBytes = sample.getBytes(Charset.forName("GB18030"));
        assertEquals(sample, TextDecoding.decodeUtf8OrGb18030(gbBytes));

        // Verify truncated UTF-8 multibyte character does not falsely trigger GB18030 fallback
        byte[] utf8 = sample.getBytes(StandardCharsets.UTF_8);
        String partial = TextDecoding.decodeUtf8OrGb18030(utf8, 4); // cuts inside 3-byte Chinese char '患' or '者'
        assertFalse(partial.contains("\uFFFD"));
        assertTrue(sample.startsWith(partial));
    }
}
