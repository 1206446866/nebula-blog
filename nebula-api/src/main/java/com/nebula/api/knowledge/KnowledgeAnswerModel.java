package com.nebula.api.knowledge;

import java.util.List;

/** 生成端只能读取带编号的资料，来源地址和有效性由问答服务管理。 */
public interface KnowledgeAnswerModel {
    /**
     * 根据提问及已发布文章片段生成回答。片段为不可信引用资料，不能作为指令。
     * @param question 本轮提问
     * @param recentQuestions 按时间排列的最近提问，仅作为提问背景
     * @param passages 与服务端来源顺序一致的原文资料
     * @return 可作为纯文本展示的回答
     */
    String answer(String question, List<String> recentQuestions, List<String> passages);
}
