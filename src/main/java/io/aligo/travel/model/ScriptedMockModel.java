package io.aligo.travel.model;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;
import io.aligo.travel.model.ScriptDirector.ResponseSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 剧本模型：实现 AgentScope {@link Model} 接口，用确定性剧本替代真实 LLM。
 *
 * <p>价值：agent 的 Hook、事件流、工具执行、思考链、Trace 火焰图等全部走真实
 * 代码路径（ReActAgent 并不感知模型是真是假），使得系统在没有 API Key 的离线
 * 环境下也能完整复现文章架构；一旦配置 {@code DASHSCOPE_API_KEY}，同一套编排
 * 立即切换为通义千问（文章选型：AgentScope 对 Qwen 原生支持）。
 */
public class ScriptedMockModel implements Model {

    /** Agent 身份标记：写在 sysPrompt 开头，mock 版据此走剧本。 */
    public static final String AGENT_MARKER = "[AGENT:%s]";

    private final String userId;
    private final String tenantId;

    public ScriptedMockModel(String userId, String tenantId) {
        this.userId = userId;
        this.tenantId = tenantId;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        String agentKey = agentKeyOf(messages);
        String userText = lastUserText(messages);
        int toolRound = countToolRounds(messages);
        ToolExecutionState toolState = latestToolState(messages);

        ResponseSpec spec = ScriptDirector.nextStep(agentKey, userText, toolRound,
                userId, tenantId, toolState);
        if ("knowledge".equals(agentKey) && toolRound > 0 && !toolState.failed()) {
            JsonNode hits = latestKnowledgeHits(messages);
            if (hits == null) {
                spec.text = "未能读取政策依据，请核对知识库结果后重试。";
            } else if (hits.isEmpty()) {
                spec.text = "未检索到匹配的差旅政策条目，不能据此给出报销或差标结论。"
                        + "请确认所属企业租户，或联系管理员补充知识库后重试。";
            } else {
                JsonNode evidence = hits.get(0);
                spec.text = "演示语料摘录：" + evidence.path("excerpt").asText()
                        + "\n来源：" + evidence.path("sourceLocator").asText()
                        + "，生效日期 " + evidence.path("effectiveFrom").asText() + "。";
            }
        }
        if ("approval".equals(agentKey) && toolRound > 0) {
            JsonNode latest = latestApprovalCard(messages);
            if (latest != null && "approval_confirmation".equals(latest.path("_card").asText())) {
                if ("确认".equals(userText.trim())) {
                    String confirmationId = latest.path("confirmationId").asText();
                    if (!confirmationId.isBlank()) {
                        spec.toolName = "approval_confirm";
                        spec.toolInput = Map.of("confirmationId", confirmationId);
                        spec.thinking = "用户已明确确认，使用当前会话的待确认编号提交申请";
                        spec.text = null;
                    }
                } else {
                    spec.text = "已保留待确认申请，尚未提交。修改申请信息后会生成新的确认编号，需要重新确认。";
                }
            } else if (latest != null && "approval".equals(latest.path("_card").asText())) {
                spec.text = "出差申请已提交（审批单见上方卡片），审批通过后会短信通知。";
            }
        }
        if ("approval".equals(agentKey) && toolRound == 0
                && userText.trim().matches("确认\\s+CONF-\\S+")) {
            spec.toolName = "approval_confirm";
            spec.toolInput = Map.of("confirmationId", userText.trim().substring(3).trim());
            spec.thinking = "用户已明确确认，提交其指定的待确认申请编号";
            spec.text = null;
        }
        if ("approval".equals(agentKey) && "确认".equals(userText.trim()) && toolRound == 0) {
            spec.text = "请使用待确认卡片中的按钮完成确认，不要直接发送不含编号的“确认”。";
        }
        ChatResponse response = toChatResponse(spec, inputTokensOf(messages));

        // 模拟推理耗时：思考链有节奏地展开，火焰图上也能看到 LLM 时间片
        return Flux.just(response).delayElements(Duration.ofMillis(600));
    }

    @Override
    public String getModelName() {
        return "mock:scripted-qwen";
    }

    // ------------------------------------------------------------------

    private ChatResponse toChatResponse(ResponseSpec spec, int inputTokens) {
        var content = new ArrayList<io.agentscope.core.message.ContentBlock>();
        if (spec.thinking != null && !spec.thinking.isBlank()) {
            content.add(ThinkingBlock.builder().thinking(spec.thinking).build());
        }
        if (spec.isFinal()) {
            content.add(TextBlock.builder().text(spec.text).build());
        } else {
            // content 字段是工具调用的“原始 JSON 参数”（对应真实模型流式输出的 arguments），
            // 框架 ToolValidator 用它做 JSON Schema 校验；input Map 用于实际执行。
            content.add(ToolUseBlock.builder()
                    .id(UUID.randomUUID().toString())
                    .name(spec.toolName)
                    .input(spec.toolInput)
                    .content(JsonUtils.getJsonCodec().toJson(spec.toolInput))
                    .build());
        }
        int outTokens = Math.max(16, totalLen(spec) / 4);
        return ChatResponse.builder()
                .id(UUID.randomUUID().toString())
                .content(content)
                .usage(new ChatUsage(inputTokens, outTokens, 0.6))
                .finishReason("stop")
                .build();
    }

    private int totalLen(ResponseSpec spec) {
        int len = 0;
        if (spec.thinking != null) {
            len += spec.thinking.length();
        }
        if (spec.text != null) {
            len += spec.text.length();
        }
        if (spec.toolInput != null) {
            len += spec.toolInput.toString().length();
        }
        return len;
    }

    private int inputTokensOf(List<Msg> messages) {
        int chars = 0;
        for (Msg m : messages) {
            String t = m.getTextContent();
            if (t != null) {
                chars += t.length();
            }
        }
        return Math.max(32, chars / 4);
    }

    private String agentKeyOf(List<Msg> messages) {
        if (!messages.isEmpty()) {
            String sys = messages.get(0).getTextContent();
            if (sys != null && sys.contains("[AGENT:")) {
                int i = sys.indexOf("[AGENT:");
                int j = sys.indexOf(']', i);
                if (j > i) {
                    return sys.substring(i + 7, j);
                }
            }
        }
        return "unknown";
    }

    private String lastUserText(List<Msg> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg m = messages.get(i);
            if (m.getRole() == MsgRole.USER) {
                String t = m.getTextContent();
                if (t != null && !t.isBlank()) {
                    return t;
                }
            }
        }
        return messages.isEmpty() ? "" : "" + messages.get(messages.size() - 1).getTextContent();
    }

    private ToolExecutionState latestToolState(List<Msg> messages) {
        ToolExecutionState state = ToolExecutionState.SUCCESS;
        // 只检查最后一轮工具调用后的结果，遇到新用户问题即停止读取历史状态。
        int start = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (!messages.get(i).getContentBlocks(ToolUseBlock.class).isEmpty()) {
                start = i + 1;
            }
        }
        if (start < 0) {
            return state;
        }
        for (int i = start; i < messages.size(); i++) {
            Msg message = messages.get(i);
            if (message.getRole() == MsgRole.USER) {
                break;
            }
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                ToolResultState resultState = ToolResultStateUtil.completedState(result);
                if (resultState != ToolResultState.SUCCESS) {
                    StringBuilder output = new StringBuilder();
                    for (var block : result.getOutput()) {
                        if (block instanceof TextBlock text && text.getText() != null) {
                            output.append(text.getText());
                        }
                    }
                    state = ToolExecutionState.failure("tool state=" + resultState
                            + (output.length() == 0 ? "" : "：" + output));
                }
            }
        }
        return state;
    }

    private JsonNode latestKnowledgeHits(List<Msg> messages) {
        ObjectMapper mapper = new ObjectMapper();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (message.getRole() == MsgRole.USER) {
                break;
            }
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                if (result.getOutput() == null) {
                    continue;
                }
                for (var block : result.getOutput()) {
                    if (!(block instanceof TextBlock text) || text.getText() == null) {
                        continue;
                    }
                    try {
                        JsonNode card = mapper.readTree(text.getText());
                        // 部分工具结果会再包一层JSON字符串，先解包再读取卡片字段。
                        if (card.isTextual()) {
                            card = mapper.readTree(card.asText());
                        }
                        if (card != null && card.path("hits").isArray()) {
                            return card.get("hits");
                        }
                    } catch (Exception ignored) {
                        // 无法解析时保留原剧本，不把未知结果误报为空。
                    }
                }
            }
        }
        return null;
    }

    private JsonNode latestApprovalCard(List<Msg> messages) {
        ObjectMapper mapper = new ObjectMapper();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg message = messages.get(i);
            if (message.getRole() == MsgRole.USER) {
                break;
            }
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                if (result.getOutput() == null) {
                    continue;
                }
                for (var block : result.getOutput()) {
                    if (!(block instanceof TextBlock text) || text.getText() == null) {
                        continue;
                    }
                    try {
                        JsonNode card = mapper.readTree(text.getText());
                        if (card.isTextual()) {
                            card = mapper.readTree(card.asText());
                        }
                        if (card.isObject() && card.path("_card").asText().startsWith("approval")) {
                            return card;
                        }
                    } catch (Exception ignored) {
                        // 非审批工具结果不参与确认判断。
                    }
                }
            }
        }
        return null;
    }

    private int countToolRounds(List<Msg> messages) {
        int n = 0;
        for (Msg m : messages) {
            if (!m.getContentBlocks(ToolUseBlock.class).isEmpty()) {
                n++;
            }
        }
        return n;
    }
}

