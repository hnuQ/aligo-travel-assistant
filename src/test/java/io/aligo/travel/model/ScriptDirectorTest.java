package io.aligo.travel.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.aligo.travel.model.ScriptedMockModel;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 离线固定日期边界、零政策命中和主智能体按子任务汇总的实际输出。 */
class ScriptDirectorTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String USER_ID = "test-user";
    private static final String TENANT_ID = "tenant-alibaba";

    @Test
    void explicitItineraryDatesArePassedToEveryTravelToolWithoutRollingThem() {
        LocalDate today = LocalDate.now(SHANGHAI);
        String query = "规划2027-01-03杭州到上海的行程";

        for (int round : new int[] {0, 1, 3}) {
            ScriptDirector.ResponseSpec response = next("itinerary", query, round);
            assertFalse(response.isFinal(), "第 " + round + " 轮应继续调用行程工具");
            assertNotNull(response.toolInput);
            assertEquals("2027-01-03", round == 1
                            ? response.toolInput.get("checkInDate") : response.toolInput.get("date"),
                    "机票、酒店和行程卡片必须复用同一个确定日期");
        }
        assertEquals("上海", next("itinerary", query, 2).toolInput.get("city"));
        assertTrue(today.isBefore(LocalDate.parse("2027-01-03")),
                "测试数据应在当前日期之后，避免日期断言失去边界意义");

        ScriptDirector.ResponseSpec hotel = next("itinerary", query, 1);
        assertEquals("2027-01-03", hotel.toolInput.get("checkInDate"));
    }

    @Test
    void itineraryDefaultsUseTheFollowingDayInShanghai() {
        LocalDate today = LocalDate.now(SHANGHAI);
        String query = "杭州到上海出差";
        String expected = today.plusDays(1).toString();

        assertEquals(expected, next("itinerary", query, 0).toolInput.get("date"));
        assertEquals(expected, next("itinerary", query, 1).toolInput.get("checkInDate"));
        assertEquals(expected, next("itinerary", query, 3).toolInput.get("date"));
        assertTrue(next("itinerary", query, 4).text.contains(expected));
    }

    @Test
    void policyWithNoHitsDoesNotProduceAPolicyConclusion() {
        String query = "火星差旅政策是什么";
        List<Msg> messages = List.of(
                Msg.builder().role(MsgRole.SYSTEM)
                        .textContent(ScriptedMockModel.AGENT_MARKER.formatted("knowledge")).build(),
                Msg.builder().role(MsgRole.USER).textContent(query).build(),
                Msg.builder().role(MsgRole.ASSISTANT).content(ToolUseBlock.builder()
                        .id("kb-1").name("kb_search").input(java.util.Map.of("query", query, "topK", 3))
                        .content("{\"query\":\"火星差旅政策是什么\",\"topK\":3}").build()).build(),
                Msg.builder().role(MsgRole.TOOL).content(ToolResultBlock.builder()
                        .id("kb-1").name("kb_search").output(TextBlock.builder()
                                .text("{\"_card\":\"kb\",\"hits\":[]}").build()).build()).build());

        ScriptDirector.ResponseSpec first = next("knowledge", query, 0);
        var response = new ScriptedMockModel(USER_ID, TENANT_ID)
                .stream(messages, List.of(), null).blockFirst();
        assertNotNull(response);
        String text = response.getContent().stream()
                .filter(TextBlock.class::isInstance).map(TextBlock.class::cast)
                .map(TextBlock::getText).reduce("", String::concat);

        assertEquals("kb_search", first.toolName);
        assertEquals(query, first.toolInput.get("query"));
        assertNotNull(text);
        assertTrue(text.contains("未检索到匹配的差旅政策条目"));
        assertTrue(text.contains("不能据此给出报销或差标结论"));
        assertFalse(text.contains("已检索到相关政策条目"),
                "零命中时不能沿用检索成功话术");
    }

    @Test
    void mainSummaryKeepsWeatherSuccessWhenPolicyFails() {
        ScriptDirector.ResponseSpec response = mainSummary("""
                {
                  "query": "查一下上海天气和火星差旅政策",
                  "results": [
                    {
                      "agentKey": "info",
                      "agentName": "info_query_agent",
                      "status": "SUCCESS",
                      "cards": ["weather"],
                      "text": "已查到上海天气：多云，12至18摄氏度（见天气卡片）。",
                      "failureReason": null
                    },
                    {
                      "agentKey": "knowledge",
                      "agentName": "rag_knowledge_agent",
                      "status": "FAILED",
                      "cards": [],
                      "text": "本次操作未完成：知识库服务超时。不要将本结果视为已查询成功。",
                      "failureReason": "知识库服务超时"
                    }
                  ]
                }
                """);

        assertNotNull(response.text);
        assertTrue(response.text.contains("信息查询"), "成功的信息查询必须保留在汇总中");
        assertTrue(response.text.contains("查询结果见卡片"));
        assertTrue(response.text.contains("政策问答"), "失败的政策子任务也必须单独出现");
        assertTrue(response.text.contains("检索未成功"));
        assertFalse(response.text.contains("信息查询：查询未完成"),
                "天气成功不能被政策失败全局污染");
        assertFalse(response.text.contains("本次处理未全部完成"),
                "有成功项时不能把整个请求表述为全部失败");
        assertTrue(response.text.contains("本次处理存在部分失败"), "应明确标出部分失败");
        assertTrue(response.text.contains("知识库服务超时"), "失败原因应保留在主汇总中");
    }

    @Test
    void approvalRecordQuerySummaryDoesNotSuggestSubmittingAnApplication() {
        ScriptDirector.ResponseSpec response = mainSummary("""
                {
                  "query": "查询所有出差申请记录",
                  "results": [
                    {
                      "agentKey": "approval",
                      "agentName": "approval_agent",
                      "status": "SUCCESS",
                      "cards": ["approval_list"],
                      "text": "已拉取你的出差申请记录（见上方列表卡片）。如有需要，可针对其中某一张补充说明、修改或催办。",
                      "failureReason": null
                    }
                  ]
                }
                """);

        assertNotNull(response.text);
        assertTrue(response.text.contains("出差申请"));
        assertTrue(response.text.contains("记录已查询"));
        assertFalse(response.text.contains("审批单已提交"), "纯查询不能出现提交成功话术");
        assertFalse(response.text.contains("我可以同时提交出差申请"),
                "纯查询不能附带提交申请的引导话术");
        assertFalse(response.text.contains("走审批"), "纯查询不能附带审批提交建议");
    }

    private static ScriptDirector.ResponseSpec next(String agentKey, String query, int round) {
        return ScriptDirector.nextStep(agentKey, query, round, USER_ID, TENANT_ID,
                ToolExecutionState.SUCCESS);
    }

    private static ScriptDirector.ResponseSpec mainSummary(String structuredInput) {
        return ScriptDirector.nextStep("main", structuredInput,
                0, USER_ID, TENANT_ID, ToolExecutionState.SUCCESS);
    }
}
