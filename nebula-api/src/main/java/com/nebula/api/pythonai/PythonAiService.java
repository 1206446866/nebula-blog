package com.nebula.api.pythonai;

/** 启用后供 Java 内部使用的 Python 辅助服务。 */
public interface PythonAiService {
    /**
     * 检查 Python 辅助服务是否能完成凭据校验和 JSON 响应。
     * @return 服务名称与健康状态
     * @throws PythonAiException 调用超时、鉴权失败或返回无效响应时
     */
    Health health();

    /**
     * 使用 Python 整理文本编码与空白，仅供已确认可以传递的素材使用。
     * @param text 非空、最多 6000 个 Unicode 码点的文字
     * @return 整理后的文本、字符数和 Mock 标识
     * @throws IllegalArgumentException 文本无效时
     * @throws PythonAiException 调用超时、鉴权失败或返回无效响应时
     */
    NormalizedText normalize(String text);

    record Health(String status, String service) {}

    record NormalizedText(String provider, String text, Integer characterCount) {}
}
