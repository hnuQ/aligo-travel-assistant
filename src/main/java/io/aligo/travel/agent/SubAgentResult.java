package io.aligo.travel.agent;

import java.util.List;

/** 子智能体执行结果；状态、操作卡片和失败原因按子任务独立记录。 */
public record SubAgentResult(String agentKey, String agentName, Status status,
                             List<String> cards, String text, String failureReason) {

    public enum Status {
        SUCCESS, FAILED
    }

    public SubAgentResult {
        cards = cards == null ? List.of() : List.copyOf(cards);
    }

    public static SubAgentResult success(String agentKey, String agentName,
                                         List<String> cards, String text) {
        return new SubAgentResult(agentKey, agentName, Status.SUCCESS, cards, text, null);
    }

    public static SubAgentResult failure(String agentKey, String agentName,
                                         List<String> cards, String text, String failureReason) {
        return new SubAgentResult(agentKey, agentName, Status.FAILED, cards, text,
                failureReason == null || failureReason.isBlank() ? "子智能体执行失败" : failureReason);
    }
}
