package com.nebula.api.generation;

import com.nebula.common.generation.GenerationException;
import com.nebula.common.generation.TextGenerationModel;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.deepseek.api.ResponseFormat;
import org.springframework.core.codec.CodecException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static com.nebula.common.generation.GenerationException.Kind.*;

/** 使用 Spring AI 的原始 DeepSeek 协议适配，避免框架自动重试及提示词诊断日志。 */
@Slf4j
class DeepSeekGenerationModel implements TextGenerationModel {
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final int MAX_OUTPUT_LENGTH = 32_768;
    private static final int MAX_CHUNKS = 8192;
    private static final long RATE_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final DeepSeekApi api;
    private final Duration timeout;
    private final String model;
    private final int maxTokens;
    private final double temperature;
    private final ThreadPoolExecutor workers;
    private final int requestsPerMinute;
    private final ArrayDeque<Long> starts = new ArrayDeque<>();

    DeepSeekGenerationModel(GenerationProperties settings, String baseUrl) {
        this.timeout = Duration.ofMillis(settings.getTimeoutMillis());
        this.model = settings.getModel();
        this.maxTokens = settings.getMaxOutputTokens();
        this.temperature = settings.getTemperature().doubleValue();
        this.requestsPerMinute = settings.getRequestsPerMinute();
        this.workers = new ThreadPoolExecutor(0, settings.getConcurrency(), 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), job -> new Thread(job, "nebula-deepseek"));
        var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(Math.min(3000, timeout.toMillis()))).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(timeout);
        var connector = new JdkClientHttpConnector(client);
        connector.setReadTimeout(timeout);
        var http = RestClient.builder().requestFactory(factory)
                .requestInterceptor((request, body, execution) -> readResponse(execution.execute(request, body)));
        var events = WebClient.builder().clientConnector(connector)
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_RESPONSE_BYTES))
                .filter((request, next) -> next.exchange(request).flatMap(response -> {
                    int status = response.statusCode().value();
                    if (status != 200) return response.releaseBody().then(Mono.error(httpError(status, response.headers().asHttpHeaders())));
                    if (response.headers().contentType().filter(MediaType.TEXT_EVENT_STREAM::isCompatibleWith).isEmpty()) {
                        return response.releaseBody().then(Mono.error(new GenerationException(PROTOCOL)));
                    }
                    return Mono.just(response);
                }));
        this.api = DeepSeekApi.builder().baseUrl(baseUrl).apiKey(settings.getApiKey())
                .restClientBuilder(http).webClientBuilder(events).build();
    }

    @Override
    public boolean usesExternalService() {
        return true;
    }

    @Override
    public Result generate(Request input) {
        var request = request(input, false);
        return execute(() -> {
            var response = api.chatCompletionEntity(request).getBody();
            if (response == null || response.choices() == null || response.choices().size() != 1) {
                throw new GenerationException(PROTOCOL);
            }
            var choice = response.choices().get(0);
            if (!Integer.valueOf(0).equals(choice.index()) || choice.message() == null
                    || choice.message().role() != DeepSeekApi.ChatCompletionMessage.Role.ASSISTANT) {
                throw new GenerationException(PROTOCOL);
            }
            Finish reason = finish(choice.finishReason());
            return result(choice.message().content(), reason, usage(response.usage()));
        }, new AtomicBoolean());
    }

    @Override
    public Result stream(Request input, Consumer<String> onText) {
        var request = request(input, true);
        Objects.requireNonNull(onText);
        var cancelled = new AtomicBoolean();
        return execute(() -> {
            var buffer = new StreamBuffer(onText, cancelled);
            api.chatCompletionStreamRaw(request).doOnNext(buffer::append).then().block();
            return result(buffer.text.toString(), buffer.finish, buffer.usage);
        }, cancelled);
    }

    /** 只有调用方明确允许外发的素材才能进入远端请求，保持工具和思考模式关闭。 */
    private DeepSeekApi.ChatCompletionRequest request(Request request, boolean stream) {
        if (request.disclosure() != Disclosure.EXTERNAL_ALLOWED) throw new GenerationException(LOCAL_ONLY);
        var messages = request.messages().stream().map(message -> new DeepSeekApi.ChatCompletionMessage(message.text(),
                DeepSeekApi.ChatCompletionMessage.Role.valueOf(message.role().name()))).toList();
        var builder = DeepSeekApi.ChatCompletionRequest.builder().messages(messages).model(model).stream(stream)
                .maxTokens(maxTokens).temperature(temperature)
                .thinking(DeepSeekApi.ChatCompletionRequest.Thinking.DISABLED);
        if (request.format() == OutputFormat.JSON_OBJECT) {
            builder.responseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build());
        }
        return builder.build();
    }

    /** 统一限制调用并发和总时长，超时或取消后停止继续接收增量。 */
    private Result execute(Callable<Result> action, AtomicBoolean cancelled) {
        if (Thread.currentThread().isInterrupted()) throw new GenerationException(CANCELLED);
        java.util.concurrent.Future<Result> future;
        try {
            future = workers.submit(() -> {
                reserveStart();
                return action.call();
            });
        } catch (RejectedExecutionException busy) {
            throw new GenerationException(BUSY, 1);
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException failure) {
            cancelled.set(true);
            future.cancel(true);
            throw new GenerationException(TIMEOUT);
        } catch (InterruptedException failure) {
            cancelled.set(true);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new GenerationException(CANCELLED);
        } catch (ExecutionException failure) {
            throw safeFailure(failure.getCause());
        }
    }

    /** 限制单进程滚动一分钟内真正开始的远端请求。 */
    private synchronized void reserveStart() {
        long now = System.nanoTime();
        while (!starts.isEmpty() && now - starts.getFirst() >= RATE_WINDOW_NANOS) starts.removeFirst();
        if (starts.size() >= requestsPerMinute) {
            long remaining = RATE_WINDOW_NANOS - (now - starts.getFirst());
            int seconds = (int) ((remaining - 1) / TimeUnit.SECONDS.toNanos(1) + 1);
            throw new GenerationException(RATE_LIMITED, seconds);
        }
        starts.addLast(now);
    }

    /** 保留明确故障分类，忽略可能包含远端正文或鉴权元数据的异常详情。 */
    private GenerationException safeFailure(Throwable failure) {
        if (failure instanceof GenerationException known) return known;
        boolean transport = false;
        for (Throwable reason = failure; reason != null; reason = reason.getCause()) {
            if (reason instanceof GenerationException known) return known;
            if (reason instanceof InterruptedException || reason instanceof java.util.concurrent.CancellationException) {
                return new GenerationException(CANCELLED);
            }
            if (reason instanceof HttpTimeoutException || reason instanceof TimeoutException) {
                return new GenerationException(TIMEOUT);
            }
            if (reason instanceof CodecException) return new GenerationException(PROTOCOL);
            transport |= reason instanceof ResourceAccessException || reason instanceof WebClientRequestException
                    || reason instanceof IOException;
        }
        return new GenerationException(transport ? UNAVAILABLE : PROTOCOL);
    }

    /** 非流式响应只读取有界 JSON，失败响应只检查状态与重试头。 */
    private ClientHttpResponse readResponse(ClientHttpResponse response) throws IOException {
        try (response) {
            int status = response.getStatusCode().value();
            HttpHeaders headers = response.getHeaders();
            if (status != 200) throw httpError(status, headers);
            if (headers.getContentType() == null || !MediaType.APPLICATION_JSON.isCompatibleWith(headers.getContentType())
                    || headers.getContentLength() > MAX_RESPONSE_BYTES) throw new GenerationException(PROTOCOL);
            byte[] content = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (content.length > MAX_RESPONSE_BYTES) throw new GenerationException(PROTOCOL);
            return new BufferedResponse(headers, content);
        }
    }

    /** 上游状态码统一映射为应用可识别的有限分类。 */
    private GenerationException httpError(int status, HttpHeaders headers) {
        return switch (status) {
            case 400, 422 -> new GenerationException(REJECTED);
            case 401, 403 -> new GenerationException(AUTHENTICATION);
            case 402 -> new GenerationException(QUOTA);
            case 429 -> new GenerationException(RATE_LIMITED, retryAfter(headers.getFirst(HttpHeaders.RETRY_AFTER)));
            case 408, 504 -> new GenerationException(TIMEOUT);
            default -> new GenerationException(status >= 500 ? UNAVAILABLE : PROTOCOL);
        };
    }

    /** 将秒数提示限制在应用使用的范围内。 */
    private int retryAfter(String value) {
        if (value == null || !value.matches("[0-9]{1,9}")) return 2;
        return Math.min(60, Math.max(1, Integer.parseInt(value)));
    }

    /** 只接收完整文本或明确标记达到输出上限的文本结束状态。 */
    private Finish finish(DeepSeekApi.ChatCompletionFinishReason reason) {
        if (reason == DeepSeekApi.ChatCompletionFinishReason.STOP) return Finish.STOP;
        if (reason == DeepSeekApi.ChatCompletionFinishReason.LENGTH) return Finish.LENGTH;
        throw new GenerationException(reason == DeepSeekApi.ChatCompletionFinishReason.CONTENT_FILTER ? REJECTED : PROTOCOL);
    }

    /** 保留服务端返回的累计用量，缺省时交给调用方处理。 */
    private Usage usage(DeepSeekApi.Usage reported) {
        if (reported == null || reported.promptTokens() == null || reported.completionTokens() == null
                || reported.totalTokens() == null) return null;
        var details = reported.promptTokensDetails();
        return new Usage(reported.promptTokens(), reported.completionTokens(), reported.totalTokens(),
                details == null ? null : details.cachedTokens());
    }

    /** 校验完整正文，避免把空回复或中断流作为成功返回。 */
    private Result result(String text, Finish finish, Usage usage) {
        if (usage != null) {
            log.info("DeepSeek 返回用量 inputTokens={} outputTokens={} totalTokens={}",
                    usage.inputTokens(), usage.outputTokens(), usage.totalTokens());
        }
        if (text == null || text.isBlank() || text.length() > MAX_OUTPUT_LENGTH || finish == null) {
            throw new GenerationException(PROTOCOL);
        }
        return new Result(text, model, finish, usage);
    }

    /** 关闭应用时取消当前生成。 */
    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }

    /** 每个流独立记录正文、结束标记和最后一份用量，不输出推理字段。 */
    private final class StreamBuffer {
        private final Consumer<String> onText;
        private final AtomicBoolean cancelled;
        private final StringBuilder text = new StringBuilder();
        private Finish finish;
        private Usage usage;
        private int chunks;

        private StreamBuffer(Consumer<String> onText, AtomicBoolean cancelled) {
            this.onText = onText;
            this.cancelled = cancelled;
        }

        private void append(DeepSeekApi.ChatCompletionChunk chunk) {
            if (cancelled.get()) throw new GenerationException(CANCELLED);
            List<DeepSeekApi.ChatCompletionChunk.ChunkChoice> choices = chunk.choices();
            if (++chunks > MAX_CHUNKS || choices == null || choices.size() > 1) throw new GenerationException(PROTOCOL);
            if (chunk.usage() != null) usage = usage(chunk.usage());
            if (choices.isEmpty()) return;
            var choice = choices.get(0);
            if (!Integer.valueOf(0).equals(choice.index()) || finish != null) throw new GenerationException(PROTOCOL);
            if (choice.finishReason() != null) finish = finish(choice.finishReason());
            var delta = choice.delta();
            if (delta != null && delta.toolCalls() != null && !delta.toolCalls().isEmpty()) throw new GenerationException(PROTOCOL);
            String part = delta == null ? null : delta.content();
            if (part == null || part.isEmpty()) return;
            if (part.length() > MAX_OUTPUT_LENGTH - text.length()) throw new GenerationException(PROTOCOL);
            text.append(part);
            onText.accept(part);
        }
    }

    /** 有界响应交给 Spring AI 反序列化，只使用 HTTP 成功状态。 */
    private record BufferedResponse(HttpHeaders headers, byte[] body) implements ClientHttpResponse {
        @Override public org.springframework.http.HttpStatusCode getStatusCode() { return org.springframework.http.HttpStatus.OK; }
        @Override public String getStatusText() { return ""; }
        @Override public HttpHeaders getHeaders() { return headers; }
        @Override public java.io.InputStream getBody() { return new java.io.ByteArrayInputStream(body); }
        @Override public void close() {}
    }
}
