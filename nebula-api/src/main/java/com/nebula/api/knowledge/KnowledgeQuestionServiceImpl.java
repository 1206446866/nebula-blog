package com.nebula.api.knowledge;

import com.nebula.api.pythonai.MarkdownKnowledge;
import com.nebula.api.search.KnowledgeSearchService;
import com.nebula.article.dto.ArticleQuestionRequest;
import com.nebula.article.entity.Article;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.common.exception.ResourceLimitException;
import com.nebula.common.security.DatabaseReadBudget;
import com.nebula.common.security.ResourceGuard;
import com.nebula.common.security.ResourceLimitProperties;
import com.nebula.common.util.SseTask;
import com.nebula.media.service.MediaService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
public class KnowledgeQuestionServiceImpl implements KnowledgeQuestionService {
    private static final int TOP_K = 12;
    private static final int MAX_SOURCES = 5;
    private static final int CONTEXT_SIZE = 2400;
    private static final int PASSAGE_SIZE = 600;
    private static final long STREAM_TIMEOUT_MILLIS = 20_000;
    private static final String NO_EVIDENCE = "在已发布文章中没有找到足够相关的内容。可以换一种问法，或补充你关心的技术名词。";
    private static final String STALE_EVIDENCE = "引用的文章在回答期间发生了变化，请重新提问。";
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(它|这个|这种|那|这一步|继续|再|展开|还有|还能|上面|刚才|tell me more|what about)", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private final ObjectProvider<KnowledgeSearchService> search;
    private final ArticleReadAccess articles;
    private final ResourceGuard guard;
    private final KnowledgeAnswerModel model;
    private final ThreadPoolExecutor workers;
    private final double minimumSimilarity;

    KnowledgeQuestionServiceImpl(ObjectProvider<KnowledgeSearchService> search, ArticleReadAccess articles,
            ResourceGuard guard, ResourceLimitProperties limits, KnowledgeAnswerModel model,
            @Value("${nebula.knowledge.question-min-similarity:0.50}") double minimumSimilarity) {
        if (!Double.isFinite(minimumSimilarity) || minimumSimilarity < 0 || minimumSimilarity > 1) {
            throw new IllegalArgumentException("知识检索相似度门槛必须为 0 至 1");
        }
        this.search = search;
        this.articles = articles;
        this.guard = guard;
        this.model = model;
        this.minimumSimilarity = minimumSimilarity;
        this.workers = new ThreadPoolExecutor(0, limits.getArticleQuestion().getConcurrency(), 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), task -> new Thread(task, "nebula-knowledge-question"));
    }

    @Override
    public SseEmitter ask(ArticleQuestionRequest input, String ip, long userId) {
        var engine = search.getIfAvailable();
        if (engine == null) throw new ResourceLimitException(503, 5, "知识库暂未开放");
        var permit = guard.enter(ResourceGuard.Work.ARTICLE_QUESTION, ip, userId);
        try {
            return SseTask.start(workers, STREAM_TIMEOUT_MILLIS, permit, emitter -> answer(engine, input, emitter));
        } catch (RejectedExecutionException failure) {
            throw new ResourceLimitException(503, 1, "知识库问答繁忙，请稍后重试");
        }
    }

    /** 先发送无正文的进度，再在发布状态复核后一次提交回答和引用。 */
    private void answer(KnowledgeSearchService engine, ArticleQuestionRequest input, SseEmitter emitter) {
        try {
            SseTask.send(emitter, "progress", Map.of("stage", "retrieving"));
            List<String> history = input.previousQuestions() == null ? List.of() : input.previousQuestions();
            String question = input.question().strip();
            var hits = engine.search(retrievalQuery(question, history), TOP_K).stream()
                    .filter(hit -> Double.isFinite(hit.similarity()) && hit.similarity() >= minimumSimilarity).toList();
            if (Thread.currentThread().isInterrupted()) return;
            List<Evidence> evidence = select(hits);
            if (evidence.isEmpty()) {
                complete(emitter, NO_EVIDENCE, List.of());
                return;
            }
            SseTask.send(emitter, "progress", Map.of("stage", "answering"));
            String text = model.answer(question, history, evidence.stream().map(item -> item.source().quote()).toList());
            if (Thread.currentThread().isInterrupted()) return;
            var byId = current(evidence.stream().map(item -> item.source().articleId()).collect(Collectors.toSet()));
            boolean valid = evidence.stream().allMatch(item -> {
                var latest = byId.get(item.source().articleId());
                return matches(latest, item.version())
                        && Objects.equals(latest.getEditVersion(), item.source().editVersion())
                        && Objects.equals(latest.getTitle(), item.title());
            });
            if (Thread.currentThread().isInterrupted()) return;
            if (valid) complete(emitter, prefix(text, 3000), evidence.stream().map(Evidence::source).toList());
            else complete(emitter, STALE_EVIDENCE, List.of());
        } catch (IOException ignored) {
            // 客户端断开时由容器回调释放流。
        } catch (RuntimeException failure) {
            if (Thread.currentThread().isInterrupted()) return;
            log.warn("知识库问答终止 type={}", failure.getClass().getSimpleName());
            try {
                SseTask.send(emitter, "error", Map.of("message", "知识库暂时无法完成检索，请稍后重试"));
                emitter.complete();
            } catch (IOException | IllegalStateException ignored) {
                // 连接关闭后无需重发。
            }
        }
    }

    /** 仅对承接式提问拼接最近的独立问题，历史回答不进入检索。 */
    private String retrievalQuery(String question, List<String> history) {
        if (FOLLOW_UP.matcher(question).find()) {
            for (int i = history.size() - 1; i >= 0; i--) {
                String previous = history.get(i).strip();
                if (!FOLLOW_UP.matcher(previous).find()) return previous + "\n" + question;
            }
        }
        return question;
    }

    /** 按相似度保留去重后的现行正文，每篇最多两处引文。 */
    private List<Evidence> select(List<KnowledgeSearchService.Hit> hits) {
        var byId = current(hits.stream().map(KnowledgeSearchService.Hit::articleId).collect(Collectors.toSet()));
        var selected = new ArrayList<Evidence>();
        int remaining = CONTEXT_SIZE;
        for (var hit : hits) {
            var article = byId.get(hit.articleId());
            if (!matches(article, hit.contentVersion())) continue;
            String quote = prefix(MediaService.publicArticleContent(hit.content(), Map.of()).strip(),
                    Math.min(PASSAGE_SIZE, remaining));
            if (quote.isBlank()) continue;
            String normalized = WHITESPACE.matcher(quote.toLowerCase(Locale.ROOT)).replaceAll("");
            long sameArticle = selected.stream().filter(item -> item.source().articleId() == hit.articleId()).count();
            if (sameArticle >= 2 || selected.stream().anyMatch(item -> duplicate(item, hit, normalized))) continue;
            String title = prefix(Objects.toString(article.getTitle(), "未命名文章"), 160);
            String section = prefix(String.join(" › ", hit.headingPath()), 100);
            var source = new Source(hit.articleId(), article.getEditVersion(), title, section, hit.startLine(), hit.endLine(), quote);
            selected.add(new Evidence(source, hit.contentVersion(), article.getTitle(), normalized));
            remaining -= quote.codePointCount(0, quote.length());
            if (selected.size() >= MAX_SOURCES || remaining < 40) break;
        }
        return List.copyOf(selected);
    }

    /** 相同引文或同文章中大部分行重叠的片段只保留靠前的一份。 */
    private boolean duplicate(Evidence current, KnowledgeSearchService.Hit hit, String normalized) {
        if (current.normalized().equals(normalized)) return true;
        var source = current.source();
        if (source.articleId() != hit.articleId()) return false;
        int intersection = Math.min(source.endLine(), hit.endLine()) - Math.max(source.startLine(), hit.startLine()) + 1;
        int shorter = Math.min(source.endLine() - source.startLine(), hit.endLine() - hit.startLine()) + 1;
        return intersection > shorter / 2;
    }

    /** 批量获取已发布文章，预算只覆盖 MySQL 查询。 */
    private Map<Long, Article> current(Set<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        try (var budget = DatabaseReadBudget.open(2)) {
            var result = articles.publishedKnowledgeSources(ids);
            DatabaseReadBudget.remainingSeconds();
            return result.stream().collect(Collectors.toMap(Article::getId, Function.identity()));
        }
    }

    /** 使用同一正文摘要复核已发布记录。 */
    private boolean matches(Article article, String version) {
        return article != null && MarkdownKnowledge.contentVersion(Objects.toString(article.getContent(), "")).equals(version);
    }

    /** 截取 Unicode 码点，避免超出上下文约束。 */
    private String prefix(String value, int limit) {
        if (value.codePointCount(0, value.length()) <= limit) return value;
        return value.substring(0, value.offsetByCodePoints(0, limit - 1)).stripTrailing() + "…";
    }

    /** 同一事件携带正文与来源，避免正文和之后的引用复核出现分歧。 */
    private void complete(SseEmitter emitter, String text, List<Source> sources) throws IOException {
        SseTask.send(emitter, "answer", Map.of("text", text, "sources", sources));
        SseTask.send(emitter, "done", Map.of("provider", "mock"));
        emitter.complete();
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }

    private record Evidence(Source source, String version, String title, String normalized) {}
}
