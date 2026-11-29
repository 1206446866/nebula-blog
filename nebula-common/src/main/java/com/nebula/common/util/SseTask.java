package com.nebula.common.util;

import com.nebula.common.security.ResourceGuard;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/** 将问答任务与流连接绑定，结束、断开、超时或提交失败时归还名额。 */
public final class SseTask {
    private SseTask() {}

    /** 任务由调用方的有界执行器运行，取消时中断正在处理的请求。 */
    public static SseEmitter start(Executor workers, long timeoutMillis, ResourceGuard.Permit permit,
                                   Consumer<SseEmitter> work) {
        var emitter = new SseEmitter(timeoutMillis);
        var task = new FutureTask<Void>(() -> {
            try {
                work.accept(emitter);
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
        try {
            workers.execute(task);
        } catch (RuntimeException failure) {
            cancel.run();
            throw failure;
        }
        return emitter;
    }

    /** 统一以 JSON 数据发送命名事件。 */
    public static void send(SseEmitter emitter, String event, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
    }
}
