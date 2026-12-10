package io.aligo.travel.config;

import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 单演示账号的入口认证。身份存入服务端Session，HttpOnly Cookie只携带随机会话标识。
 * 生产环境应替换为企业身份提供商，并使用HTTPS；本配置不声称提供完整账号体系。
 */
@Configuration
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService(PasswordEncoder encoder,
            @Value("${ALIGO_DEMO_PASSWORD:}") String configuredPassword) {
        String password = configuredPassword == null || configuredPassword.isBlank()
                ? generatePassword() : configuredPassword;
        if (password.length() < 12) {
            throw new IllegalStateException("ALIGO_DEMO_PASSWORD长度至少为12个字符");
        }
        if (configuredPassword == null || configuredPassword.isBlank()) {
            org.slf4j.LoggerFactory.getLogger(SecurityConfig.class).warn(
                    "演示账号密码未配置，已临时生成；账号：demo-user，密码：{}（重启失效）", password);
        }
        return new InMemoryUserDetailsManager(User.withUsername("demo-user")
                .password(encoder.encode(password))
                .roles("USER")
                .build());
    }

    private static String generatePassword() {
        byte[] bytes = new byte[18];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            UserDetailsService users) throws Exception {
        http
                // 每个部署使用自己的随机认证密钥，不使用源码内固定密钥。
                .securityContext(context -> context.requireExplicitSave(false))
                .userDetailsService(users)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/", "/index.html", "/chat.html", "/debug.html",
                                "/app.js", "/debug.js", "/app.css", "/mermaid.min.js",
                                "/tech.html", "/login", "/error", "/favicon.ico").permitAll()
                        .anyRequest().authenticated())
                .formLogin(Customizer.withDefaults())
                .logout(Customizer.withDefaults())
                // EventSource不能设置X-CSRF-Token，因此聊天GET单独豁免。
                // 注意：该GET可能调用审批工具，HttpOnly Cookie不能替代CSRF防护。
                // SameSiteChatFilter同时拒绝跨站浏览器导航；生产环境必须启用HTTPS。
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/chat/stream"))
                .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .httpBasic(AbstractHttpConfigurer::disable);
        return http.build();
    }
}
