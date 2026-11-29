package com.nebula.common.generation;

/** 生成失败只暴露固定分类和重试提示，可安全用于调用方日志。 */
public final class GenerationException extends RuntimeException {
    public enum Kind {
        LOCAL_ONLY("资料仅限本地处理"),
        BUSY("生成服务繁忙"),
        AUTHENTICATION("生成服务凭据无效"),
        QUOTA("生成服务余额或用量额度不足"),
        RATE_LIMITED("生成服务调用过于频繁"),
        REJECTED("生成请求被模型拒绝"),
        UNAVAILABLE("生成服务暂时不可用"),
        TIMEOUT("生成请求超时"),
        CANCELLED("生成请求已取消"),
        PROTOCOL("生成服务返回不完整或无效的响应");

        private final String message;

        Kind(String message) {
            this.message = message;
        }
    }

    private final Kind kind;
    private final Integer retryAfterSeconds;

    public GenerationException(Kind kind) {
        this(kind, null);
    }

    public GenerationException(Kind kind, Integer retryAfterSeconds) {
        super(kind.message);
        this.kind = kind;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public Kind kind() { return kind; }

    public Integer retryAfterSeconds() { return retryAfterSeconds; }
}
