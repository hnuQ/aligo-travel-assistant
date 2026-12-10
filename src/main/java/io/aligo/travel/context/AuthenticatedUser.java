package io.aligo.travel.context;

/** 已通过登录认证的服务端身份；租户由控制器在服务端白名单内解析。 */
public record AuthenticatedUser(String userId) {
    public AuthenticatedUser {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("认证用户不能为空");
        }
    }
}
