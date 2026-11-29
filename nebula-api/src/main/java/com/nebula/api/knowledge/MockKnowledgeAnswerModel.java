package com.nebula.api.knowledge;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** 通过固定模板摘录原文。资料不会改变回答指令或引用编号。 */
@Component
public class MockKnowledgeAnswerModel implements KnowledgeAnswerModel {
    @Override
    public String answer(String question, List<String> recentQuestions, List<String> passages) {
        var paragraphs = new ArrayList<String>();
        for (int i = 0; i < passages.size(); i++) {
            paragraphs.add("[" + (i + 1) + "] 「" + passages.get(i) + "」");
        }
        return "已发布文章中有这些相关内容。\n\n" + String.join("\n\n", paragraphs);
    }
}
