package io.aligo.travel.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.aligo.travel.context.RequestIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 出差申请工具：发起审批流 + 查询申请记录（文件持久化，重启/断电不丢）。
 *
 * <p>文章"为我提申请"按钮话术恰好是规则引擎快车道的固定套路：命中后跳过
 * 意图分析直接路由到本智能体。仓库默认持久化到 data/approvals.json（进程内
 * 缓存 + 落盘），接入真实 OA 时替换为对审批系统的读写即可，代码路径完全一致。
 */
@Component
public class ApprovalTool {

    private static final Logger log = LoggerFactory.getLogger(ApprovalTool.class);
    private static final ObjectMapper OM = new ObjectMapper();
    private final Map<String, Map<String, Object>> REPO = new ConcurrentHashMap<>();
    private final Map<String, String> REQUEST_KEYS = new ConcurrentHashMap<>();
    private final AtomicInteger SEQ = new AtomicInteger(0);
    private final Path store;
    private final Path tempStore;
    private boolean storageUnavailable;

    public ApprovalTool() {
        this(Path.of("data", "approvals.json"));
    }

    ApprovalTool(Path store) {
        this.store = store.toAbsolutePath().normalize();
        this.tempStore = store.resolveSibling(store.getFileName() + ".tmp");
        load();
    }

    /** 从本地文件恢复申请单（含自增序号），服务重启后记录不丢失。 */
    private synchronized void load() {
        try {
            if (!Files.exists(store)) {
                return;
            }
            List<?> list = OM.readValue(store.toFile(), List.class);
            int max = 0;
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> raw)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> rec = (Map<String, Object>) raw;
                String id = String.valueOf(rec.get("applyId"));
                REPO.put(id, rec);
                if (rec.get("requestKey") instanceof String requestKey && !requestKey.isBlank()) {
                    String previousId = REQUEST_KEYS.putIfAbsent(requestKey, id);
                    if (previousId != null && !previousId.equals(id)) {
                        throw new IllegalStateException("申请文件中的幂等键重复：" + requestKey);
                    }
                }
                max = Math.max(max, parseSeq(id));
            }
            SEQ.set(max);
        } catch (Exception e) {
            // 损坏文件不能继续当空仓库覆盖，保留原文件供人工恢复。
            storageUnavailable = true;
            log.error("加载出差申请文件失败，已禁用申请读写以保留原文件", e);
        }
    }

    private void ensureStorageReady() {
        if (storageUnavailable) {
            throw new IllegalStateException("出差申请存储不可用，已保留原文件，请联系管理员检查");
        }
    }

    private static int parseSeq(String id) {
        try {
            String[] parts = id.split("-");
            return Integer.parseInt(parts[parts.length - 1]);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 落盘全部申请单；失败必须抛出，不能继续返回成功。 */
    private synchronized void persist() {
        try {
            Files.createDirectories(store.getParent());
            List<Map<String, Object>> list = new ArrayList<>(REPO.values());
            list.sort(Comparator.comparing(r -> String.valueOf(r.get("applyId")), Comparator.reverseOrder()));
            String json = OM.writeValueAsString(list);
            Files.write(tempStore, json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tempStore, store, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempStore, store, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("保存出差申请失败，请勿重复提交", e);
        } finally {
            try {
                Files.deleteIfExists(tempStore);
            } catch (IOException e) {
                log.warn("清理出差申请临时文件失败", e);
            }
        }
    }

    @Tool(description = "提交出差申请单，发起审批流程。")
    public String approval_submit(
            @ToolParam(name = "destination", description = "出差目的地") String destination,
            @ToolParam(name = "date", description = "出差日期 yyyy-MM-dd") String date,
            @ToolParam(name = "budget", description = "预算金额，元；可空") String budget,
            @ToolParam(name = "reason", description = "出差事由") String reason,
            RequestIdentity identity) {
        requireIdentity(identity);
        if (identity.idempotencyKey() == null || identity.idempotencyKey().isBlank()) {
            throw new IllegalArgumentException("提交出差申请缺少有效幂等键");
        }
        // 同一次用户操作可能对应多张申请单；单张申请幂等由键与业务摘要共同判断，
        // 只有完全相同的目的地、日期、预算和事由才复用原申请单。
        ensureStorageReady();
        requireText(destination, "目的地");
        requireDate(date);
        String normalizedBudget = budget == null || budget.isBlank() ? "按差标默认" : budget;
        String normalizedReason = reason == null ? "" : reason;
        // 幂等索引随申请记录持久化，重启后的网络重试仍返回原申请单。
        String requestKey = requestKey(identity);
        String fingerprint = fingerprint(destination, date, normalizedBudget, normalizedReason);
        // 整条提交临界区同步，避免并发申请复用同一序号或互相覆盖落盘内容。
        synchronized (REPO) {
            String previousId = REQUEST_KEYS.get(requestKey);
            Map<String, Object> previous = previousId == null ? null : REPO.get(previousId);
            if (previous != null) {
                if (!fingerprint.equals(previous.get("requestFingerprint"))) {
                    throw new IllegalStateException("同一幂等键不能用于内容不同的出差申请");
                }
                if (!identity.userId().equals(previous.get("userId"))
                        || !identity.tenantId().equals(previous.get("tenantId"))) {
                    throw new IllegalStateException("幂等键归属冲突，拒绝返回其他身份的申请");
                }
                return approvalCard(previous);
            }
            String id = "OA-" + String.format("%05d", SEQ.incrementAndGet());
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("applyId", id);
            rec.put("userId", identity.userId());
            rec.put("tenantId", identity.tenantId());
            rec.put("destination", destination);
            rec.put("date", date);
            rec.put("budget", normalizedBudget);
            rec.put("reason", normalizedReason);
            rec.put("requestKey", requestKey);
            rec.put("requestFingerprint", fingerprint);
            rec.put("status", "审批中（直属上级）");
            rec.put("sla", "24 小时内");
            rec.put("applyTime", LocalDate.now(ZoneId.of("Asia/Shanghai")).toString());
            REPO.put(id, rec);
            REQUEST_KEYS.put(requestKey, id);
            try {
                persist();
            } catch (RuntimeException e) {
                REPO.remove(id);
                REQUEST_KEYS.remove(requestKey, id);
                throw e;
            }
            return approvalCard(rec);
        }
    }

    @Tool(description = "查询当前用户全部出差申请记录列表。")
    public String approval_list(RequestIdentity identity) {
        requireIdentity(identity);
        ensureStorageReady();
        List<Map<String, Object>> records = new ArrayList<>();
        synchronized (REPO) {
            for (Map<String, Object> record : REPO.values()) {
                // 没有归属字段的旧记录不提供给任何用户，避免误判为公共数据。
                if (identity.userId().equals(record.get("userId"))
                        && identity.tenantId().equals(record.get("tenantId"))) {
                    records.add(Map.copyOf(record));
                }
            }
        }
        records.sort(Comparator.comparing(r -> String.valueOf(r.get("applyId")), Comparator.reverseOrder()));
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("_card", "approval_list");
        card.put("count", records.size());
        card.put("records", records);
        try {
            return OM.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化出差申请列表失败", e);
        }
    }

    private static String requestKey(RequestIdentity identity) {
        return identity.userId() + ":" + identity.tenantId() + ":" + identity.idempotencyKey();
    }

    private static String fingerprint(String destination, String date, String budget, String reason) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("destination", destination);
            payload.put("date", date);
            payload.put("budget", budget);
            payload.put("reason", reason);
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(OM.writeValueAsBytes(payload));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException("无法生成出差申请幂等摘要", e);
        }
    }

    private static void requireIdentity(RequestIdentity identity) {
        if (identity == null) {
            throw new IllegalArgumentException("出差申请工具缺少服务端身份上下文");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("提交出差申请必须提供" + field);
        }
    }

    private static void requireDate(String value) {
        requireText(value, "日期");
        try {
            LocalDate.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("出差日期必须为yyyy-MM-dd格式", e);
        }
    }

    private static String approvalCard(Map<String, Object> record) {
        Map<String, Object> card = new LinkedHashMap<>(record);
        card.put("_card", "approval");
        try {
            return OM.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化出差申请失败", e);
        }
    }
}
