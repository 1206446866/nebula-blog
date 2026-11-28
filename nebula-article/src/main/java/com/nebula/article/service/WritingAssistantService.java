package com.nebula.article.service;

import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.vo.WritingSuggestionVO;

/** 供写作页生成可预览的建议。 */
public interface WritingAssistantService {
    /**
     * 按请求素材生成建议，新建和已有文章分别检查创建和编辑权限。
     * @param request 任务、可选文章编号及当前编辑素材
     * @return 建议内容、模型标识和估算用量
     */
    WritingSuggestionVO suggest(WritingSuggestionRequest request);
}
