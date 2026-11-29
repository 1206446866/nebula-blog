package com.nebula.article.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nebula.article.service.WritingModel;
import com.nebula.common.exception.ResourceLimitException;
import com.nebula.common.redis.RedisService;
import com.nebula.common.security.ResourceLimitProperties;
import com.nebula.common.util.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 仅短期保存素材摘要，确认时原子核对并消耗当次预览。 */
@Component
@RequiredArgsConstructor
public class WritingConsent {
    private final RedisService redis;
    private final ResourceLimitProperties resources;
    private final ObjectMapper json;

    /** 将当前会话、文章、任务和实际外发素材绑定到一次性预览。 */
    String preview(Long articleId, WritingModel.Input input) {
        String id = UUID.randomUUID().toString();
        if (!redis.setIfAbsent(key(id), fingerprint(id, articleId, input), 120, TimeUnit.SECONDS)) {
            throw new ResourceLimitException(503, 2, "暂时无法准备外发预览");
        }
        return id;
    }

    /** 只有原快照在同一会话中的首次确认可以调用上游。 */
    void confirm(String id, Long articleId, WritingModel.Input input) {
        if (id == null || !redis.deleteIfValue(key(id), fingerprint(id, articleId, input))) {
            throw new ResourceLimitException(409, 1, "外发预览已失效，请重新核对并确认");
        }
    }

    /** 存储键不含可被客户端使用的预览编号或原始会话标识。 */
    private String key(String id) {
        var author = SecurityUtils.getLoginUser();
        if (author == null || author.getSessionId() == null || author.getSessionId().isBlank()) {
            throw new AccessDeniedException("外发预览需要有效的登录会话");
        }
        return resources.getKeyPrefix() + "writing-consent:" + digest(List.of(author.getUserId(), author.getSessionId(), id));
    }

    /** 用独立的 JSON 字段区分文章、任务、文本和候选标签。 */
    private String fingerprint(String id, Long articleId, WritingModel.Input input) {
        return digest(List.of(id, articleId == null ? "new" : articleId, input.task(), input.title(), input.text(), input.tags()));
    }

    /** 序列化异常不回显素材。 */
    private String digest(List<?> fields) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(fields)));
        } catch (JsonProcessingException failure) {
            throw new ResourceLimitException(400, 1, "无法识别外发素材");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法计算外发素材摘要", failure);
        }
    }
}
