package com.nebula.common.generation;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** 业务层使用的文本生成接口，调用方负责判断素材是否可发给外部模型。 */
public interface TextGenerationModel {
    /**
     * 判断该实现是否会把明确授权的素材发送给外部服务。
     * @return 外部提供方返回 true，本地实现返回 false
     */
    default boolean usesExternalService() {
        return false;
    }

    /**
     * 生成一份完整回答。
     * @param request 有序消息与素材传输授权
     * @return 回答、结束原因及供应方提供的用量
     * @throws GenerationException 调用未授权、超限或模型未能正常完成时
     */
    Result generate(Request request);

    /**
     * 按收到的顺序传递正文增量，正常结束后返回完整回答及用量。
     * @param request 有序消息与素材传输授权
     * @param onText 接收正文增量的短回调，部分正文不能当作已完成的回答
     * @return 回答、结束原因及供应方提供的用量
     * @throws GenerationException 请求失败、超时或被取消时
     */
    Result stream(Request request, Consumer<String> onText);

    enum Role { SYSTEM, USER, ASSISTANT }

    enum Disclosure { LOCAL_ONLY, EXTERNAL_ALLOWED }

    enum OutputFormat { TEXT, JSON_OBJECT }

    enum Finish { STOP, LENGTH }

    record Message(Role role, String text) {
        public Message {
            Objects.requireNonNull(role, "消息角色不能为空");
            if (text == null || text.isBlank()) throw new IllegalArgumentException("消息正文不能为空");
        }

        @Override
        public String toString() { return "Message[" + role + "]"; }
    }

    /** 默认仅限本地，显式允许外发前应确认资料传输授权。 */
    record Request(List<Message> messages, Disclosure disclosure, OutputFormat format) {
        public Request(List<Message> messages) {
            this(messages, Disclosure.LOCAL_ONLY, OutputFormat.TEXT);
        }

        public Request(List<Message> messages, Disclosure disclosure) {
            this(messages, disclosure, OutputFormat.TEXT);
        }

        public Request {
            Objects.requireNonNull(disclosure, "素材传输授权不能为空");
            Objects.requireNonNull(format, "输出格式不能为空");
            if (messages == null || messages.isEmpty() || messages.size() > 24) {
                throw new IllegalArgumentException("每次需要 1 至 24 条消息");
            }
            messages = List.copyOf(messages);
            long size = messages.stream().map(Message::text).mapToLong(text -> text.codePointCount(0, text.length())).sum();
            if (size > 16_000) throw new IllegalArgumentException("生成请求最多 16000 个 Unicode 码点");
        }

        @Override
        public String toString() {
            return "Request[messages=" + messages.size() + ", disclosure=" + disclosure + ", format=" + format + "]";
        }
    }

    /** 缓存命中量可缺省，所有数字均使用供应方返回值。 */
    record Usage(int inputTokens, int outputTokens, int totalTokens, Integer cachedInputTokens) {
        public Usage {
            if (inputTokens < 0 || outputTokens < 0 || totalTokens < inputTokens || totalTokens < outputTokens
                    || (cachedInputTokens != null && (cachedInputTokens < 0 || cachedInputTokens > inputTokens))) {
                throw new IllegalArgumentException("生成用量无效");
            }
        }
    }

    /** 供应方未提供用量时 usage 为空。 */
    record Result(String text, String model, Finish finish, Usage usage) {
        @Override
        public String toString() { return "Result[model=" + model + ", finish=" + finish + ", usage=" + usage + "]"; }
    }
}
