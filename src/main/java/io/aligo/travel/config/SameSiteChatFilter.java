package io.aligo.travel.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 阻止浏览器跨站发起聊天GET。该端点会调用审批工具，不能只依赖SSE的CSRF豁免。
 * Sec-Fetch-Site元数据由浏览器控制，页面脚本不能伪造；无该头的非浏览器调用仍按认证会话鉴权。
 */
@Component
public class SameSiteChatFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if ("/api/chat/stream".equals(request.getRequestURI())) {
            String site = request.getHeader("Sec-Fetch-Site");
            if ("cross-site".equals(site)) {
                response.sendError(HttpStatus.FORBIDDEN.value(), "拒绝跨站聊天请求");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
