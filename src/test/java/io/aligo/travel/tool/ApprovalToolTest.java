package io.aligo.travel.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aligo.travel.context.RequestIdentity;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 审批幂等：同键重试复用、冲突拒绝、落盘恢复后仍可复用。 */
class ApprovalToolTest {

    @TempDir
    Path tempDir;

    @Test
    void sameKeyReturnsOriginalApprovalAndConflictIsRejected() throws Exception {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1", "request-1");
        String first = tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity);
        String second = tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity);
        assertEquals("approval", json(first).path("_card").asText());
        assertEquals("approval", json(second).path("_card").asText());
        assertEquals(json(first).get("applyId"), json(second).get("applyId"));
        assertEquals(1, approvals().size());
        assertThrows(IllegalStateException.class,
                () -> tool.approval_submit("北京", "2026-12-12", "2000", "项目验收", identity));
        RequestIdentity otherUser = new RequestIdentity("other-user", "tenant-demo", "session-2", "request-1");
        String other = tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", otherUser);
        assertNotEquals(json(first).get("applyId"), json(other).get("applyId"));
        assertEquals(2, approvals().size());
    }

    @Test
    void persistedApprovalIsReusedByFreshToolInstance() throws Exception {
        ApprovalTool firstTool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-alibaba", "session-1", "persisted-key");
        String first = firstTool.approval_submit("杭州", "2026-12-12", null, "拜访客户", identity);
        ApprovalTool reloadedTool = new ApprovalTool(store());
        String second = reloadedTool.approval_submit("杭州", "2026-12-12", null, "拜访客户", identity);
        assertEquals(json(first).get("applyId"), json(second).get("applyId"));
        assertEquals(1, approvals().size());
    }

    @Test
    void submitWithoutIdempotencyKeyIsRejected() {
        ApprovalTool tool = new ApprovalTool(store());
        RequestIdentity identity = new RequestIdentity("demo-user", "tenant-demo", "session-1");
        assertThrows(IllegalArgumentException.class,
                () -> tool.approval_submit("上海", "2026-12-12", "2000", "项目验收", identity));
    }

    private static JsonNode json(String value) throws Exception {
        return new ObjectMapper().readTree(value);
    }

    private List<?> approvals() throws Exception {
        return new ObjectMapper().readValue(store().toFile(), List.class);
    }

    private Path store() {
        return tempDir.resolve("data").resolve("approvals.json");
    }

}
