package io.aligo.travel.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aligo.travel.agent.OrchestratorService;
import io.aligo.travel.agent.PromptStore;
import io.aligo.travel.agent.SubAgentFactory;
import io.aligo.travel.config.TravelProperties;
import io.aligo.travel.intent.IntentClassifier;
import io.aligo.travel.model.ModelFactory;
import io.aligo.travel.observe.FlowTracer;
import io.aligo.travel.rag.KnowledgeBaseService;
import io.aligo.travel.tool.ApprovalTool;
import io.aligo.travel.tool.ItineraryCardTool;
import io.aligo.travel.tool.TravelTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 以真实Mock编排验证重启、续聊与工具参数，不依赖模型凭据。 */
class SessionPersistenceIntegrationTest {

    @TempDir
    Path workspace;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void restartedSessionReusesRouteAndDateWithNewBudget() throws Exception {
        Path sessions = workspace.resolve("sessions");
        OrchestratorService first = chat(sessions, new FlowTracer.Store());
        List<JsonNode> initialEvents = handle(first, "restart-trip", "为我规划行程：2027/1/3杭州到上海出差，预算5000元");
        JsonNode original = card(initialEvents, "itinerary");
        assertTrue(original.path("ready").asBoolean());
        String originalQuoteTime = original.path("flightQuote").path("quotedAt").asText();

        OrchestratorService restarted = chat(sessions, new FlowTracer.Store());
        List<JsonNode> resumed = handle(restarted, "restart-trip", "帮我规划，预算改为100元");
        assertTrue(resumed.stream().anyMatch(event -> "done".equals(event.path("_event").asText())), resumed.toString());
        JsonNode flight = card(resumed, "flight");
        assertEquals("杭州→上海", flight.path("route").asText());
        assertEquals("2027-01-03", flight.path("date").asText());
        JsonNode hotel = card(resumed, "hotel");
        assertEquals("上海", hotel.path("city").asText());
        assertEquals("2027-01-03", hotel.path("checkInDate").asText());
        JsonNode itinerary = card(resumed, "itinerary");
        assertEquals(100, itinerary.path("budget").asInt());
        assertFalse(itinerary.path("ready").asBoolean(), itinerary.toString());
        assertTrue(itinerary.path("issues").toString().contains("超出预算"), itinerary.toString());
        assertTrue(!itinerary.path("flightQuote").path("quotedAt").asText().equals(originalQuoteTime));
        var snapshot = memory(restarted).getOwned("restart-trip", "demo-user", "tenant-demo");
        assertEquals(4, snapshot.messages().size());
        assertEquals(2, snapshot.turns().size());
        try (var files = Files.list(sessions)) {
            assertEquals(1, files.filter(path -> path.toString().endsWith(".json")).count());
        }
        String persistedDraft = memory(restarted).getOwned("restart-trip", "demo-user", "tenant-demo")
                .itineraryDraft();
        assertEquals(100, mapper.readTree(persistedDraft).path("budget").asInt());
    }

    @Test
    void explicitDestinationOverridesDraftAfterUnrelatedWeatherQuery() throws Exception {
        Path sessions = workspace.resolve("sessions");
        var first = chat(sessions, new FlowTracer.Store());
        handle(first, "change", "帮我规划，2027/1/3深圳到南京，预算5000元");
        var weather = handle(first, "change", "查一下明天北京的天气");
        assertEquals("北京", card(weather, "weather").path("city").asText());
        assertFalse(weather.stream().anyMatch(e -> "kb".equals(e.path("data").path("_card").asText())));
        var restarted = chat(sessions, new FlowTracer.Store());
        var restored = memory(restarted).getOwned("change", "demo-user", "tenant-demo");
        assertEquals("南京", restored.session().trip.destination);
        assertEquals("2027-01-03", restored.session().trip.date);
        var resumed = handle(restarted, "change", "帮我规划，目的地改为武汉，预算改为 1500 元");
        assertEquals("深圳→武汉", card(resumed, "flight").path("route").asText());
        assertEquals("2027-01-03", card(resumed, "hotel").path("checkInDate").asText());
        assertEquals(1500, card(resumed, "itinerary").path("budget").asInt());
    }

    @Test
    void policyQuestionKeepsLastItineraryAndQuoteTime() throws Exception {
        var service = chat(workspace.resolve("sessions"), new FlowTracer.Store());
        var initial = handle(service, "policy", "帮我规划，2027/1/3深圳到南京，预算5000元");
        var policy = handle(service, "policy", "差旅报销标准是什么");
        card(policy, "kb");
        assertFalse(policy.stream().anyMatch(e -> "itinerary".equals(e.path("data").path("_card").asText())));
        var snapshot = memory(service).getOwned("policy", "demo-user", "tenant-demo");
        assertEquals(card(initial, "itinerary"), mapper.readTree(snapshot.itineraryDraft()));
        assertEquals(2, snapshot.turns().size());
    }

    @Test
    void interruptedGenerationDoesNotCommitPartialMessages() throws Exception {
        Path sessions = workspace.resolve("sessions");
        var service = chat(sessions, new FlowTracer.Store());
        handle(service, "interruption", "帮我规划，2027/1/3深圳到南京，预算5000元");
        String before = onlySnapshot(sessions);
        List<String> events = new ArrayList<>();
        service.handle(new OrchestratorService.ChatRequest("interruption", "demo-user", "tenant-demo",
                "帮我规划，预算改为100元", null), (type, payload) -> {
                    events.add(type);
                    if ("text".equals(type)) throw new java.util.concurrent.CancellationException("取消生成");
                });
        assertTrue(events.contains("error"));
        assertFalse(events.contains("done"));
        assertEquals(before, onlySnapshot(sessions));
    }

    @Test
    void approvalConfirmationDoesNotInheritTripSlots() {
        OrchestratorService chat = chat(workspace.resolve("sessions"), new FlowTracer.Store());
        handle(chat, "approval-after-trip", "为我规划行程：2027/1/3杭州到上海出差，预算5000元");
        List<JsonNode> prepared = handle(chat, "approval-after-trip",
                "为我提申请：2027/1/3去武汉出差，预算800，事由为项目验收");
        String confirmationId = card(prepared, "approval_confirmation")
                .path("confirmationId").asText();
        assertEquals("武汉", card(prepared, "approval_confirmation").path("destination").asText(),
                prepared.toString());

        List<JsonNode> confirmed = handle(chat, "approval-after-trip", "确认 " + confirmationId, "confirm-approval");
        JsonNode approval = card(confirmed, "approval");
        assertEquals("武汉", approval.path("destination").asText());
        assertEquals("2027-01-03", approval.path("date").asText());
        assertEquals("800", approval.path("budget").asText());
        assertEquals(confirmationId, approval.path("confirmationId").asText());
    }

    @Test
    void interruptedAndFailedWritesKeepPreviousCompleteSnapshot() throws Exception {
        Path sessions = workspace.resolve("sessions");
        FlowTracer.Store traces = new FlowTracer.Store();
        OrchestratorService chat = chat(sessions, traces);
        handle(chat, "write-failure", "为我规划行程：2027/1/3杭州到上海出差，预算5000元");
        String before = onlySnapshot(sessions);

        OrchestratorService failing = chat(sessions, traces, true);
        List<JsonNode> events = handle(failing, "write-failure", "帮我规划，预算改为100元");
        assertEquals(before, onlySnapshot(sessions));
        assertEquals(2, memory(failing).getOwned("write-failure", "demo-user", "tenant-demo").messages().size());
        assertTrue(events.stream().anyMatch(event -> "error".equals(event.path("_event").asText())
                && event.path("message").asText().contains("simulated replace failure")), events.toString());

        OrchestratorService restarted = chat(sessions, traces);
        assertEquals("5000", memory(restarted).getOwned("write-failure", "demo-user", "tenant-demo")
                .session().trip.budget);
    }

    @Test
    void sameSessionRequestsAreSerialized() throws Exception {
        Path sessions = workspace.resolve("sessions");
        SessionMemoryManager memory = new SessionMemoryManager(sessions, new ObjectMapper());
        TravelProperties properties = new TravelProperties();
        ModelFactory models = new ModelFactory(properties);
        SubAgentFactory factory = new SubAgentFactory(models, new TravelTools(), new ItineraryCardTool(),
                new KnowledgeBaseService.KnowledgeTool(new KnowledgeBaseService()),
                new ApprovalTool());
        OrchestratorService chat = new OrchestratorService(new IntentClassifier(), new DynamicPromptStateMachine(),
                new MemorySharingPolicy(memory), memory, factory, models, new FlowTracer.Store(), new PromptStore());
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        Runnable request = () -> {
            try {
                handle(chat, "concurrent", "查一下北京明天的天气");
            } catch (Throwable e) {
                failures.add(e);
            }
        };
        Thread first = new Thread(request);
        Thread second = new Thread(request);
        first.start();
        second.start();
        first.join(15000);
        second.join(15000);
        assertFalse(first.isAlive() || second.isAlive());
        assertTrue(failures.isEmpty(), failures.toString());
        SessionMemoryManager restarted = new SessionMemoryManager(sessions, new ObjectMapper());
        var snapshot = restarted.getOwned("concurrent", "demo-user", "tenant-demo");
        assertEquals(2, snapshot.turns().size());
        assertEquals(4, snapshot.messages().size());
    }

    @Test
    void corruptSnapshotReturnsErrorWithoutOverwritingOriginal() throws Exception {
        Path sessions = Files.createDirectories(workspace.resolve("sessions"));
        SessionMemoryManager memory = new SessionMemoryManager(sessions, new ObjectMapper());
        SessionMemoryManager.SessionRow session = memory.getOrCreate("broken", "demo-user", "tenant-demo");
        SessionMemoryManager.RoundDraft draft = memory.startRound(session);
        draft.appendMsg("user", "user", "原始完整快照");
        memory.commitRound(session, draft);
        Path file;
        try (var files = Files.list(sessions)) {
            file = files.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
        }
        Files.writeString(file, "{broken-json");
        OrchestratorService chat = chat(sessions, new FlowTracer.Store());
        List<JsonNode> events = handle(chat, "broken", "帮我规划，预算改为100元");
        assertTrue(events.stream().anyMatch(event -> "error".equals(event.path("_event").asText())
                && event.path("message").asText().contains("会话快照损坏")), events.toString());
        assertEquals("{broken-json", Files.readString(file));
    }

    @Test
    void legacyFilesWithSameSessionIdRemainIsolated() throws Exception {
        Path sessions = workspace.resolve("sessions");
        SessionMemoryManager memory = new SessionMemoryManager(sessions, new ObjectMapper());
        SessionMemoryManager.SessionRow mine = memory.getOrCreate("shared-id", "demo-user", "tenant-demo");
        // 模拟旧版允许不同身份使用同一 ID 时分别生成的快照。
        var legacy = new SessionMemoryManager(workspace.resolve("legacy"), mapper);
        SessionMemoryManager.SessionRow other = legacy.getOrCreate("shared-id", "other-user", "tenant-demo");
        SessionMemoryManager.RoundDraft firstDraft = memory.startRound(mine);
        firstDraft.appendMsg("user", "user", "我的会话");
        memory.commitRound(mine, firstDraft);
        SessionMemoryManager.RoundDraft secondDraft = legacy.startRound(other);
        secondDraft.appendMsg("user", "user", "其他用户会话");
        legacy.commitRound(other, secondDraft);
        try (var files = Files.list(workspace.resolve("legacy"))) {
            Path file = files.findFirst().orElseThrow();
            Files.copy(file, sessions.resolve(file.getFileName()));
        }

        SessionMemoryManager restarted = new SessionMemoryManager(sessions, new ObjectMapper());
        assertEquals("我的会话", restarted.getOwned("shared-id", "demo-user", "tenant-demo")
                .messages().get(0).text);
        assertEquals("其他用户会话", restarted.getOwned("shared-id", "other-user", "tenant-demo")
                .messages().get(0).text);
        assertThrows(SessionMemoryManager.SessionAccessDeniedException.class,
                () -> restarted.getOwned("shared-id", "other-user", "tenant-other"));
        restarted.deleteOwned("shared-id", "demo-user", "tenant-demo");
        SessionMemoryManager afterDelete = new SessionMemoryManager(sessions, new ObjectMapper());
        assertTrue(afterDelete.listSessions("demo-user", "tenant-demo").isEmpty());
        assertEquals(1, afterDelete.getOwned("shared-id", "other-user", "tenant-demo").messages().size());
    }

    private OrchestratorService chat(Path sessions, FlowTracer.Store traces) {
        return chat(sessions, traces, false);
    }

    private OrchestratorService chat(Path sessions, FlowTracer.Store traces, boolean failWrites) {
        SessionMemoryManager memory = new SessionMemoryManager(sessions, new ObjectMapper()) {
            @Override
            protected void write(SessionRow session, SessionSnapshot snapshot) {
                if (failWrites) {
                    throw new SessionStorageException("simulated replace failure", null);
                }
                super.write(session, snapshot);
            }
        };
        TravelProperties properties = new TravelProperties();
        ModelFactory models = new ModelFactory(properties);
        SubAgentFactory factory = new SubAgentFactory(models, new TravelTools(), new ItineraryCardTool(),
                new KnowledgeBaseService.KnowledgeTool(new KnowledgeBaseService()),
                new ApprovalTool(workspace.resolve("approvals.json")));
        return new OrchestratorService(new IntentClassifier(), new DynamicPromptStateMachine(),
                new MemorySharingPolicy(memory), memory, factory, models, traces, new PromptStore());
    }

    private SessionMemoryManager memory(OrchestratorService chat) throws Exception {
        var field = OrchestratorService.class.getDeclaredField("memory");
        field.setAccessible(true);
        return (SessionMemoryManager) field.get(chat);
    }

    private List<JsonNode> handle(OrchestratorService chat, String sessionId, String query) {
        return handle(chat, sessionId, query, null);
    }

    private List<JsonNode> handle(OrchestratorService chat, String sessionId, String query, String requestId) {
        List<JsonNode> events = new ArrayList<>();
        List<JsonNode> cards = new ArrayList<>();
        chat.handle(new OrchestratorService.ChatRequest(sessionId, "demo-user", "tenant-demo", query, requestId),
                (type, payload) -> {
                    JsonNode event = mapper.valueToTree(payload);
                    if (event.isObject()) {
                        ((com.fasterxml.jackson.databind.node.ObjectNode) event).put("_event", type);
                    }
                    events.add(event);
                    if ("card".equals(type)) {
                        cards.add(event.path("data"));
                    }
                });
        assertTrue(events.stream().anyMatch(event -> "done".equals(event.path("_event").asText())
                || "error".equals(event.path("_event").asText())), events.toString());
        return events.isEmpty() ? cards : events;
    }

    private JsonNode card(List<JsonNode> events, String type) {
        return events.stream().filter(event -> "card".equals(event.path("_event").asText())
                && type.equals(event.path("data").path("_card").asText()))
                .map(event -> event.path("data")).findFirst()
                .orElseThrow(() -> new AssertionError("缺少卡片 " + type + "：" + events));
    }

    private static String onlySnapshot(Path directory) throws Exception {
        try (var files = Files.list(directory)) {
            List<Path> snapshots = files.filter(path -> path.toString().endsWith(".json")).toList();
            assertEquals(1, snapshots.size());
            return Files.readString(snapshots.get(0));
        }
    }
}
