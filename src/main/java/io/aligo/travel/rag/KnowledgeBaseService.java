package io.aligo.travel.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.aligo.travel.context.RequestIdentity;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 知识库服务（模拟 MaxKB 标准化 API + 多企业隔离）。
 *
 * <p>对应文章"周边生态 - RAG 知识库"章节：
 * <ul>
 *   <li>标准化 API 接口：{@code kb_search(query, topK)}，租户由服务端身份上下文提供</li>
 *   <li>多企业隔离：tenantId 自动映射到对应企业知识库（千人千面）</li>
 *   <li>本地容器化部署：内置语料，零外部依赖</li>
 * </ul>
 * 真实部署时把本服务替换为 MaxKB HTTP API 客户端即可，智能体代码零改动。
 */
@Component
public class KnowledgeBaseService {

    private record Entry(String tenant, String section, String title, List<String> tags, String content,
                         LocalDate effectiveFrom, LocalDate effectiveUntil) {
        Entry(String tenant, String section, String title, List<String> tags, String content) {
            this(tenant, section, title, tags, content, LocalDate.of(2025, 1, 1), null);
        }

        boolean activeOn(LocalDate date) {
            return !date.isBefore(effectiveFrom) && (effectiveUntil == null || !date.isAfter(effectiveUntil));
        }

        String documentId() {
            return tenant + "-travel-demo";
        }

        String text() {
            return "【" + title + "】" + content;
        }
    }

    private static final List<Entry> CORPUS = List.of(
            new Entry("tenant-alibaba", "lodging", "差旅住宿差标", List.of("差标", "住宿", "酒店", "标准"),
                    "阿里巴巴集团员工出差住宿差标：一线城市（北上广深）400 元/晚封顶；二线城市 350 元/晚；三线及以下 300 元/晚。总监及以上职级上浮 25%。"),
            new Entry("tenant-alibaba", "transport", "差旅交通差标", List.of("机票", "高铁", "交通", "差标"),
                    "国内差旅交通差标：经济舱机票；高铁二等座。因行程冲突产生改签费的，凭项目出差单按 80% 报销。旺季（十一、春节）错峰率超 60% 的机票不受价上限限制。"),
            new Entry("tenant-alibaba", "budget", "预算与差标的区别", List.of("预算", "差标", "区别"),
                    "预算是指本次差旅出行的整体预算费用。差标是指本次差旅中，出行人乘坐飞机以及入住酒店等差旅类目的费用标准。系统默认预算 ≤ 差标总和，超预算需要走二次审批。"),
            new Entry("tenant-alibaba", "approval", "出差申请审批流程", List.of("审批", "申请", "流程", "OA"),
                    "出差申请审批流程：提交行程 → 直属上级审批（24h）→ HR 备案（48h）。紧急出差可走'先出差后补单'，补单须在出差结束后 5 个工作日内完成。申请需包含目的地、时间、预算、出差事由。"),
            new Entry("tenant-alibaba", "reimbursement", "差旅报销材料清单", List.of("报销", "发票", "材料", "清单"),
                    "差旅报销材料清单：1) 机票行程单或电子发票；2) 酒店发票（需注明住宿人）；3) 出差审批单截图；4) 高铁车票纸质原件或电子票。材料不全的报销单笔次将退回。"),
            new Entry("tenant-demo", "general", "差旅通用政策", List.of("差标", "机票", "酒店"),
                    "示例企业差旅政策：境内机票经济舱、酒店 300 元封顶；申请需提前 1 个工作日提交并形成 OA 流。"),
            new Entry("tenant-demo", "emergency", "紧急出差说明", List.of("紧急", "出差", "补单"),
                    "示例企业紧急出差说明：紧急出差可在起飞前 2 小时内提交'紧急流水号'申请，事后 3 天内补办完整手续。"),
            new Entry("tenant-demo", "general-2024", "差旅通用政策（旧版）", List.of("差标", "机票", "酒店"),
                    "旧版演示政策：酒店 250 元封顶。", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)));

    /** 关键词打分检索（本地简化向量）：tags 命中的权重 3，content 命中的权重 1。 */
    public List<String> search(String tenantId, String query, int topK) {
        return searchEntries(tenantId, query, topK, LocalDate.now(ZoneId.of("Asia/Shanghai")))
                .stream().map(Entry::text).toList();
    }

    private List<Entry> searchEntries(String tenantId, String query, int topK, LocalDate date) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("知识库检索必须提供租户上下文");
        }
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("知识库检索问题不能为空");
        }
        if (topK < 1 || topK > 20) {
            throw new IllegalArgumentException("知识库返回条目数必须在1到20之间");
        }
        record Scored(Entry entry, double score) {
        }
        List<Scored> ranked = new ArrayList<>();
        for (Entry e : CORPUS) {
            if (!e.tenant().equals(tenantId) || !e.activeOn(date)) {
                continue;
            }
            double score = 0;
            for (String tag : e.tags()) {
                if (query.contains(tag)) {
                    score += 3;
                }
            }
            for (String word : tokenize(query)) {
                if (e.content().contains(word)) {
                    score += 1;
                }
            }
            if (score > 0) {
                ranked.add(new Scored(e, score));
            }
        }
        // 严格租户隔离：当前租户无结果时返回空列表，不借用其他企业政策。
        ranked.sort((a, b) -> Double.compare(b.score(), a.score()));
        return ranked.stream().limit(topK).map(Scored::entry).toList();
    }

    private List<String> tokenize(String query) {
        List<String> words = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (char c : query.toCharArray()) {
            if (Character.isLetterOrDigit(c) || c >= 0x4E00) {
                sb.append(c);
            } else if (sb.length() >= 2) {
                words.add(sb.toString());
                sb.setLength(0);
            } else {
                sb.setLength(0);
            }
        }
        if (sb.length() >= 2) {
            words.add(sb.toString());
        }
        return words;
    }

    /** 知识库检索工具（RAG 子智能体挂载的唯一工具）。 */
    @Component
    public static class KnowledgeTool {

        private static final ObjectMapper OM = new ObjectMapper();
        private final KnowledgeBaseService kb;

        public KnowledgeTool(KnowledgeBaseService kb) {
            this.kb = kb;
        }

        @Tool(description = "差旅知识库检索。返回 topK 条最相关的差旅政策/制度条目（含来源）。")
        public String kb_search(
                @ToolParam(name = "query", description = "检索问题") String query,
                @ToolParam(name = "topK", description = "返回条目数") int topK,
                RequestIdentity identity) {
            if (identity == null) {
                throw new IllegalArgumentException("知识库检索缺少服务端身份上下文");
            }
            LocalDate asOf = LocalDate.now(ZoneId.of("Asia/Shanghai"));
            List<Entry> hits = kb.searchEntries(identity.tenantId(), query, topK, asOf);
            List<Map<String, Object>> items = new ArrayList<>();
            for (int i = 0; i < hits.size(); i++) {
                Entry entry = hits.get(i);
                items.add(Map.of("idx", i + 1, "text", entry.text(), "documentId", entry.documentId(),
                        "section", entry.section(), "sectionTitle", entry.title(), "excerpt", entry.content(),
                        "effectiveFrom", entry.effectiveFrom().toString(),
                        "sourceLocator", "内置演示知识库/" + entry.documentId() + "/" + entry.section()));
            }
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("_card", "kb");
            card.put("tenant", identity.tenantId());
            card.put("asOf", asOf.toString());
            card.put("hits", items);
            try {
                return OM.writeValueAsString(card);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("序列化知识库检索结果失败", e);
            }
        }
    }
}
