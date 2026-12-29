package io.harnessdg.dictionary;

import io.harnessdg.dictionary.service.DictionaryService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DictionaryValidationTest {
    @Test
    void detectsDuplicateCodeMissingParentCycleAndDisabledParentWithActiveChild() {
        var items = List.of(
                new DictionaryService.ItemRow("A", "父A", "", "B", 10, "ACTIVE", ""),
                new DictionaryService.ItemRow("B", "子B", "", "A", 20, "ACTIVE", ""),
                new DictionaryService.ItemRow("C", "缺父C", "", "NOPE", 30, "ACTIVE", ""),
                new DictionaryService.ItemRow("C", "重复C", "", "", 40, "ACTIVE", ""),
                new DictionaryService.ItemRow("P", "停用父P", "", "", 50, "DISABLED", ""),
                new DictionaryService.ItemRow("CH", "启用子CH", "", "P", 60, "ACTIVE", "")
        );
        var errs = DictionaryService.validateItems("TREE", items, Set.of("PUBLISHED_CODE"));
        String joined = errs.stream().map(DictionaryService.ValidationError::message).reduce("", (a, b) -> a + "|" + b);
        assertTrue(joined.contains("循环父子关系"), joined);
        assertTrue(joined.contains("父项不存在"), joined);
        assertTrue(joined.contains("字典内代码重复"), joined);
        assertTrue(joined.contains("停用父项"), joined);
        assertTrue(joined.contains("禁止删除"), joined);
    }

    @Test
    void diffsAddedRenamedDisabledAndUnchanged() {
        List<Map<String, Object>> base = List.of(
                Map.of("code", "WATER", "label", "水体", "status", "ACTIVE"),
                Map.of("code", "ROAD", "label", "道路", "status", "ACTIVE"),
                Map.of("code", "BARE", "label", "裸地", "status", "ACTIVE")
        );
        List<Map<String, Object>> draft = List.of(
                Map.of("code", "WATER", "label", "水体", "status", "ACTIVE"),
                Map.of("code", "ROAD", "label", "道路用地", "status", "ACTIVE"),
                Map.of("code", "BARE", "label", "裸地", "status", "DISABLED"),
                Map.of("code", "WETLAND", "label", "湿地", "status", "ACTIVE")
        );
        var diff = DictionaryService.diffItems(base, draft);
        assertEquals("沿用", diff.get(0).get("change"));
        assertEquals("原名「道路」", diff.get(1).get("change"));
        assertEquals("停止新增", diff.get(2).get("change"));
        assertEquals("新增代码", diff.get(3).get("change"));
    }

    @Test
    void parsesBomCsvWithQuotes() throws Exception {
        String csv = "\uFEFFcode,label,aliases,parent_code,sort_order,status,description\n"
                + "WATER,水体,\"水面,湖泊\",,10,ACTIVE,自然水域\n";
        var rows = DictionaryService.parseItemsCsv(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
        assertEquals(1, rows.size());
        assertEquals("WATER", rows.get(0).code());
        assertEquals("水面,湖泊", rows.get(0).aliases());
        assertEquals(10, rows.get(0).sortOrder());
    }

    @Test
    void allowsExistingPublishedChineseCodeWhileConstrainingNewCodes() {
        var items = List.of(
                new DictionaryService.ItemRow("表格", "表格", "", "", 10, "ACTIVE", ""),
                new DictionaryService.ItemRow("SPECTRAL_3D", "三维光谱", "", "", 20, "ACTIVE", ""),
                new DictionaryService.ItemRow("非法新码", "不允许", "", "", 30, "ACTIVE", "")
        );
        var errs = DictionaryService.validateItems("FLAT", items, Set.of("表格"));
        assertEquals(1, errs.size(), "expected only the new non-ASCII code to fail: " + errs);
        assertEquals("非法新码", errs.get(0).code());
    }
}
