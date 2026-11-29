package com.nebula.api.pythonai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.nebula.api.pythonai.PythonAiException.Kind.*;

class PythonAiClient implements PythonAiService {
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_EMBEDDING_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_CHUNK_RESPONSE_BYTES = 3 * 1024 * 1024;
    private final HttpClient http;
    private final ObjectMapper json;
    private final URI endpoint;
    private final String authorization;
    private final Duration timeout;
    private final EmbeddingProfile profile;

    PythonAiClient(PythonAiProperties settings, ObjectMapper json) {
        this.json = json;
        this.endpoint = URI.create("http://127.0.0.1:" + settings.getPort());
        this.authorization = "Bearer " + settings.getToken();
        this.timeout = Duration.ofMillis(settings.getTimeoutMillis());
        this.profile = EmbeddingProfile.fromProvider(settings.getEmbeddingProvider());
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout).proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public Health health() {
        Health response = exchange(request("/internal/health").GET().build(), Health.class, MAX_RESPONSE_BYTES);
        if (!"ok".equals(response.status()) || !"nebula-ai-python".equals(response.service())) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        return response;
    }

    @Override
    public EmbeddingBatch embed(List<String> texts) {
        return embed(texts, false);
    }

    @Override
    public EmbeddingBatch embedQuery(String query) {
        return embed(java.util.Collections.singletonList(query), true);
    }

    @Override
    public EmbeddingProfile embeddingProfile() {
        return profile;
    }

    /** 使用当前模型的响应形状，查询指令仅由 BGE 服务按查询用途添加。 */
    private EmbeddingBatch embed(List<String> texts, boolean query) {
        var batch = texts == null ? List.<String>of() : new ArrayList<>(texts);
        validateEmbeddingInput(batch);
        var payload = query && profile == EmbeddingProfile.BGE
                ? Map.of("texts", batch, "purpose", "query") : Map.of("texts", batch);
        int responseBudget = profile == EmbeddingProfile.MOCK ? MAX_RESPONSE_BYTES : MAX_EMBEDDING_RESPONSE_BYTES;
        var response = exchange(jsonRequest("/internal/embedding", payload), EmbeddingBatch.class, responseBudget);
        if (!profile.matches(response)
                || response.vectors() == null || response.vectors().size() != batch.size()
                || response.vectors().stream().anyMatch(vector -> !isUnitVector(vector))) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        return response;
    }

    /** 检查待发送文本的数量、Unicode 有效性和累计长度。 */
    private void validateEmbeddingInput(List<String> texts) {
        if (texts.isEmpty() || texts.size() > MAX_EMBEDDING_TEXTS) {
            throw new IllegalArgumentException("每次需要提供 1 至 16 段文本");
        }
        var encoder = StandardCharsets.UTF_8.newEncoder();
        int remaining = MAX_EMBEDDING_CHARACTERS;
        for (String text : texts) {
            if (text == null || text.length() > 2 * remaining
                    || text.codePoints().allMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85)
                    || !encoder.canEncode(text)) {
                throw new IllegalArgumentException("请输入有效文本，批次合计最多 36 万个字符");
            }
            remaining -= text.codePointCount(0, text.length());
            if (remaining < 0) throw new IllegalArgumentException("批次合计最多 36 万个字符");
        }
    }

    /** 只接受固定形状且有限、非零、归一化的向量。 */
    private boolean isUnitVector(List<Double> vector) {
        if (vector.size() != profile.dimensions()) return false;
        double squaredNorm = 0;
        for (double value : vector) {
            if (!Double.isFinite(value) || Math.abs(value) > 1) return false;
            squaredNorm += value * value;
        }
        return Math.abs(squaredNorm - 1) <= 1e-8;
    }

    @Override
    public NormalizedText normalize(String text) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > 6000
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("请输入有效的文本，最多 6000 个字符");
        }
        var request = jsonRequest("/internal/text/normalize", Map.of("text", text));
        var response = exchange(request, NormalizedText.class, MAX_RESPONSE_BYTES);
        if (!"mock".equals(response.provider()) || response.text() == null || response.characterCount() == null
                || response.text().codePointCount(0, response.text().length()) != response.characterCount()) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        return response;
    }

    @Override
    public MarkdownKnowledge.Document chunkMarkdown(MarkdownKnowledge.Request input) {
        var response = exchange(jsonRequest("/internal/knowledge/chunk", input),
                MarkdownKnowledge.Document.class, MAX_CHUNK_RESPONSE_BYTES);
        if (response.articleId() != input.articleId() || !input.contentVersion().equals(response.contentVersion())
                || !MarkdownKnowledge.PROCESSING_VERSION.equals(response.processingVersion())
                || response.chunkSize() != input.chunkSize() || response.overlap() != input.overlap()
                || response.chunks() == null || response.chunks().size() > MarkdownKnowledge.MAX_CHUNKS) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        long lines = input.markdown().lines().count();
        int previousStart = 1;
        for (int index = 0; index < response.chunks().size(); index++) {
            var chunk = response.chunks().get(index);
            if (!validChunk(chunk, index, input.chunkSize(), previousStart, lines)) {
                throw new PythonAiException(INVALID_RESPONSE);
            }
            previousStart = chunk.startLine();
        }
        return response;
    }

    /** 检查片段顺序、章节和行范围，超长标记只允许用于完整代码块。 */
    private boolean validChunk(MarkdownKnowledge.Chunk chunk, int index, int size, int previousStart, long lines) {
        if (chunk.index() == null || chunk.index() != index || chunk.text() == null || chunk.text().isBlank()
                || chunk.startLine() < previousStart || chunk.endLine() < chunk.startLine() || chunk.endLine() > lines
                || chunk.headings() == null || chunk.headings().size() > 6 || chunk.oversized() == null
                || chunk.headings().stream().anyMatch(label -> label.isBlank() || label.codePointCount(0, label.length()) > 96)) {
            return false;
        }
        boolean over = chunk.text().codePointCount(0, chunk.text().length()) > size;
        return over == chunk.oversized()
                && ("code".equals(chunk.kind()) || ("text".equals(chunk.kind()) && !over));
    }

    /** 使用同一序列化方式构建内部 JSON 请求。 */
    private HttpRequest jsonRequest(String path, Object input) {
        try {
            byte[] body = json.writeValueAsBytes(input);
            return request(path).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        } catch (JsonProcessingException failure) {
            throw new PythonAiException(REJECTED);
        }
    }

    /** 仅向固定的回环服务发送凭据，代理环境和服务器重定向不能改变目的地。 */
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(endpoint.resolve(path)).timeout(timeout)
                .header("Accept", "application/json").header("Authorization", authorization);
    }

    /** 截止时间覆盖整个响应正文，错误映射保留状态含义而省略响应内容。 */
    private <T> T exchange(HttpRequest request, Class<T> type, int maxBytes) {
        var pending = http.sendAsync(request, info -> info.statusCode() == 200
                ? new LimitedBodySubscriber(maxBytes) : HttpResponse.BodySubscribers.replacing(new byte[0]));
        HttpResponse<byte[]> response;
        try {
            response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException failure) {
            pending.cancel(true);
            throw new PythonAiException(TIMEOUT);
        } catch (InterruptedException failure) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new PythonAiException(UNAVAILABLE);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof ResponseTooLarge || cause.getCause() instanceof ResponseTooLarge) {
                throw new PythonAiException(INVALID_RESPONSE);
            }
            throw new PythonAiException(cause instanceof HttpTimeoutException ? TIMEOUT : UNAVAILABLE);
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) throw new PythonAiException(AUTHENTICATION);
        if (status == 409) throw new PythonAiException(STALE_CONTENT);
        if (status == 400 || status == 422) throw new PythonAiException(REJECTED);
        if (status >= 500) throw new PythonAiException(UNAVAILABLE);
        if (status != 200
                || response.headers().firstValue("Content-Type").filter(value -> value.startsWith("application/json")).isEmpty()) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        try {
            T value = json.readValue(response.body(), type);
            if (value == null) throw new PythonAiException(INVALID_RESPONSE);
            return value;
        } catch (IOException failure) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
    }

    /** 在累积响应字节之前执行上限，避免意外的大响应占满内存。 */
    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private int remaining;
        private Flow.Subscription subscription;

        private LimitedBodySubscriber(int limit) {
            remaining = limit;
        }

        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        @Override public void onError(Throwable failure) { delegate.onError(failure); }
        @Override public void onComplete() { delegate.onComplete(); }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    delegate.onError(new ResponseTooLarge());
                    subscription.cancel();
                    return;
                }
                remaining -= buffer.remaining();
            }
            delegate.onNext(buffers);
        }
    }

    private static final class ResponseTooLarge extends IOException {}
}
