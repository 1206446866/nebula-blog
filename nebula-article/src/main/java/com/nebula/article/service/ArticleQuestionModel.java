package com.nebula.article.service;

import java.util.List;

/** 从当前文章的文本素材生成回答和引用。 */
public interface ArticleQuestionModel {
    /**
     * 根据本轮问题和近期提问生成回答，引用必须来自本次提供的文章片段。
     * @param question 本轮问题
     * @param previousQuestions 按时间从早到晚的近期提问
     * @param passages 当前已发布文章的文本片段
     * @return 回答和有序引用
     */
    Answer answer(String question, List<String> previousQuestions, List<Passage> passages);

    record Passage(String section, String quote) {}

    record Answer(String text, List<Passage> sources) {}
}
