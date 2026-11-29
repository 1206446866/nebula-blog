package com.nebula.article.service.impl;

import com.nebula.article.dto.ArticleQuestionRequest;
import com.nebula.article.service.ArticleQuestionModel;
import com.nebula.article.service.ArticleQuestionModel.Passage;
import com.nebula.article.service.ArticleQuestionService;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.common.exception.ResourceLimitException;
import com.nebula.common.security.DatabaseReadBudget;
import com.nebula.common.security.ResourceGuard;
import com.nebula.common.security.ResourceLimitProperties;
import com.nebula.media.service.MediaService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Slf4j
@Service
public class ArticleQuestionServiceImpl implements ArticleQuestionService {
    private static final long STREAM_TIMEOUT_MILLIS = 10_000;
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern FENCE = Pattern.compile("^(```+|~~~+).*$");
    private static final Pattern IMAGES = Pattern.compile("!\\[[^\\]\\r\\n]*]\\([^\\r\\n)]*\\)");
    private static final Pattern LINKS = Pattern.compile("\\[([^\\]\\r\\n]*)]\\([^\\r\\n)]*\\)");
    private static final Pattern MARKUP = Pattern.compile("<[^>\\r\\n]*>|https?://\\S+|/?upload/public-image/\\S+|[`*_]");
    private final ArticleReadAccess articles;
    private final ResourceGuard guard;
    private final ArticleQuestionModel model;
    private final ThreadPoolExecutor workers;

    public ArticleQuestionServiceImpl(ArticleReadAccess articles, ResourceGuard guard, ArticleQuestionModel model,
                                      ResourceLimitProperties limits) {
        this.articles = articles;
        this.guard = guard;
        this.model = model;
        this.workers = new ThreadPoolExecutor(0, limits.getArticleQuestion().getConcurrency(), 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), task -> new Thread(task, "nebula-article-question"));
    }

    @Override
    public SseEmitter ask(long articleId, ArticleQuestionRequest request, String ip, long userId) {
        ResourceGuard.Permit permit = guard.enter(ResourceGuard.Work.ARTICLE_QUESTION, ip, userId);
        try {
            String content;
            try (var budget = DatabaseReadBudget.open(2)) {
                content = articles.requirePublishedArticle(articleId).getContent();
                DatabaseReadBudget.remainingSeconds();
            }
            return startStream(request, passages(content), permit);
        } catch (RejectedExecutionException failure) {
            permit.close();
            throw new ResourceLimitException(503, 1, "文章问答繁忙，请稍后重试");
        } catch (RuntimeException failure) {
            permit.close();
            throw failure;
        }
    }

    /** 提取有限的公开正文，隐藏旧图片路径并跳过围栏代码块。 */
    private List<Passage> passages(String content) {
        String text = MediaService.publicArticleContent(Objects.toString(content, ""), Map.of());
        var passages = new ArrayList<Passage>();
        String section = "正文";
        String fence = "";
        for (String raw : prefix(text, 12_000).split("\\R")) {
            String line = raw.strip();
            var marker = FENCE.matcher(line);
            if (marker.matches()) {
                if (fence.isEmpty()) fence = marker.group(1);
                else if (line.equals(marker.group(1)) && line.startsWith(fence)) fence = "";
                continue;
            }
            if (!fence.isEmpty()) continue;
            var heading = HEADING.matcher(line);
            if (heading.matches()) {
                String label = plain(heading.group(1));
                section = label.isEmpty() ? "正文" : prefix(label, 75);
                continue;
            }
            String quote = plain(line);
            if (quote.length() >= 4) passages.add(new Passage(section, prefix(quote, 220)));
            if (passages.size() == 60) break;
        }
        return List.copyOf(passages);
    }

    /** 去掉图片、链接地址和常见标记，只保留可展示的引用文字。 */
    private String plain(String line) {
        String withoutImages = IMAGES.matcher(line).replaceAll("");
        String withLabels = LINKS.matcher(withoutImages).replaceAll("$1");
        return MARKUP.matcher(withLabels).replaceAll("").replaceAll("^[-+>]+\\s*", "").strip();
    }

    /** 按 Unicode 码点截取，避免拆开字符。 */
    private String prefix(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit ? text
                : text.substring(0, text.offsetByCodePoints(0, limit - 1)).stripTrailing() + "…";
    }

    /** 客户端断开、流超时、生成完成及提交失败时均释放名额。 */
    private SseEmitter startStream(ArticleQuestionRequest request, List<Passage> passages, ResourceGuard.Permit permit) {
        var emitter = new SseEmitter(STREAM_TIMEOUT_MILLIS);
        var task = new FutureTask<Void>(() -> {
            try {
                streamAnswer(emitter, request, passages);
            } finally {
                permit.close();
            }
            return null;
        });
        Runnable cancel = () -> {
            task.cancel(true);
            permit.close();
        };
        emitter.onCompletion(cancel);
        emitter.onError(failure -> cancel.run());
        emitter.onTimeout(() -> {
            cancel.run();
            emitter.complete();
        });
        workers.execute(task);
        return emitter;
    }

    /** 分段发送本地回答，写入失败交由容器处理断连。 */
    private void streamAnswer(SseEmitter emitter, ArticleQuestionRequest request, List<Passage> passages) {
        try {
            var answer = model.answer(request.question().strip(),
                    request.previousQuestions() == null ? List.of() : request.previousQuestions(), passages);
            String text = answer.text();
            for (int offset = 0; offset < text.length();) {
                if (Thread.currentThread().isInterrupted()) return;
                int count = Math.min(12, text.codePointCount(offset, text.length()));
                int end = text.offsetByCodePoints(offset, count);
                send(emitter, "delta", Map.of("text", text.substring(offset, end)));
                offset = end;
                if (offset < text.length()) Thread.sleep(30);
            }
            send(emitter, "sources", answer.sources());
            send(emitter, "done", Map.of("provider", "mock"));
            emitter.complete();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // 容器会触发错误回调并结束已断开的连接。
        } catch (RuntimeException failure) {
            log.warn("文章问答流终止 type={}", failure.getClass().getSimpleName());
            try {
                send(emitter, "error", Map.of("message", "暂时无法完成文章问答，请稍后重试"));
                emitter.complete();
            } catch (IOException | IllegalStateException ignored) {
                // 连接关闭后无需重发。
            }
        }
    }

    /** 统一以 JSON 数据发送命名事件。 */
    private void send(SseEmitter emitter, String event, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
    }

    /** 应用关闭时中断所有问答任务。 */
    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
