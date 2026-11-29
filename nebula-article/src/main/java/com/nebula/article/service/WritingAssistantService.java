package com.nebula.article.service;

import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.vo.WritingPreviewVO;
import com.nebula.article.vo.WritingSuggestionVO;

/** 供写作页生成可预览的建议。 */
public interface WritingAssistantService {
    /**
     * 按请求素材生成建议，新建和已有文章分别检查创建和编辑权限。
     * @param request 任务、可选文章编号及当前编辑素材
     * @return 建议内容、模型标识和用量，外部调用须确认本次预览
     */
    WritingSuggestionVO suggest(WritingSuggestionRequest request);

    /**
     * 按文章权限、任务和标签有效性整理外发素材，绑定当前会话且仅供确认一次。
     * @param request 要核对的任务、文章编号和素材
     * @return 实际外发素材和短期预览编号
     */
    WritingPreviewVO preview(WritingSuggestionRequest request);

    /**
     * 查询是否已配置供写作使用的远端模型，供编辑器在发送素材前显示确认入口。
     * @return 是否可对本次写作请求选择 DeepSeek
     */
    boolean remoteAvailable();
}
