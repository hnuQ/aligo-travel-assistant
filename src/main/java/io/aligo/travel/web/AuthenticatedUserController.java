package io.aligo.travel.web;

import io.aligo.travel.context.AuthenticatedUser;
import java.security.Principal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.ModelAttribute;

/** 所有控制器共用的服务端认证身份，不读取userId请求参数。 */
public class AuthenticatedUserController {

    @ModelAttribute("authenticatedUser")
    public AuthenticatedUser authenticatedUser(Principal principal) {
        if (!(principal instanceof Authentication authentication)
                || !(authentication.getPrincipal() instanceof UserDetails details)) {
            throw new IllegalStateException("请求缺少有效登录身份");
        }
        return new AuthenticatedUser(details.getUsername());
    }
}
