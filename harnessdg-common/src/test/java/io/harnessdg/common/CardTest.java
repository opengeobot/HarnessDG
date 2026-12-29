package io.harnessdg.common;

import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CardTest {
    @Test
    void validCardStripsWhitespace() {
        Card card = new Card("  team/demo  ", "  标题  ", "表格", "  基础观测 ", "  分类 ", " 简介 ", " # 说明\n内容 ", " 来源 ", " MIT ", " tag1 ");
        assertEquals("标题", card.title());
        assertEquals("表格", card.modality());
        assertEquals("基础观测", card.category());
        assertEquals("分类", card.task());
        assertEquals("简介", card.summary());
        assertEquals("# 说明\n内容", card.readmeMd());
        assertEquals("来源", card.source());
        assertEquals("MIT", card.license());
        assertEquals("tag1", card.tags());
    }

    @Test
    void extendedDictionaryModalityIsAllowed() {
        Card card = new Card("team/demo", "光谱数据", "光谱/遥感", "遥感影像", "地物分类", "简介", "", "来源", "CC-BY-4.0", "已校准");
        assertEquals("光谱/遥感", card.modality());
    }

    @Test
    void blankTitleThrows422() {
        ApiError ex = assertThrows(ApiError.class, () ->
                new Card("team/demo", "   ", "表格", "", "", "", "", ""));
        assertEquals(422, ex.status);
    }

    @Test
    void blankModalityThrows422() {
        ApiError ex = assertThrows(ApiError.class, () ->
                new Card("team/demo", "有效标题", "   ", "", "", "", "", ""));
        assertEquals(422, ex.status);
    }

    @Test
    void exceedingMaxLengthsThrows422() {
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "a".repeat(101), "表格", "", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "a".repeat(65), "", "", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "a".repeat(81), "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "a".repeat(2001), "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "a".repeat(64001), "", "", "")).status);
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
                new Card("team/demo", "标题", "表格", "c\0", "", "", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "t\0", "", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "s\0", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "r\0", "", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "src\0", "", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "lic\0", "")).status);
        assertEquals(422, assertThrows(ApiError.class, () ->
                new Card("team/demo", "标题", "表格", "", "", "", "", "tag\0")).status);
    }
}
