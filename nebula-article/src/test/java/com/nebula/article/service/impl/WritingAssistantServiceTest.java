package com.nebula.article.service.impl;

import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.dto.WritingSuggestionRequest.Task;
import com.nebula.article.service.ArticleService;
import com.nebula.article.service.WritingModel;
import com.nebula.common.exception.BusinessException;
import com.nebula.common.exception.ResourceLimitException;
import com.nebula.tag.service.TagService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WritingAssistantServiceTest {
    private final ArticleService articles = mock(ArticleService.class);
    private final WritingAssistantProperties properties = new WritingAssistantProperties();
    private final RemoteWritingModel remote = mock(RemoteWritingModel.class);
    private final TagService tags = mock(TagService.class);
    private final WritingConsent consent = mock(WritingConsent.class);
    private WritingAssistantServiceImpl assistant = new WritingAssistantServiceImpl(articles, new MockWritingModel(), properties, remote, tags, consent);

    @AfterEach
    void stop() {
        assistant.stop();
    }

    @Test
    void generatesAllTasksAndReportsEstimatedUsage() {
        String body = "## 缘起\n\n学习 Java 与 Redis。\n\n## 实现\n\n然后呢，检查连接。";
        assertEquals("并发学习｜实践笔记", assistant.suggest(request(Task.TITLE, body)).text());
        assertTrue(assistant.suggest(request(Task.SUMMARY, body)).text().contains("学习 Java 与 Redis。"));
        assertTrue(assistant.suggest(request(Task.OUTLINE, body)).text().contains("- 缘起\n- 实现"));
        when(this.tags.existingNames(List.of("Java", "Redis", "Go", "Redis"))).thenReturn(List.of("Java", "Redis"));
        when(this.tags.existingNames(List.of("Java", "Redis"))).thenReturn(List.of("Java", "Redis"));
        var tags = assistant.suggest(new WritingSuggestionRequest(null, Task.TAGS, "并发学习", body,
                List.of("Java", "Redis", "Go", "Redis")));
        assertEquals(List.of("Java", "Redis"), tags.tags());
        assertTrue(tags.estimatedInputTokens() > 0);
        assertTrue(tags.estimatedOutputTokens() > 0);
        assertEquals("mock", tags.provider());
        assertEquals("接着，检查连接。", assistant.suggest(request(Task.POLISH, "然后呢，检查连接。")).text());
        assertTrue(assistant.suggest(request(Task.EXPAND, "检查连接。")).text().startsWith("检查连接。\n\n"));
        verifyNoInteractions(articles);
        verifyNoInteractions(remote);
    }

    @Test
    void selectionOnlyReachesModelAndInvalidSelectionIsRejected() throws Exception {
        WritingModel model = mock(WritingModel.class);
        assistant.stop();
        assistant = new WritingAssistantServiceImpl(articles, model, properties, remote, tags, consent);
        when(model.generate(anyString(), any())).thenReturn(new WritingModel.Output("建议", List.of()));
        assertThrows(BusinessException.class, () -> assistant.suggest(request(Task.POLISH, " \n")));
        var expectedInput = ArgumentCaptor.forClass(WritingModel.Input.class);
        assistant.suggest(new WritingSuggestionRequest(8L, Task.POLISH, "私人标题", "  私人选区\n", List.of("标签")));
        verify(articles).getArticleForEdit(8L);
        verify(model).generate(eq("mock-writing-v1"), expectedInput.capture());
        assertEquals("", expectedInput.getValue().title());
        assertEquals("  私人选区\n", expectedInput.getValue().text());
        assertEquals(List.of(), expectedInput.getValue().tags());
        assertFalse(expectedInput.getValue().instruction().isBlank());
    }

    @Test
    void deniedArticleDoesNotInvokeModel() {
        WritingModel model = mock(WritingModel.class);
        assistant.stop();
        assistant = new WritingAssistantServiceImpl(articles, model, properties, remote, tags, consent);
        when(articles.getArticleForEdit(8L)).thenThrow(new AccessDeniedException("无权编辑"));
        assertThrows(AccessDeniedException.class,
                () -> assistant.suggest(new WritingSuggestionRequest(8L, Task.TITLE, "标题", "正文", null)));
        verifyNoInteractions(model);
        assertThrows(AccessDeniedException.class, () ->
                assistant.suggest(new WritingSuggestionRequest(8L, Task.TITLE, "标题", "正文", null, true, null)));
        assertThrows(AccessDeniedException.class, () -> assistant.preview(
                new WritingSuggestionRequest(8L, Task.TITLE, "标题", "正文", null)));
        verifyNoInteractions(consent);
        verifyNoInteractions(remote);
    }

    @Test
    void timedOutCallIsInterruptedAndProviderFailureDoesNotLeakMaterial() throws Exception {
        WritingModel model = mock(WritingModel.class);
        assistant.stop();
        assistant = new WritingAssistantServiceImpl(articles, model, properties, remote, tags, consent);
        properties.setTimeoutMillis(250);
        var interrupted = new CountDownLatch(1);
        when(model.generate(anyString(), any())).thenAnswer(call -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return null;
        }).thenThrow(new IllegalStateException("私有素材"));
        var timedOut = assertThrows(ResourceLimitException.class, () -> assistant.suggest(request(Task.SUMMARY, "正文")));
        assertEquals(503, timedOut.getHttpStatus());
        assertTrue(timedOut.getMessage().contains("超时"));
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        var failed = assertThrows(ResourceLimitException.class, () -> assistant.suggest(request(Task.SUMMARY, "正文")));
        assertFalse(failed.getMessage().contains("私有素材"));
        assertNull(failed.getCause());
    }

    private WritingSuggestionRequest request(Task task, String text) {
        return new WritingSuggestionRequest(null, task, "并发学习", text, null);
    }
}
