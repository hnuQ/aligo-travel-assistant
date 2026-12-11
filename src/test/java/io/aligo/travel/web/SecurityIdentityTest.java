package io.aligo.travel.web;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.aligo.travel.agent.OrchestratorService;
import io.aligo.travel.config.SecurityConfig;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** 入口认证和身份参数：真实表单登录、未登录拒绝、伪造userId无效。 */
@SpringBootTest(properties = "ALIGO_DEMO_PASSWORD=test-password-123456")
@AutoConfigureMockMvc
@TestPropertySource(properties = "travel.llm.provider=mock")
class SecurityIdentityTest {

    @Autowired
    MockMvc mvc;

    @MockBean
    OrchestratorService orchestrator;

    @Test
    void anonymousApiRequestRedirectsToLogin() throws Exception {
        mvc.perform(get("/api/debug/sessions"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("http://localhost/login"));
    }

    @Test
    void formLoginEstablishesAuthenticatedSession() throws Exception {
        MvcResult login = mvc.perform(post("/login")
                        .param("username", "demo-user")
                        .param("password", "test-password-123456")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"))
                .andReturn();
        mvc.perform(get("/api/debug/provider").session((org.springframework.mock.web.MockHttpSession)
                login.getRequest().getSession(false)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("mock"));
    }

    @Test
    void chatIdentityComesFromAuthenticationNotUserIdParameter() throws Exception {
        CountDownLatch invoked = new CountDownLatch(1);
        doAnswer(invocation -> {
            invoked.countDown();
            return null;
        }).when(orchestrator).handle(any(), any());

        mvc.perform(get("/api/chat/stream")
                        .with(user("authenticated-user").roles("USER"))
                        .param("sessionId", "session-1")
                        .param("tenantId", "tenant-demo")
                        .param("query", "杭州天气怎么样")
                        .param("userId", "victim-user")
                        .param("requestId", "request-1"))
                .andExpect(status().isOk());
        assertTrue(invoked.await(5, TimeUnit.SECONDS), "聊天后台任务未调用编排器");
        verify(orchestrator).handle(eq(new OrchestratorService.ChatRequest(
                "session-1", "authenticated-user", "tenant-demo", "杭州天气怎么样", "request-1")), any());
    }

    @Test
    void crossSiteChatNavigationIsRejectedBeforeAgentStarts() throws Exception {
        mvc.perform(get("/api/chat/stream")
                        .with(user("authenticated-user").roles("USER"))
                        .header("Sec-Fetch-Site", "cross-site")
                        .param("sessionId", "session-1")
                        .param("query", "杭州天气怎么样"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(orchestrator);
    }

    @Test
    void unsupportedTenantIsRejectedBeforeAgentStarts() throws Exception {
        mvc.perform(get("/api/chat/stream")
                        .with(user("authenticated-user").roles("USER"))
                        .param("sessionId", "session-1")
                        .param("tenantId", "tenant-other")
                        .param("query", "杭州天气怎么样"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(orchestrator);
    }
}
