package io.aligo.travel.model;

/** 当前模型可见消息中的工具执行结果，用于避免工具失败后仍生成成功话术。 */
public record ToolExecutionState(boolean failed, String error) {

    public static final ToolExecutionState SUCCESS = new ToolExecutionState(false, null);

    public static ToolExecutionState failure(String error) {
        return new ToolExecutionState(true, error == null || error.isBlank() ? "工具执行失败" : error);
    }
}
