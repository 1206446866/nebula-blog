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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.nebula.api.pythonai.PythonAiException.Kind.*;

class PythonAiClient implements PythonAiService {
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private final HttpClient http;
    private final ObjectMapper json;
    private final URI endpoint;
    private final String authorization;
    private final Duration timeout;

    PythonAiClient(PythonAiProperties settings, ObjectMapper json) {
        this.json = json;
        this.endpoint = URI.create("http://127.0.0.1:" + settings.getPort());
        this.authorization = "Bearer " + settings.getToken();
        this.timeout = Duration.ofMillis(settings.getTimeoutMillis());
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout).proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public Health health() {
        Health response = exchange(request("/internal/health").GET().build(), Health.class);
        if (!"ok".equals(response.status()) || !"nebula-ai-python".equals(response.service())) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        return response;
    }

    @Override
    public NormalizedText normalize(String text) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > 6000
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("请输入有效的文本，最多 6000 个字符");
        }
        byte[] body;
        try {
            body = json.writeValueAsBytes(Map.of("text", text));
        } catch (JsonProcessingException failure) {
            throw new PythonAiException(REJECTED);
        }
        var request = request("/internal/text/normalize").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        var response = exchange(request, NormalizedText.class);
        if (!"mock".equals(response.provider()) || response.text() == null || response.characterCount() == null
                || response.text().codePointCount(0, response.text().length()) != response.characterCount()) {
            throw new PythonAiException(INVALID_RESPONSE);
        }
        return response;
    }

    /** 仅向固定的回环服务发送凭据，代理环境和服务器重定向不能改变目的地。 */
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(endpoint.resolve(path)).timeout(timeout)
                .header("Accept", "application/json").header("Authorization", authorization);
    }

    /** 截止时间覆盖整个响应正文，错误映射保留状态含义而省略响应内容。 */
    private <T> T exchange(HttpRequest request, Class<T> type) {
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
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
            throw new PythonAiException(failure.getCause() instanceof HttpTimeoutException ? TIMEOUT : UNAVAILABLE);
        }
        int status = response.statusCode();
        if (status == 401 || status == 403) throw new PythonAiException(AUTHENTICATION);
        if (status == 400 || status == 422) throw new PythonAiException(REJECTED);
        if (status >= 500) throw new PythonAiException(UNAVAILABLE);
        if (status != 200 || response.body().length > MAX_RESPONSE_BYTES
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
}
