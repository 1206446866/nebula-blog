package com.nebula.article.service;

import com.nebula.article.dto.WritingSuggestionRequest.Task;

import java.util.List;

/** 写作任务的模型接口，业务层统一管理截止时间和异常。 */
public interface WritingModel {
    /**
     * 返回接口响应和调用日志使用的提供方标识。
     * @return 固定的提供方名称
     */
    String provider();

    /**
     * 按任务模板生成建议。实现应响应线程中断，接入远程模型时还须设置传输超时。
     * @param model 配置中的模型名
     * @param input 服务端模板和本次允许处理的素材
     * @return 文本建议或推荐标签
     * @throws Exception 模型调用失败或被中断
     */
    Output generate(String model, Input input) throws Exception;

    record Input(Task task, String instruction, String title, String text, List<String> tags) {}

    record Output(String text, List<String> tags) {}
}
