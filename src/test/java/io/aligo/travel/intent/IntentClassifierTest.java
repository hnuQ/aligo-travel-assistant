package io.aligo.travel.intent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aligo.travel.intent.IntentDecision.Mode;
import io.aligo.travel.model.ScriptDirector;
import io.aligo.travel.model.ToolExecutionState;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 离线固定快车道、慢车道与混合意图的路由边界。 */
class IntentClassifierTest {

    private static final String USER_ID = "test-user";
    private static final String TENANT_ID = "tenant-alibaba";

    @Test
    void fixedItineraryPhraseUsesFastLane() {
        String query = "为我规划行程：明天杭州到上海出差";

        IntentDecision decision = new IntentClassifier().classify(query);

        assertNotNull(decision);
        assertTrue(decision.fastLane);
        assertEquals(1.0, decision.confidence);
        assertEquals(query, decision.rewrittenQuery);
        assertEquals(List.of("行程规划"), decision.intents);
        assertEquals(1, decision.targets.size());
        assertEquals("itinerary", decision.targets.get(0).agentKey());
        assertEquals("itinerary_planning_agent", decision.targets.get(0).agentName());
        assertEquals(Mode.ROUTING, decision.targets.get(0).mode());
    }

    @Test
    void fixedApprovalPhraseUsesFastLane() {
        String query = "为我提申请：2027-01-03去武汉出差，预算800";

        IntentDecision decision = new IntentClassifier().classify(query);

        assertNotNull(decision);
        assertTrue(decision.fastLane);
        assertEquals(1.0, decision.confidence);
        assertEquals(List.of("提申请"), decision.intents);
        assertEquals(1, decision.targets.size());
        assertEquals("approval", decision.targets.get(0).agentKey());
        assertEquals(Mode.ROUTING, decision.targets.get(0).mode());
    }

    @Test
    void freeFormInformationQueryFallsBackToSlowLane() {
        String query = "查一下北京明天的天气";

        IntentDecision decision = new IntentClassifier().classify(query);

        assertNull(decision, "非固定话术应进入慢车道，由意图智能体输出结构化决策");
    }

    @Test
    void mixedIntentUsesSlowLaneAndReturnsAllRoutingTargets() throws Exception {
        String query = "后天去北京出差，看看机票和酒店，顺便说下住宿报销标准";

        IntentDecision rule = new IntentClassifier().classify(query);
        assertNull(rule, "混合意图不能只按句首关键词直接路由");

        ScriptDirector.ResponseSpec response = ScriptDirector.nextStep(
                "intent", query, 0, USER_ID, TENANT_ID, ToolExecutionState.SUCCESS);
        JsonNode decision = decisionJson(response.text);

        assertTrue(response.isFinal(), "意图识别智能体应输出结构化决策文本而非工具调用");
        assertEquals(List.of("行程规划", "信息查询", "知识库问答"), strings(decision, "intents"));
        assertEquals(List.of("itinerary", "info", "knowledge"), strings(decision, "targets"));
        assertEquals(0.92, decision.path("confidence").asDouble());
        String rewritten = decision.path("rewritten_query").asText();
        assertTrue(rewritten.startsWith(query), "query 改写必须保留原始意图");
        assertTrue(rewritten.contains(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                .plusDays(2).toString()), "慢车道改写应给出口语日期对应的确定日期");
    }

    @Test
    void fastLanePrefixDoesNotSwallowAdditionalIntents() {
        String query = "为我规划行程，并查机票酒店和报销政策";

        assertNull(new IntentClassifier().classify(query),
                "固定前缀后仍附加独立意图时，应保留慢车道的多意图识别");
    }

    private static JsonNode decisionJson(String text) throws Exception {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        assertTrue(start >= 0 && end > start, "慢车道响应必须包含结构化决策 JSON");
        return new ObjectMapper().readTree(text.substring(start, end + 1));
    }

    private static List<String> strings(JsonNode node, String field) {
        List<String> values = new ArrayList<>();
        node.path(field).forEach(value -> values.add(value.asText()));
        return values;
    }
}
