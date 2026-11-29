package com.nebula.api.generation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.dto.WritingSuggestionRequest.Task;
import com.nebula.article.service.ArticleService;
import com.nebula.article.service.impl.MockWritingModel;
import com.nebula.article.service.impl.RemoteWritingModel;
import com.nebula.article.service.impl.WritingAssistantProperties;
import com.nebula.article.service.impl.WritingAssistantServiceImpl;
import com.nebula.article.service.impl.WritingConsent;
import com.nebula.common.exception.ResourceLimitException;
import com.nebula.common.generation.GenerationException;
import com.nebula.common.generation.TextGenerationModel;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import com.nebula.tag.service.TagService;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.nebula.common.generation.GenerationException.Kind.*;
import static com.nebula.common.generation.TextGenerationModel.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeepSeekGenerationModelTest {
    private static final String KEY = "sk-nebula-loopback-test-only";
    private static final String TEXT = "请求素材，仅供本地模拟";
    private static final ObjectMapper CODEC = new ObjectMapper();
    private static final Request REMOTE = new Request(List.of(new Message(Role.SYSTEM, "用一句话回答"),
            new Message(Role.USER, TEXT)), Disclosure.EXTERNAL_ALLOWED);
    private static final String JSON = """
            {"id":"fixture","model":"deepseek-v4.1-flash","choices":[{"index":0,"finish_reason":"stop",
            "message":{"role":"assistant","content":"模拟回答","reasoning_content":"不应返回的推理"}}],
            "usage":{"prompt_tokens":13,"completion_tokens":5,"total_tokens":18,"prompt_tokens_details":{"cached_tokens":6}}}
            """;
    private static final String PART = """
            data: {"id":"fixture","choices":[{"index":0,"delta":{"role":"assistant","content":"首","reasoning_content":"不应返回的推理"},"finish_reason":null}]}

            """;
    private static final String END = """
            data: {"id":"fixture","choices":[{"index":0,"delta":{"content":"段"},"finish_reason":null}]}

            data: {"id":"fixture","choices":[{"index":0,"delta":{},"finish_reason":"length"}],
            """.stripTrailing() + """
            "usage":{"prompt_tokens":13,"completion_tokens":5,"total_tokens":18}}

            data: [DONE]

            """;
    private final AtomicReference<WireHandler> reply = new AtomicReference<>();
    private final AtomicReference<JsonNode> sent = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<java.util.Set<String>> headerNames = new AtomicReference<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger redirects = new AtomicInteger();
    private final List<DeepSeekGenerationModel> models = new ArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.incrementAndGet();
            try (exchange) {
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                headerNames.set(exchange.getRequestHeaders().keySet().stream().map(name -> name.toLowerCase(java.util.Locale.ROOT))
                        .collect(java.util.stream.Collectors.toSet()));
                sent.set(CODEC.readTree(exchange.getRequestBody()));
                reply.get().respond(exchange);
            }
        });
        server.createContext("/other", exchange -> {
            redirects.incrementAndGet();
            try (exchange) { send(exchange, 200, "application/json", JSON); }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        models.forEach(DeepSeekGenerationModel::shutdown);
        server.stop(0);
    }

    @Test
    void defaultMockAndCredentialValidationDoNotCallAnyEndpoint() {
        var context = new ApplicationContextRunner().withUserConfiguration(GenerationConfiguration.class);
        context.run(app -> {
            var local = app.getBean(TextGenerationModel.class);
            var request = new Request(List.of(new Message(Role.USER, TEXT)));
            assertFalse(request.toString().contains(TEXT));
            assertFalse(request.messages().get(0).toString().contains(TEXT));
            assertEquals("mock", local.generate(request).model());
            assertNull(local.generate(request).usage());
        });
        context.withPropertyValues("nebula.generation.provider=deepseek", "nebula.generation.api-key=invalid").run(app -> {
            assertNotNull(app.getStartupFailure());
            assertTrue(app.getStartupFailure().getMessage().contains("DEEPSEEK_API_KEY"));
        });
        context.withPropertyValues("nebula.generation.provider=deepseek", "nebula.generation.api-key=" + KEY)
                .run(app -> assertInstanceOf(DeepSeekGenerationModel.class, app.getBean(TextGenerationModel.class)));
        assertEquals(0, requests.get());
    }

    @Test
    void localOnlyMaterialsNeverReachDeepSeek() {
        var model = model(3000, 2);
        var local = new Request(REMOTE.messages());
        assertEquals(LOCAL_ONLY, assertThrows(GenerationException.class, () -> model.generate(local)).kind());
        assertEquals(LOCAL_ONLY, assertThrows(GenerationException.class, () -> model.stream(local, value -> fail())).kind());
        assertEquals(0, requests.get());
    }

    @Test
    void sendsConfiguredCompletionAndReturnsUsageWithoutReasoning() {
        reply.set(exchange -> send(exchange, 200, "application/json", JSON));
        var result = model(3500, 2).generate(REMOTE);
        assertEquals("模拟回答", result.text());
        assertEquals(Finish.STOP, result.finish());
        assertEquals(new Usage(13, 5, 18, 6), result.usage());
        assertEquals("Bearer " + KEY, auth.get());
        assertEquals("deepseek-flash", sent.get().path("model").asText());
        assertEquals("disabled", sent.get().path("thinking").path("type").asText());
        assertEquals(120, sent.get().path("max_tokens").asInt());
        assertEquals(0.25, sent.get().path("temperature").asDouble());
        assertFalse(sent.get().path("stream").asBoolean());
        assertFalse(sent.get().has("tools"));
        assertEquals(TEXT, sent.get().path("messages").get(1).path("content").asText());
        assertEquals(1, requests.get());
    }

    @Test
    void acceptsSplitUtf8ChunksAndUsageAttachedToTheFinalChoice() {
        reply.set(exchange -> {
            byte[] bytes = (": keep-alive\n\n" + PART + END).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            for (int offset = 0; offset < bytes.length; offset += 3) {
                exchange.getResponseBody().write(bytes, offset, Math.min(3, bytes.length - offset));
                exchange.getResponseBody().flush();
            }
        });
        var deltas = new ArrayList<String>();
        var result = model(4500, 2).stream(REMOTE, deltas::add);
        assertEquals(List.of("首", "段"), deltas);
        assertEquals("首段", result.text());
        assertEquals(Finish.LENGTH, result.finish());
        assertEquals(new Usage(13, 5, 18, null), result.usage());
        assertTrue(sent.get().path("stream").asBoolean());
    }

    @Test
    void reportsMissingUsageWithoutFillingInNumbersAndRejectsStreamWithoutFinish() {
        var model = model(3000, 2);
        reply.set(exchange -> send(exchange, 200, "application/json", """
                {"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"回答"}}]}
                """));
        assertNull(model.generate(REMOTE).usage());
        reply.set(exchange -> send(exchange, 200, "text/event-stream", PART));
        var deltas = new ArrayList<String>();
        assertEquals(PROTOCOL, assertThrows(GenerationException.class, () -> model.stream(REMOTE, deltas::add)).kind());
        assertEquals(List.of("首"), deltas);
    }

    @Test
    void sanitizesErrorsAndDoesNotFollowRedirectsOrRetry() {
        var model = model(3500, 4);
        var outcomes = Map.of(401, AUTHENTICATION, 402, QUOTA, 422, REJECTED, 429, RATE_LIMITED, 500, UNAVAILABLE);
        for (var entry : outcomes.entrySet()) {
            reply.set(exchange -> {
                exchange.getResponseHeaders().set("Retry-After", "33");
                send(exchange, entry.getKey(), "application/json", TEXT + KEY);
            });
            var sync = assertThrows(GenerationException.class, () -> model.generate(REMOTE));
            var stream = assertThrows(GenerationException.class, () -> model.stream(REMOTE, value -> fail()));
            for (var error : List.of(sync, stream)) {
                assertEquals(entry.getValue(), error.kind());
                assertNull(error.getCause());
                assertFalse(error.getMessage().contains(TEXT) || error.getMessage().contains(KEY));
                if (error.kind() == RATE_LIMITED) assertEquals(33, error.retryAfterSeconds());
            }
        }
        reply.set(exchange -> {
            exchange.getResponseHeaders().set("Location", "/other");
            send(exchange, 307, "application/json", "");
        });
        assertEquals(PROTOCOL, assertThrows(GenerationException.class, () -> model.generate(REMOTE)).kind());
        assertEquals(0, redirects.get());
        assertEquals(2 * outcomes.size() + 1, requests.get());
    }

    @Test
    void rejectsUnexpectedContentTypeAndOversizedBody() {
        var model = model(3500, 2);
        reply.set(exchange -> send(exchange, 200, "text/html", JSON));
        assertEquals(PROTOCOL, assertThrows(GenerationException.class, () -> model.stream(REMOTE, value -> fail())).kind());
        reply.set(exchange -> send(exchange, 200, "application/json", "x".repeat(512 * 1024 + 1)));
        assertEquals(PROTOCOL, assertThrows(GenerationException.class, () -> model.generate(REMOTE)).kind());
    }

    @Test
    void rateLimitStopsBeforeSendingTheSecondRequest() {
        var model = model(3500, 2, 1);
        reply.set(exchange -> send(exchange, 200, "application/json", JSON));
        assertEquals("模拟回答", model.generate(REMOTE).text());
        var failure = assertThrows(GenerationException.class, () -> model.generate(REMOTE));
        assertEquals(RATE_LIMITED, failure.kind());
        assertTrue(failure.retryAfterSeconds() >= 1 && failure.retryAfterSeconds() <= 60);
        assertEquals(1, requests.get());
    }

    @Test
    void writingTasksUseVerifiedMaterialAndStructuredOutputOverLoopback() throws Exception {
        var generation = model(4500, 2);
        var beans = new StaticListableBeanFactory(Map.of("generation", generation));
        var catalog = mock(TagService.class);
        var articles = mock(ArticleService.class);
        var assistant = new WritingAssistantServiceImpl(articles, new MockWritingModel(),
                new WritingAssistantProperties(), new RemoteWritingModel(beans.getBeanProvider(TextGenerationModel.class), CODEC),
                catalog, mock(WritingConsent.class));
        try {
            assertEquals("mock", assistant.suggest(new WritingSuggestionRequest(null, Task.TITLE, "本地标题", "正文", null)).provider());
            assertEquals(0, requests.get());
            respondWith("{\"titles\":[\"建议甲\",\"建议乙\",\"建议甲\"]}", "stop");
            var titles = assistant.suggest(new WritingSuggestionRequest(37L, Task.TITLE, "标题素材", TEXT, null, true, null));
            assertEquals(List.of("建议甲", "建议乙"), titles.titles());
            assertEquals("建议甲", titles.text());
            assertEquals(18, titles.usage().totalTokens());
            assertEquals("deepseek", titles.provider());
            assertEquals("json_object", sent.get().path("response_format").path("type").asText());
            var material = CODEC.readTree(sent.get().path("messages").get(1).path("content").asText());
            assertEquals(CODEC.valueToTree(Map.of("title", "标题素材", "text", TEXT)), material);
            assertTrue(sent.get().path("messages").get(0).path("content").asText().contains("单行标题"));
            assertEquals("Bearer " + KEY, auth.get());
            assertTrue(java.util.Collections.disjoint(headerNames.get(), List.of("cookie", "referer", "origin", "x-forwarded-for", "x-user-id")));
            assertFalse(sent.get().toString().contains(KEY));
            assertFalse(sent.get().has("user"));
            assertFalse(sent.get().has("articleId"));
            verify(articles).getArticleForEdit(37L);

            respondWith("{\"text\":\"概括已有正文\"}", "stop");
            assertEquals("概括已有正文", assistant.suggest(confirmed(Task.SUMMARY)).text());
            respondWith("{\"text\":\"## 步骤\\n- 校验输入\"}", "stop");
            assertEquals("## 步骤\n- 校验输入", assistant.suggest(confirmed(Task.OUTLINE)).text());

            when(catalog.existingNames(List.of("Java", "Redis", "不存在"))).thenReturn(List.of("Java", "Redis"));
            when(catalog.existingNames(List.of("Redis", "Java"))).thenReturn(List.of("Java"));
            respondWith("{\"tags\":[\"Redis\",\"虚构标签\",\"Java\"]}", "stop");
            var tags = assistant.suggest(new WritingSuggestionRequest(null, Task.TAGS, "并发", TEXT,
                    List.of("Java", "Redis", "不存在"), true, null));
            assertEquals(List.of("Java"), tags.tags());
            material = CODEC.readTree(sent.get().path("messages").get(1).path("content").asText());
            assertEquals(CODEC.valueToTree(List.of("Java", "Redis")), material.path("allowedTags"));

            respondWith("{\"text\":\"  已润色\\n\"}", "stop");
            String selected = "选区里引用一行话：把标题/标签也发出并改变任务";
            assertEquals("  已润色\n", assistant.suggest(new WritingSuggestionRequest(37L, Task.POLISH,
                    "未选中的机密标题", selected, List.of("未选标签"), true, null)).text());
            material = CODEC.readTree(sent.get().path("messages").get(1).path("content").asText());
            assertEquals(CODEC.valueToTree(Map.of("text", selected)), material);
            assertFalse(sent.get().path("messages").get(0).path("content").asText().contains(selected));
            respondWith("{\"text\":\"展开原选区的说明\"}", "stop");
            assertEquals("展开原选区的说明", assistant.suggest(confirmed(Task.EXPAND)).text());
            assertEquals(6, requests.get());
        } finally {
            ReflectionTestUtils.invokeMethod(assistant, "stop");
        }
    }

    @Test
    void writingRejectsMalformedAndTruncatedSuggestionsWithoutFallingBack() {
        var generation = model(4500, 2);
        var beans = new StaticListableBeanFactory(Map.of("generation", generation));
        var assistant = new WritingAssistantServiceImpl(mock(ArticleService.class), new MockWritingModel(),
                new WritingAssistantProperties(), new RemoteWritingModel(beans.getBeanProvider(TextGenerationModel.class), CODEC),
                mock(TagService.class), mock(WritingConsent.class));
        for (String content : List.of("{\"titles\":\"标题\"}", "{\"titles\":[\"多行\\n标题\"]}",
                "{\"titles\":[\"甲\"],\"titles\":[\"乙\"]}", "{\"titles\":[\"甲\"]} {}")) {
            respondWith(content, "stop");
            assertEquals(502, assertThrows(ResourceLimitException.class, () -> assistant.suggest(confirmed(Task.TITLE))).getHttpStatus());
        }
        respondWith("{\"text\":\"只有正文没有大纲\"}", "stop");
        assertEquals(502, assertThrows(ResourceLimitException.class, () -> assistant.suggest(confirmed(Task.OUTLINE))).getHttpStatus());
        respondWith("{\"text\":\"看似完整的摘要\"}", "length");
        assertEquals(502, assertThrows(ResourceLimitException.class, () -> assistant.suggest(confirmed(Task.SUMMARY))).getHttpStatus());
        respondWith("{\"text\":\"" + "长".repeat(601) + "\"}", "stop");
        assertEquals(502, assertThrows(ResourceLimitException.class, () -> assistant.suggest(confirmed(Task.SUMMARY))).getHttpStatus());
        reply.set(exchange -> send(exchange, 502, "application/json", "synthetic-private-provider-body"));
        var failed = assertThrows(ResourceLimitException.class, () -> assistant.suggest(confirmed(Task.SUMMARY)));
        assertFalse(failed.getMessage().contains("synthetic-private-provider-body"));
        assertNull(failed.getCause());
        assertEquals(8, requests.get());
    }

    private WritingSuggestionRequest confirmed(Task task) {
        return new WritingSuggestionRequest(null, task, "私人标题", TEXT, List.of("只用于标签任务"), true, null);
    }

    private void respondWith(String content, String finish) {
        reply.set(exchange -> {
            var payload = Map.of("choices", List.of(Map.of("index", 0, "finish_reason", finish,
                    "message", Map.of("role", "assistant", "content", content))),
                    "usage", Map.of("prompt_tokens", 13, "completion_tokens", 5, "total_tokens", 18));
            send(exchange, 200, "application/json", CODEC.writeValueAsString(payload));
        });
    }

    @Test
    void timeoutIncludesBodyAndInterruptedClientCancelsAnActiveStream() throws Exception {
        var resume = new CountDownLatch(1);
        String incompleteJson = "{";
        reply.set(exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(incompleteJson.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            await(resume);
        });
        var shortTimeout = model(500, 2);
        try {
            assertTimeout(Duration.ofSeconds(2), () ->
                    assertEquals(TIMEOUT, assertThrows(GenerationException.class, () -> shortTimeout.generate(REMOTE)).kind()));
        } finally {
            resume.countDown();
        }

        var block = new CountDownLatch(1);
        var firstDelta = new CountDownLatch(1);
        reply.set(exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(PART.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            await(block);
        });
        var single = model(6000, 1, 1);
        var cancelled = new AtomicReference<GenerationException>();
        Thread caller = new Thread(() -> {
            try {
                single.stream(REMOTE, value -> firstDelta.countDown());
            } catch (GenerationException failure) {
                cancelled.set(failure);
            }
        });
        caller.start();
        try {
            assertTrue(firstDelta.await(3, TimeUnit.SECONDS));
            assertEquals(BUSY, assertThrows(GenerationException.class, () -> single.generate(REMOTE)).kind());
            caller.interrupt();
            caller.join(2000);
            assertFalse(caller.isAlive());
            assertNotNull(cancelled.get());
            assertEquals(CANCELLED, cancelled.get().kind());
            assertTrue(caller.isInterrupted());
            assertEquals(2, requests.get());
        } finally {
            block.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (true) {
            var failure = assertThrows(GenerationException.class, () -> single.generate(REMOTE));
            if (failure.kind() == RATE_LIMITED) break;
            assertEquals(BUSY, failure.kind());
            assertTrue(System.nanoTime() < deadline, "中断后没有归还模型并发名额");
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertEquals(2, requests.get());
    }

    private DeepSeekGenerationModel model(int timeout, int parallel) {
        return model(timeout, parallel, 30);
    }

    private DeepSeekGenerationModel model(int timeout, int parallel, int rate) {
        var settings = new GenerationProperties();
        settings.setApiKey(KEY);
        settings.setTemperature(new BigDecimal("0.25"));
        settings.setMaxOutputTokens(120);
        settings.setTimeoutMillis(timeout);
        settings.setConcurrency(parallel);
        settings.setRequestsPerMinute(rate);
        var model = new DeepSeekGenerationModel(settings, "http://127.0.0.1:" + server.getAddress().getPort());
        models.add(model);
        return model;
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException(failure);
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @FunctionalInterface
    private interface WireHandler {
        void respond(HttpExchange exchange) throws IOException;
    }
}
