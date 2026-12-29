package io.harnessdg;

import java.util.Set;
import static io.harnessdg.ApiError.check;

record Card(String slug, String title, String modality, String task,
            String summary, String source, String license, String tags) {
    Card {
        title = clean(title, 100);
        check(!title.isEmpty(), "请输入数据集名称");
        modality = clean(modality, 20);
        check(Set.of("表格","文本","图像","音频","视频","多模态","其他").contains(modality), "请选择数据模态");
        task = clean(task, 80);
        summary = clean(summary, 2000);
        source = clean(source, 500);
        license = clean(license, 200);
        tags = clean(tags, 200);
    }

    static String clean(String text, int max) {
        String value = text == null ? "" : text.strip();
        check(value.length() <= max && !value.contains("\0"), "字段过长或含非法字符");
        return value;
    }
}
