package com.nebula.api.pythonai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nebula.article.entity.Article;
import com.nebula.article.service.ArticleReadAccess;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.nebula.api.pythonai.PythonAiException.Kind.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PythonAiClientTest {
    private static final String TOKEN = "nebula_fixture_token_" + "x".repeat(32);
    private static final String HEALTH = """
            {"status":"ok","service":"nebula-ai-python"}
            """;

    @Test
    void optionalServiceDoesNotRegisterByDefault() {
        runner().run(context -> assertTrue(context.getBeansOfType(PythonAiService.class).isEmpty()));
    }

    @Test
    void validatesConfigurationBeforeCreatingClient() {
        runner().withPropertyValues("nebula.python-ai.enabled=true", "nebula.python-ai.token=fixture-private")
                .run(context -> {
                    Throwable failure = context.getStartupFailure();
                    assertNotNull(failure);
                    while (failure != null) {
                        assertFalse(String.valueOf(failure.getMessage()).contains("fixture-private"));
                        failure = failure.getCause();
                    }
                });
    }

    @Test
    void authenticatesAndRoundTripsUnicodeJson() throws IOException {
        HttpServer server = server();
        var authorization = new AtomicReference<String>();
        var requestText = new AtomicReference<String>();
        var upgrade = new AtomicReference<String>();
        server.createContext("/internal/health", exchange -> send(exchange, 200, HEALTH));
        server.createContext("/internal/text/normalize", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            upgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            requestText.set(new ObjectMapper().readTree(exchange.getRequestBody()).path("text").asText());
            send(exchange, 200, """
                    {"provider":"mock","text":"星云 😀","characterCount":4}
                    """);
        });
        server.start();
        try {
            client(server.getAddress().getPort(), 1500, TOKEN).run(context -> {
                var service = context.getBean(PythonAiService.class);
                assertEquals(new PythonAiService.Health("ok", "nebula-ai-python"), service.health());
                assertEquals(new PythonAiService.NormalizedText("mock", "星云 😀", 4), service.normalize(" 星云  😀 "));
                assertEquals("Bearer " + TOKEN, authorization.get());
                assertNull(upgrade.get());
                assertEquals(" 星云  😀 ", requestText.get());
                assertThrows(IllegalArgumentException.class, () -> service.normalize("甲".repeat(6001)));
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mapsAuthenticationInvalidReplyAndUnavailableWithoutExposingContent() throws IOException {
        HttpServer server = server();
        var body = new AtomicReference<>(HEALTH);
        var status = new AtomicInteger(401);
        server.createContext("/internal/health", exchange -> send(exchange, status.get(), body.get()));
        server.start();
        try {
            client(server.getAddress().getPort(), 1500, TOKEN).run(context -> {
                var service = context.getBean(PythonAiService.class);
                body.set("{\"detail\":\"fixture-private-body\"}");
                var denied = assertThrows(PythonAiException.class, service::health);
                assertEquals(AUTHENTICATION, denied.getKind());
                assertFalse(denied.getMessage().contains("fixture-private-body"));
                status.set(200);
                assertEquals(INVALID_RESPONSE, assertThrows(PythonAiException.class, service::health).getKind());
                body.set("x".repeat(65_537));
                assertEquals(INVALID_RESPONSE, assertThrows(PythonAiException.class, service::health).getKind());
                status.set(503);
                assertEquals(UNAVAILABLE, assertThrows(PythonAiException.class, service::health).getKind());
                server.stop(0);
                assertEquals(UNAVAILABLE, assertThrows(PythonAiException.class, service::health).getKind());
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifiesDocumentVersionAndOrderedSourceRanges() throws IOException {
        String source = "# 缓存\r\n\r\n这里是正文。";
        var input = MarkdownKnowledge.Request.forArticle(42, source, 900, 120);
        var doc = new MarkdownKnowledge.Document(42, input.contentVersion(), MarkdownKnowledge.PROCESSING_VERSION,
                900, 120, java.util.List.of(new MarkdownKnowledge.Chunk(0, "text", java.util.List.of("缓存"),
                "缓存\n\n这里是正文。", 1, 3, false)));
        var codec = new ObjectMapper();
        var requestText = new AtomicReference<String>();
        var status = new AtomicInteger(200);
        var body = new AtomicReference<>(codec.writeValueAsString(doc));
        HttpServer server = server();
        server.createContext("/internal/knowledge/chunk", exchange -> {
            requestText.set(codec.readTree(exchange.getRequestBody()).path("markdown").asText());
            send(exchange, status.get(), body.get());
        });
        server.start();
        try {
            client(server.getAddress().getPort(), 1500, TOKEN).run(context -> {
                var service = context.getBean(PythonAiService.class);
                assertEquals(doc, service.chunkMarkdown(input));
                assertEquals(source, requestText.get());
                body.set(body.get().replace("\"endLine\":3", "\"endLine\":4"));
                assertEquals(INVALID_RESPONSE, assertThrows(PythonAiException.class, () -> service.chunkMarkdown(input)).getKind());
                status.set(409);
                assertEquals(STALE_CONTENT, assertThrows(PythonAiException.class, () -> service.chunkMarkdown(input)).getKind());
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void timesOutWhenServerSendsHeadersButKeepsBodyOpen() throws IOException {
        HttpServer server = server();
        var sentHeaders = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        server.createContext("/internal/health", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                sentHeaders.countDown();
                finish.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            client(server.getAddress().getPort(), 750, TOKEN).run(context -> {
                var service = context.getBean(PythonAiService.class);
                assertEquals(TIMEOUT, assertThrows(PythonAiException.class, service::health).getKind());
                assertEquals(0, sentHeaders.getCount());
            });
        } finally {
            finish.countDown();
            server.stop(0);
        }
    }

    @Test
    void validatesEmbeddingBatchOrderShapeModelAndValues() throws IOException {
        var codec = new ObjectMapper();
        var first = new ArrayList<>(Collections.nCopies(128, 0.0));
        first.set(0, 1.0);
        var second = new ArrayList<>(Collections.nCopies(128, 0.0));
        second.set(1, -1.0);
        var valid = new PythonAiService.EmbeddingBatch("mock", "mock-feature-hash-v1", 128, List.of(first, second));
        var body = new AtomicReference<>(codec.writeValueAsString(valid));
        var received = new AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
        HttpServer server = server();
        server.createContext("/internal/embedding", exchange -> {
            received.set(codec.readTree(exchange.getRequestBody()).path("texts"));
            send(exchange, 200, body.get());
        });
        server.start();
        try {
            client(server.getAddress().getPort(), 1500, TOKEN).run(context -> {
                var service = context.getBean(PythonAiService.class);
                var source = List.of("缓存", "连接池");
                assertEquals(valid, service.embed(source));
                assertEquals("缓存", received.get().get(0).textValue());
                assertEquals("连接池", received.get().get(1).textValue());
                assertThrows(IllegalArgumentException.class, () -> service.embed(List.of(" \u00a0")));
                assertThrows(IllegalArgumentException.class, () -> service.embed(Collections.nCopies(17, "缓存")));
                assertThrows(IllegalArgumentException.class, () -> service.embed(List.of("文".repeat(360_001))));
                var wire = body.get();
                for (String invalid : List.of(
                        wire.replace("\"dimensions\":128", "\"dimensions\":127"),
                        wire.replace("mock-feature-hash-v1", "another-model"),
                        wire.replace("[[1.0,", "[[0.0,"),
                        wire.replace("[[1.0,", "[[\"NaN\","))) {
                    body.set(invalid);
                    assertEquals(INVALID_RESPONSE, assertThrows(PythonAiException.class, () -> service.embed(source)).getKind());
                }
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void realModelUsesQueryPurposeAndRejectsMockResponse() throws IOException {
        var codec = new ObjectMapper();
        var registered = new ArrayList<>(Collections.nCopies(512, 0.0));
        registered.set(0, 1.0);
        var valid = new PythonAiService.EmbeddingBatch("bge-onnx", "bge-small-zh-v1.5-onnx-int8-v1", 512,
                List.of(registered));
        var body = new AtomicReference<>(codec.writeValueAsString(valid));
        var received = new AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
        var settings = new PythonAiProperties();
        settings.setToken(TOKEN);
        settings.setEmbeddingProvider("bge-onnx");
        HttpServer server = server();
        server.createContext("/internal/embedding", exchange -> {
            received.set(codec.readTree(exchange.getRequestBody()));
            send(exchange, 200, body.get());
        });
        server.start();
        try {
            settings.setPort(server.getAddress().getPort());
            var service = new PythonAiClient(settings, codec);
            assertEquals(EmbeddingProfile.BGE, service.embeddingProfile());
            assertEquals(valid, service.embedQuery("怎样阻止缓存同时失效？"));
            assertEquals("query", received.get().path("purpose").textValue());
            assertEquals(valid, service.embed(List.of("缓存雪崩")));
            assertTrue(received.get().path("purpose").isMissingNode());
            body.set(body.get().replace("bge-onnx", "mock"));
            assertEquals(INVALID_RESPONSE, assertThrows(PythonAiException.class,
                    () -> service.embedQuery("缓存")).getKind());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NEBULA_PYTHON_AI_LIVE_TEST", matches = "1")
    void callsRunningFastApiService() {
        int port = Integer.parseInt(System.getenv().getOrDefault("NEBULA_PYTHON_AI_PORT", "8095"));
        String token = System.getenv("NEBULA_PYTHON_AI_TOKEN");
        assertNotNull(token, "联调需要共享凭据");
        client(port, 2500, token).run(context -> {
            var service = context.getBean(PythonAiService.class);
            assertEquals("nebula-ai-python", service.health().service());
            assertEquals(new PythonAiService.NormalizedText("mock", "星云 博客\n\nCafé 😀", 13),
                    service.normalize(" 星云\t博客\r\n\r\n\r\n Cafe\u0301 😀 "));
            var articles = context.getBean(ArticleReadAccess.class);
            String markdown = "# 实践\r\n\r\n```java\r\n  int counter = 1;\r\n```\r\n";
            when(articles.requirePublishedArticle(42)).thenReturn(Article.create().setContent(markdown).setEditVersion(2L));
            var document = context.getBean(ArticleKnowledgeService.class).preparePublishedArticle(42, 900, 120);
            assertEquals(MarkdownKnowledge.Request.forArticle(42, markdown, 900, 120).contentVersion(), document.contentVersion());
            assertEquals("code", document.chunks().get(1).kind());
            assertEquals(java.util.List.of("实践"), document.chunks().get(1).headings());
            assertEquals("```java\n  int counter = 1;\n```", document.chunks().get(1).text());
            verify(articles, times(2)).requirePublishedArticle(42L);
            String largeMarkdown = "知识".repeat(35_000);
            var larger = service.chunkMarkdown(MarkdownKnowledge.Request.forArticle(43, largeMarkdown, 900, 120));
            assertTrue(larger.chunks().size() > 70);
            assertEquals(900, larger.chunks().get(0).text().codePointCount(0, larger.chunks().get(0).text().length()));
            var inputs = List.of(document.chunks().get(1).text(), "如何设置 counter？", document.chunks().get(1).text());
            var vectors = service.embed(inputs);
            assertEquals(128, vectors.dimensions());
            assertEquals(3, vectors.vectors().size());
            assertEquals(vectors.vectors().get(0), vectors.vectors().get(2));
            assertNotEquals(vectors.vectors().get(0), vectors.vectors().get(1));
            assertEquals(vectors, service.embed(inputs));
        });
    }

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(PythonAiConfiguration.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(ArticleReadAccess.class, () -> mock(ArticleReadAccess.class));
    }

    private static ApplicationContextRunner client(int port, int timeoutMillis, String token) {
        return runner().withPropertyValues("nebula.python-ai.enabled=true", "nebula.python-ai.port=" + port,
                "nebula.python-ai.timeout-millis=" + timeoutMillis, "nebula.python-ai.token=" + token);
    }

    private static HttpServer server() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        try (exchange) {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
