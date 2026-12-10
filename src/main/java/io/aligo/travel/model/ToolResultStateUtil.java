package io.aligo.travel.model;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;

/** AgentScope 2.0.2兼容的工具最终状态解析。 */
public final class ToolResultStateUtil {
    private ToolResultStateUtil() {
    }

    public static ToolResultState completedState(ToolResultBlock result) {
        if (result.isSuspended()) {
            // 2.0.2通过metadata标记挂起，没有SUSPENDED枚举，按非成功状态处理。
            return ToolResultState.INTERRUPTED;
        }
        if (result.getState() != null && result.getState() != ToolResultState.RUNNING) {
            return result.getState();
        }
        if (result.getOutput() != null
                && result.getOutput().stream().anyMatch(block -> block instanceof TextBlock text
                        && text.getText() != null && text.getText().startsWith("[ERROR]"))) {
            return ToolResultState.ERROR;
        }
        return ToolResultState.SUCCESS;
    }
}
