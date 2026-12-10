package io.aligo.travel.web;

import io.aligo.travel.context.AuthenticatedUser;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Web层身份解析：账号来自认证，租户只允许选择服务端配置的企业。 */
final class WebIdentitySupport {

    private static final String DEFAULT_TENANT = "tenant-alibaba";

    private WebIdentitySupport() {
    }

    static String tenantId(String requested, AuthenticatedUser user) {
        String tenant = requested == null || requested.isBlank() ? DEFAULT_TENANT : requested;
        if (!DEFAULT_TENANT.equals(tenant) && !"tenant-demo".equals(tenant)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的企业租户");
        }
        return tenant;
    }
}
