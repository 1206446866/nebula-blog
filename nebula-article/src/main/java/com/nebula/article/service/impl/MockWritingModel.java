package com.nebula.article.service.impl;

import com.nebula.article.service.WritingModel;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 用确定性规则演示生成、预览和应用流程，素材只在应用进程内处理。 */
@Component
public class MockWritingModel implements WritingModel {
    private static final Pattern LINK = Pattern.compile("!?\\[([^\\]\\r\\n]*)\\]\\([^\\r\\n)]*\\)");
    private static final Pattern MARKER = Pattern.compile("(?m)^\\s*(?:#{1,6}|[-*]>?|>) +");
    private static final Pattern HEADING = Pattern.compile("^#{1,6} +(.+)$");

    @Override
    public String provider() {
        return "mock";
    }

    @Override
    public Output generate(String model, Input input) {
        String prose = plain(input.text());
        String topic = input.title().isBlank() ? shorten(prose.split("[。！？!?\\n]", 2)[0], 36) : shorten(input.title(), 48);
        return switch (input.task()) {
            case TITLE -> response(topic.isBlank() ? "写作记录" : topic + "｜实践笔记");
            case SUMMARY -> response(shorten(prose, 180));
            case OUTLINE -> response(outline(input.text(), topic));
            case TAGS -> {
                String corpus = (input.title() + "\n" + prose).toLowerCase(Locale.ROOT);
                yield new Output("", input.tags().stream()
                        .filter(tag -> corpus.contains(tag.toLowerCase(Locale.ROOT)))
                        .distinct().limit(5).toList());
            }
            case POLISH -> response(polish(input.text()));
            case EXPAND -> response(input.text() + "\n\n理解这一点时，可以从它解决的问题入手。先交代背景，再结合一个具体例子说明它在实际场景中的作用。");
        };
    }

    /** 提取短文本素材，保留链接说明，去掉链接地址和常用 Markdown 标记。 */
    private String plain(String text) {
        String withoutLinks = LINK.matcher(text).replaceAll("$1");
        return MARKER.matcher(withoutLinks).replaceAll("").replaceAll("[`*_]+", "")
                .replaceAll("\\s+", " ").strip();
    }

    /** 优先整理已有标题，短素材则生成通用结构供作者补充。 */
    private String outline(String text, String topic) {
        var headings = text.lines().map(String::strip).map(HEADING::matcher)
                .filter(java.util.regex.Matcher::matches).map(match -> shorten(match.group(1), 60))
                .distinct().limit(6).toList();
        if (headings.size() >= 2) {
            return "## 写作大纲\n\n- " + String.join("\n- ", headings);
        }
        String focus = topic.isBlank() ? "文章主题" : topic;
        return "## 写作大纲\n\n- 背景：介绍" + focus + "\n- 正文：说明关键步骤并补充例子\n- 总结：回顾要点和后续计划";
    }

    /** 保留行首缩进和换行，避免破坏列表及代码块结构。 */
    private String polish(String text) {
        if (text.contains("```") || text.contains("~~~")) return text;
        return String.join("\n", Arrays.stream(text.split("\n", -1))
                .map(line -> line.replaceFirst("^(首先[，,]然后|然后呢)[，,]?", "接着，")
                        .replaceFirst("^总的来说的话[，,]?", "总的来说，")).toList());
    }

    /** 按 Unicode 码点截断以保留完整字符。 */
    private String shorten(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit ? text
                : text.substring(0, text.offsetByCodePoints(0, limit - 1)).stripTrailing() + "…";
    }

    private Output response(String text) {
        return new Output(text, List.of());
    }
}
