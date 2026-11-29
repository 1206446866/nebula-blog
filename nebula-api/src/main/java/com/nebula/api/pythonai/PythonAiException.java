package com.nebula.api.pythonai;

import lombok.Getter;

/** 供 Java 调用方区分故障，异常信息不包含内网响应正文或凭据。 */
@Getter
public class PythonAiException extends RuntimeException {
    private final Kind kind;

    PythonAiException(Kind kind) {
        super(kind.message);
        this.kind = kind;
    }

    public enum Kind {
        TIMEOUT("Python 辅助服务响应超时"),
        UNAVAILABLE("Python 辅助服务暂时不可用"),
        AUTHENTICATION("Python 辅助服务身份验证失败"),
        REJECTED("Python 辅助服务拒绝了请求"),
        STALE_CONTENT("文章正文版本已变化，请重新处理"),
        INVALID_RESPONSE("Python 辅助服务响应无效");

        private final String message;

        Kind(String message) {
            this.message = message;
        }
    }
}
