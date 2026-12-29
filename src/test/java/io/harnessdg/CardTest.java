package io.harnessdg;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CardTest {
    @Test
    void validCardStripsWhitespace() {
        Card card = new Card("  team/demo  ", "  标题  ", "表格", "  分类 ", " 简介 ", " 来源 ", " MIT ", " tag1 ");
        assertEquals("标题", card.title());
        assertEquals("表格", card.modality());
        assertEquals("分类", card.task());
        assertEquals("简介", card.summary());
        assertEquals("来源", card.source());
        assertEquals("MIT", card.license());
        assertEquals("tag1", card.tags());
    }

    @Test
    void blankTitleThrows422() {
        ApiError ex = assertThrows(ApiError.class, () ->
                new Card("team/demo", "   ", "表格", "", "", "", "", ""));
        assertEquals(422, ex.status);
    }

    @Test
    void invalidModalityThrows422() {
        ApiError ex = assertThrows(ApiError.class, () ->
                new Card("team/demo", "有效标题", "点云", "", "", "", "", ""));
        assertEquals(422, ex.status);
    }

    @Test
    void exceedingMaxLengthsThrows422() {
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "a".repeat(101), "表格", "", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "a".repeat(81), "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "a".repeat(2001), "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "a".repeat(501), "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "a".repeat(201), "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "", "a".repeat(201))).status);
    }

    @Test
    void nulCharInAnyFieldThrows422() {
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标\0题", "表格", "", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "t\0", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "s\0", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "src\0", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "lic\0", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "", "tag\0")).status);
    }
}
