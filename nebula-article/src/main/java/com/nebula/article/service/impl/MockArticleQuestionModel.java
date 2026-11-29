package com.nebula.article.service.impl;

import com.nebula.article.service.ArticleQuestionModel;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 用有限的词组匹配演示问答，有相关引文时才返回原文片段。 */
@Component
public class MockArticleQuestionModel implements ArticleQuestionModel {
    private static final Pattern TERMS = Pattern.compile("[\\p{IsLatin}\\p{N}]{2,}|[\\p{IsHan}]{2,}");
    private static final Set<String> COMMON = Set.of("文章", "正文", "这篇", "请问", "什么", "怎么", "如何",
            "解释", "一下", "为什", "关于", "能否", "what", "about", "does", "the", "how", "this");
    private static final Pattern SUMMARY = Pattern.compile("总结|概括|主要内容|讲了什么|summari[sz]e|summary",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOLLOW_UP = Pattern.compile("^(它|这一点|这一步|这个做法|继续|再|展开|还有|还能|上面|刚才|tell me more|what about)",
            Pattern.CASE_INSENSITIVE);

    @Override
    public Answer answer(String question, List<String> previousQuestions, List<Passage> passages) {
        List<Passage> selected;
        if (SUMMARY.matcher(question).find()) {
            selected = passages.stream().limit(3).toList();
        } else {
            var current = terms(question);
            var previous = FOLLOW_UP.matcher(question).find() ? historyTerms(previousQuestions) : Set.<String>of();
            selected = passages.stream().map(passage -> new Match(passage, score(passage, current, previous)))
                    .filter(match -> match.score() > 0).sorted(Comparator.comparingInt(Match::score).reversed())
                    .limit(3).map(Match::passage).toList();
        }
        if (selected.isEmpty()) return new Answer("在当前文章的可用正文中没有找到相关内容。可以试着用原文的关键词提问。", List.of());
        var lines = new ArrayList<String>();
        for (int index = 0; index < selected.size(); index++) {
            lines.add("[" + (index + 1) + "] " + selected.get(index).quote());
        }
        return new Answer("原文提到：\n" + String.join("\n\n", lines), selected);
    }

    /** 跳过只有承接措辞的历史提问，连续追问仍能引用最近的主题。 */
    private Set<String> historyTerms(List<String> history) {
        for (int index = history.size() - 1; index >= 0; index--) {
            String previous = history.get(index);
            if (!FOLLOW_UP.matcher(previous).find()) return terms(previous);
        }
        return Set.of();
    }

    /** 用简短中文词组和完整拉丁词比较，常见提问词不参与排序。 */
    private Set<String> terms(String text) {
        var result = new LinkedHashSet<String>();
        var matcher = TERMS.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find() && result.size() < 32) {
            String word = matcher.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] chars = word.codePoints().toArray();
                for (int i = 0; i < chars.length - 1 && result.size() < 32; i++) {
                    String pair = new String(chars, i, 2);
                    if (!COMMON.contains(pair)) result.add(pair);
                }
            } else if (!COMMON.contains(word)) result.add(word);
        }
        return result;
    }

    /** 本轮词组优先，追问时近期主题补充定位。 */
    private int score(Passage passage, Set<String> current, Set<String> previous) {
        String text = (passage.section() + " " + passage.quote()).toLowerCase(Locale.ROOT);
        return 3 * (int) current.stream().filter(text::contains).count()
                + (int) previous.stream().filter(text::contains).count();
    }

    private record Match(Passage passage, int score) {}
}
