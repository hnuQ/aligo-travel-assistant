package io.aligo.travel.context;

/**
 * 服务端为单次智能体调用建立的身份上下文。
 *
 * <p>用户来自认证主体，租户来自服务端白名单；通过 AgentScope RuntimeContext
 * 按类型注入工具，不作为模型可见的工具参数，避免模型或调用方指定其他身份。
 */
public record RequestIdentity(String userId, String tenantId, String sessionId,
                              String idempotencyKey) {

    public RequestIdentity(String userId, String tenantId, String sessionId) {
        this(userId, tenantId, sessionId, null);
    }

    public RequestIdentity {
        if (userId == null || userId.isBlank()
                || tenantId == null || tenantId.isBlank()
                || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("工具调用缺少有效的用户、租户或会话上下文");
        }
        if (idempotencyKey != null
                && (idempotencyKey.length() > 128 || idempotencyKey.chars()
                .anyMatch(c -> c < 0x21 || c > 0x7e))) {
            throw new IllegalArgumentException("幂等键必须为不超过128个字符的可见ASCII字符");
        }
    }
}
