package io.aligo.travel.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aligo.travel.agent.OrchestratorService;
import io.aligo.travel.agent.OrchestratorService.ChatRequest;
import io.aligo.travel.agent.PromptStore;
import io.aligo.travel.agent.SubAgentFactory;
import io.aligo.travel.config.TravelProperties;
import io.aligo.travel.context.DynamicPromptStateMachine;
import io.aligo.travel.context.MemorySharingPolicy;
import io.aligo.travel.context.RequestIdentity;
import io.aligo.travel.context.SessionMemoryManager;
import io.aligo.travel.intent.IntentClassifier;
import io.aligo.travel.model.ModelFactory;
import io.aligo.travel.observe.FlowTracer;
import io.aligo.travel.rag.KnowledgeBaseService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 审批确认边界：先展示、后写入，身份隔离、摘要绑定和重复确认幂等。 */
class ApprovalToolTest {

    @TempDir
    Path tempDir;

    @Test
    void preparationDoesNotWriteAndConfirmationIsIdempotent() throws Exception {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "request-1");

        JsonNode pending = json(tool.approval_submit(
                "上海", "2026-12-12", "2000", "项目验收", identity));

        assertEquals("approval_confirmation", pending.path("_card").asText());
        assertEquals("上海", pending.path("destination").asText());
        assertEquals("2026-12-12", pending.path("date").asText());
        assertEquals("2000", pending.path("budget").asText());
        assertEquals("项目验收", pending.path("reason").asText());
        assertTrue(pending.path("confirmationId").asText().startsWith("CONF-"));
        assertFalse(Files.exists(store()), "用户确认前不得写入申请记录");

        String confirmationId = pending.path("confirmationId").asText();
        JsonNode first = json(tool.approval_confirm(confirmationId, identity));
        JsonNode second = json(tool.approval_confirm(confirmationId, identity));
        assertEquals("approval", first.path("_card").asText());
        assertEquals(first.get("applyId"), second.get("applyId"));
        assertEquals(1, approvals().size());
    }

    @Test
    void explicitRejectionInChatDoesNotWriteApproval() {
        ApprovalTool tool = new ApprovalTool(store());
        ModelFactory models = new ModelFactory(new TravelProperties());
        SessionMemoryManager memory = new SessionMemoryManager();
        SubAgentFactory agents = new SubAgentFactory(models, new TravelTools(), new ItineraryCardTool(),
                new KnowledgeBaseService.KnowledgeTool(new KnowledgeBaseService()), tool);
        OrchestratorService chat = new OrchestratorService(new IntentClassifier(), new DynamicPromptStateMachine(),
                new MemorySharingPolicy(memory), memory, agents, models, new FlowTracer.Store(), new PromptStore());

        String sessionId = "rejection-session";
        String userId = "demo-user";
        String tenantId = "tenant-demo";
        List<String> events = new ArrayList<>();
        List<JsonNode> cards = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        OrchestratorService.EventSink sink = (type, payload) -> {
            events.add(type);
            if ("card".equals(type)) {
                cards.add(mapper.valueToTree(payload).path("data"));
            }
        };

        chat.handle(new ChatRequest(sessionId, userId, tenantId,
                "为我提申请：2027/1/3去武汉出差，预算800，事由为项目验收", "prepare"), sink);
        assertTrue(events.contains("done"), "准备申请应正常完成");
        assertEquals(1, cards.size());
        assertEquals("approval_confirmation", cards.get(0).path("_card").asText());
        String confirmationId = cards.get(0).path("confirmationId").asText();
        assertFalse(confirmationId.isBlank());
        assertFalse(Files.exists(store()), "准备申请不应写入记录");

        events.clear();
        cards.clear();
        chat.handle(new ChatRequest(sessionId, userId, tenantId,
                "拒绝确认 " + confirmationId, "reject"), sink);

        assertTrue(events.contains("done"), "拒绝请求应正常完成");
        assertFalse(events.contains("error") || events.contains("warn"), "拒绝请求应正常处理");
        assertFalse(cards.stream().anyMatch(card -> "approval".equals(card.path("_card").asText())),
                "拒绝后不能返回已提交的审批卡");
        assertFalse(Files.exists(store()), "明确拒绝后不得写入审批文件");
        RequestIdentity identity = new RequestIdentity(userId, tenantId, sessionId, "list");
        assertEquals(0, json(tool.approval_list(identity)).path("count").asInt(-1),
                "明确拒绝后审批列表应为空");
    }

    @Test
    void confirmationIsBoundToOwnerSessionAndDisplayedParameters() throws Exception {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "request-1");
        JsonNode first = json(tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity));
        String firstId = first.path("confirmationId").asText();
        JsonNode changed = json(tool.approval_submit("北京", "2026-12-12", "3000", "项目验收", identity));
        String changedId = changed.path("confirmationId").asText();

        assertNotEquals(firstId, changedId, "申请参数变化后必须生成新的确认编号");
        assertFalse(Files.exists(store()), "重新展示参数本身不能写入记录");
    }

    @Test
    void oldConfirmationCannotSubmitChangedParameters() throws Exception {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "request-1");
        String firstId = json(tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity))
                .path("confirmationId").asText();
        String changedId = json(tool.approval_submit("北京", "2026-12-12", "3000", "项目验收", identity))
                .path("confirmationId").asText();

        assertThrows(IllegalStateException.class, () -> tool.approval_confirm(firstId, identity),
                "参数变化后旧确认编号必须失效，不能提交过期展示内容");
        assertFalse(Files.exists(store()));
        JsonNode confirmed = json(tool.approval_confirm(changedId, identity));
        assertEquals("北京", confirmed.path("destination").asText());
        assertEquals("3000", confirmed.path("budget").asText());
        assertThrows(IllegalStateException.class, () -> tool.approval_confirm(firstId, identity));
        assertEquals(1, approvals().size());
    }

    @Test
    void otherUserAndOtherSessionCannotUseConfirmation() throws Exception {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "request-1");
        String id = json(tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity))
                .path("confirmationId").asText();

        assertThrows(IllegalStateException.class, () -> tool.approval_confirm(id,
                new RequestIdentity("other-user", "tenant-demo", "session-1", "request-1")));
        assertThrows(IllegalStateException.class, () -> tool.approval_confirm(id,
                new RequestIdentity("demo-user", "tenant-demo", "session-2", "request-1")));
        assertThrows(IllegalStateException.class, () -> tool.approval_confirm("CONF-unknown", identity));
        assertFalse(Files.exists(store()));

        JsonNode confirmed = json(tool.approval_confirm(id, identity));
        assertEquals("approval", confirmed.path("_card").asText());
        assertThrows(IllegalStateException.class, () -> tool.approval_confirm(id,
                new RequestIdentity("demo-user", "tenant-demo", "session-2", "request-2")),
                "已提交的确认编号也不能跨会话重放");
        assertEquals(1, approvals().size());
    }

    @Test
    void requestKeyCannotBeReusedFromAnotherSession() throws Exception {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "shared-request");
        String id = json(tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity))
                .path("confirmationId").asText();
        JsonNode first = json(tool.approval_confirm(id, identity));

        RequestIdentity otherSession = new RequestIdentity(
                "demo-user", "tenant-demo", "session-2", "shared-request");
        assertThrows(IllegalStateException.class, () -> tool.approval_submit(
                "上海", "2026-12-12", "2000", "项目验收", otherSession));
        assertThrows(IllegalStateException.class, () -> tool.approval_confirm(id, otherSession));
        assertEquals(first.get("applyId"), json(tool.approval_submit(
                "上海", "2026-12-12", "2000", "项目验收", identity)).get("applyId"));
        assertEquals(1, approvals().size());
    }

    @Test
    void persistedApprovalAndConfirmationAreReusedByFreshToolInstance() throws Exception {
        ApprovalTool firstTool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-alibaba", "session-1", "persisted-key");
        String confirmationId = json(firstTool.approval_submit("杭州", "2026-12-12", null, "拜访客户", identity))
                .path("confirmationId").asText();
        JsonNode first = json(firstTool.approval_confirm(confirmationId, identity));

        ApprovalTool reloadedTool = new ApprovalTool(store());
        JsonNode second = json(reloadedTool.approval_confirm(confirmationId, identity));
        assertEquals(first.get("applyId"), second.get("applyId"));
        assertEquals(1, approvals().size());
    }

    @Test
    void confirmationWithoutIdempotencyKeyIsRejected() {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "request-1");
        String id = json(tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity))
                .path("confirmationId").asText();
        RequestIdentity noKey = new RequestIdentity("demo-user", "tenant-demo", "session-1");
        assertThrows(IllegalArgumentException.class, () -> tool.approval_confirm(id, noKey));
        assertFalse(Files.exists(store()));
    }

    private static JsonNode json(String value) {
        try {
            return new ObjectMapper().readTree(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<?> approvals() throws Exception {
        return new ObjectMapper().readValue(store().toFile(), List.class);
    }

    private Path store() {
        return tempDir.resolve("data").resolve("approvals.json");
    }
}
