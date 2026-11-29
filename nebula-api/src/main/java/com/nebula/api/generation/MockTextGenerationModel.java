package com.nebula.api.generation;

import com.nebula.common.generation.TextGenerationModel;

import java.util.Objects;
import java.util.function.Consumer;

/** 供适配层测试使用的本地固定回答，无需网络或凭据。 */
class MockTextGenerationModel implements TextGenerationModel {
    @Override
    public Result generate(Request request) {
        Objects.requireNonNull(request);
        return new Result("本地测试回答。", "mock", Finish.STOP, null);
    }

    @Override
    public Result stream(Request request, Consumer<String> onText) {
        var result = generate(request);
        onText.accept(result.text());
        return result;
    }
}
