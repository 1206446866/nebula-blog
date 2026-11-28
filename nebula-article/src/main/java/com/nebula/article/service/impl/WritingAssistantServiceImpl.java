package com.nebula.article.service.impl;

import com.nebula.article.dto.WritingSuggestionRequest;
import com.nebula.article.dto.WritingSuggestionRequest.Task;
import com.nebula.article.service.ArticleService;
import com.nebula.article.service.WritingAssistantService;
import com.nebula.article.service.WritingModel;
import com.nebula.article.vo.WritingSuggestionVO;
import com.nebula.common.exception.BusinessException;
import com.nebula.common.exception.ResourceLimitException;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.nebula.common.exception.code.ArticleErrorCode.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class WritingAssistantServiceImpl implements WritingAssistantService {
    private final ArticleService articles;
    private final WritingModel model;
    private final WritingAssistantProperties properties;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            0, 2, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "nebula-writing-assistant"));

    @Override
    public WritingSuggestionVO suggest(WritingSuggestionRequest request) {
        if (request.articleId() != null) articles.getArticleForEdit(request.articleId());
        WritingModel.Input input = prepare(request);
        int inputTokens = estimate(input.instruction()) + estimate(input.title()) + estimate(input.text())
                + input.tags().stream().mapToInt(this::estimate).sum();
        String modelName = properties.getModel();
        long start = System.nanoTime();
        int outputTokens = 0;
        String status = "failed";
        try {
            WritingModel.Output output = invoke(modelName, input);
            String text = input.task() == Task.TAGS ? "" : output.text();
            List<String> tags = input.task() == Task.TAGS
                    ? output.tags().stream().filter(input.tags()::contains).distinct().limit(5).toList()
                    : List.of();
            outputTokens = estimate(text) + tags.stream().mapToInt(this::estimate).sum();
            status = "success";
            return new WritingSuggestionVO(model.provider(), modelName, text, tags, inputTokens, outputTokens);
        } finally {
            log.info("写作建议 provider={} task={} status={} estimatedInputTokens={} estimatedOutputTokens={} durationMs={}",
                    model.provider(), input.task(), status, inputTokens, outputTokens,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    /** 校验各任务所需的素材。选区任务只将所选文字交给模型。 */
    private WritingModel.Input prepare(WritingSuggestionRequest request) {
        Task task = request.task();
        String text = request.text() == null ? "" : request.text();
        String title = request.title() == null ? "" : request.title().strip();
        List<String> tags = request.tags() == null || task != Task.TAGS ? List.of() : List.copyOf(request.tags());
        if (task == Task.POLISH || task == Task.EXPAND) {
            title = "";
            if (text.isBlank()) throw new BusinessException(WRITING_SELECTION_REQUIRED);
        } else if (text.isBlank() && (title.isBlank() || task == Task.SUMMARY)) {
            throw new BusinessException(task == Task.SUMMARY ? WRITING_BODY_REQUIRED : WRITING_TOPIC_REQUIRED);
        }
        return new WritingModel.Input(task, task.instruction(), title, text, tags);
    }

    /** 到期取消任务，无工作线程时立即拒绝，避免超时调用堆积。 */
    private WritingModel.Output invoke(String modelName, WritingModel.Input input) {
        Future<WritingModel.Output> call;
        try {
            call = workers.submit(() -> model.generate(modelName, input));
        } catch (RejectedExecutionException e) {
            throw new ResourceLimitException(503, 1, "写作助手繁忙，请稍后重试");
        }
        try {
            return call.get(properties.getTimeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new ResourceLimitException(503, 2, "生成建议超时，请稍后重试");
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ResourceLimitException(503, 2, "生成建议已中断，请稍后重试");
        } catch (ExecutionException e) {
            // 提供方错误可能包含请求内容，只向客户端和调用日志提供受控信息。
            throw new ResourceLimitException(503, 2, "暂时无法生成写作建议，请稍后重试");
        }
    }

    /** 粗估用量，ASCII 每四个字符约一个 Token，其余每个码点计一个。 */
    private int estimate(String text) {
        int ascii = (int) text.chars().filter(value -> value < 128).count();
        return (ascii + 3) / 4 + text.codePointCount(0, text.length()) - ascii;
    }

    /** 停止实例内的模型调用线程。 */
    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
