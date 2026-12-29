package io.harnessdg.common.model;

import static io.harnessdg.common.exception.ApiError.check;

public record Card(String slug, String title, String modality, String category, String task,
                   String summary, String readmeMd, String source, String license, String tags) {
    public Card(String slug, String title, String modality, String task,
                String summary, String source, String license, String tags) {
        this(slug, title, modality, "", task, summary, "", source, license, tags);
    }

    public Card {
        title = clean(title, 100);
        check(!title.isEmpty(), "请输入数据集名称");
        modality = clean(modality, 40);
        check(!modality.isEmpty(), "请选择数据模态");
        category = clean(category, 64);
        task = clean(task, 80);
        summary = clean(summary, 2000);
        readmeMd = clean(readmeMd, 64000);
        source = clean(source, 500);
        license = clean(license, 200);
        tags = clean(tags, 200);
    }

    public static String clean(String text, int max) {
        String value = text == null ? "" : text.strip();
        check(value.length() <= max && !value.contains("\0"), "字段过长或含非法字符");
        return value;
    }
}
