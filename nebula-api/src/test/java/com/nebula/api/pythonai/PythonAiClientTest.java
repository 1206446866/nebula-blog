package com.nebula.api.pythonai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.nebula.api.pythonai.PythonAiException.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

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
        });
    }

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(PythonAiConfiguration.class)
                .withBean(ObjectMapper.class, ObjectMapper::new);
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
