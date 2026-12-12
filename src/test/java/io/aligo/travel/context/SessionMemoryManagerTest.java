package io.aligo.travel.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionMemoryManagerTest {

    @TempDir
    Path workspace;

    @Test
    void snapshotRoundTripPreservesMessagesTurnsAndDraft() throws Exception {
        SessionMemoryManager first = new SessionMemoryManager(workspace.resolve("sessions"), new ObjectMapper());
        SessionMemoryManager.SessionRow session = first.getOrCreate("trip-1", "demo-user", "tenant-demo");
        SessionMemoryManager.RoundDraft draft = first.startRound(session);
        draft.trip().departure = "杭州";
        draft.trip().destination = "上海";
        draft.trip().date = "2027-01-03";
        draft.trip().budget = "800";
        draft.appendMsg("user", "user", "2027/1/3杭州到上海出差，预算800");
        draft.appendMsg("assistant", "main_plan_agent", "行程已保存");
        draft.appendTurn("2027/1/3杭州到上海出差，预算800", "行程已保存", "行程规划", "itinerary");
        draft.itineraryDraft("{\"_card\":\"itinerary\",\"budget\":800}");
        first.commitRound(session, draft);

        SessionMemoryManager restarted = new SessionMemoryManager(workspace.resolve("sessions"), new ObjectMapper());
        var restored = restarted.getOwned("trip-1", "demo-user", "tenant-demo");
        assertEquals(2, restored.messages().size());
        assertEquals(1, restored.turns().size());
        assertEquals("800", restored.session().trip.budget);
        assertTrue(restored.itineraryDraft().contains("itinerary"));
        var raw = new ObjectMapper().readTree(snapshotFile(workspace.resolve("sessions")).toFile());
        assertEquals(1, raw.path("schemaVersion").asInt());
    }

    @Test
    void crossTenantAndCrossUserAccessIsDeniedBeforeAndAfterRestart() {
        Path directory = workspace.resolve("sessions");
        SessionMemoryManager first = new SessionMemoryManager(directory, new ObjectMapper());
        SessionMemoryManager.SessionRow session = first.getOrCreate("trip-1", "demo-user", "tenant-demo");
        commit(first, session, "已保存轮次");
        for (var memory : List.of(first, new SessionMemoryManager(directory, new ObjectMapper()))) {
            assertDenied(memory, "demo-user", "tenant-alibaba");
            assertDenied(memory, "other-user", "tenant-demo");
            assertEquals(1, memory.listSessions("demo-user", "tenant-demo").size());
        }
    }

    private static void assertDenied(SessionMemoryManager memory, String user, String tenant) {
        var denied = SessionMemoryManager.SessionAccessDeniedException.class;
        assertThrows(denied, () -> memory.getOrCreate("trip-1", user, tenant));
        assertThrows(denied, () -> memory.getOwned("trip-1", user, tenant));
        assertThrows(denied, () -> memory.deleteOwned("trip-1", user, tenant));
        assertTrue(memory.listSessions(user, tenant).isEmpty());
    }

    @Test
    void emptyDirectoryAndUncommittedRoundHaveNoVisibleHistory() {
        var memory = new SessionMemoryManager(workspace.resolve("sessions"), new ObjectMapper());
        assertTrue(memory.listSessions().isEmpty());
        memory.getOrCreate("new-id", "demo-user", "tenant-demo");
        assertNull(memory.getOwned("new-id", "demo-user", "tenant-demo"));
        assertTrue(memory.listSessions().isEmpty());
    }

    @Test
    void incompleteJsonCannotSilentlyAcquireDefaultValues() throws Exception {
        var mapper = new ObjectMapper();
        var memory = new SessionMemoryManager(workspace, mapper);
        commit(memory, memory.getOrCreate("broken", "demo-user", "tenant-demo"), "原始消息");
        Path file = snapshotFile(workspace);
        String original = Files.readString(file);
        for (String field : List.of("schemaVersion", "messages", "turns")) {
            var tree = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(original);
            tree.remove(field);
            Files.writeString(file, tree.toString());
            var restarted = new SessionMemoryManager(workspace, mapper);
            assertThrows(SessionMemoryManager.SessionStorageException.class,
                    () -> restarted.getOrCreate("broken", "demo-user", "tenant-demo"));
            assertEquals(tree.toString(), Files.readString(file));
        }
    }

    @Test
    void missingSessionCanBeCreatedAndDeleteSurvivesRestart() {
        Path directory = workspace.resolve("sessions");
        SessionMemoryManager memory = new SessionMemoryManager(directory, new ObjectMapper());
        assertTrue(memory.getOwned("new-id", "demo-user", "tenant-demo") == null);
        commit(memory, memory.getOrCreate("new-id", "demo-user", "tenant-demo"), "旧消息");
        memory.deleteOwned("new-id", "demo-user", "tenant-demo");
        SessionMemoryManager restarted = new SessionMemoryManager(directory, new ObjectMapper());
        assertTrue(restarted.getOwned("new-id", "demo-user", "tenant-demo") == null);
        commit(restarted, restarted.getOrCreate("new-id", "demo-user", "tenant-demo"), "新消息");
        assertEquals("demo-user", restarted.getOwned("new-id", "demo-user", "tenant-demo").session().userId);
    }

    @Test
    void corruptFileIsPreservedAndDoesNotBecomeAnEmptySession() throws Exception {
        Path directory = Files.createDirectories(workspace.resolve("sessions"));
        SessionMemoryManager memory = new SessionMemoryManager(directory, new ObjectMapper());
        SessionMemoryManager.SessionRow session = memory.getOrCreate("broken", "demo-user", "tenant-demo");
        commit(memory, session, "原始完整快照");
        Path file = snapshotFile(directory);
        Files.writeString(file, "{broken-json");
        SessionMemoryManager restarted = new SessionMemoryManager(directory, new ObjectMapper());
        assertThrows(SessionMemoryManager.SessionStorageException.class,
                () -> restarted.getOwned("broken", "demo-user", "tenant-demo"));
        assertEquals("{broken-json", Files.readString(file));
    }

    @Test
    void failedReplacementKeepsPreviousSnapshot() throws Exception {
        Path directory = workspace.resolve("sessions");
        SessionMemoryManager memory = new SessionMemoryManager(directory, new ObjectMapper()) {
            @Override
            protected void write(SessionMemoryManager.SessionRow session, SessionMemoryManager.SessionSnapshot snapshot) {
                throw new SessionMemoryManager.SessionStorageException("simulated replace failure", null);
            }
        };
        SessionMemoryManager.SessionRow session = memory.getOrCreate("trip-1", "demo-user", "tenant-demo");
        SessionMemoryManager.RoundDraft draft = memory.startRound(session);
        draft.appendMsg("user", "user", "失败轮次");
        assertThrows(SessionMemoryManager.SessionStorageException.class, () -> memory.commitRound(session, draft));
        assertEquals(0, memory.messages(session).size());

        SessionMemoryManager working = new SessionMemoryManager(directory, new ObjectMapper());
        SessionMemoryManager.SessionRow persisted = working.getOrCreate("trip-1", "demo-user", "tenant-demo");
        SessionMemoryManager.RoundDraft successful = working.startRound(persisted);
        successful.appendMsg("user", "user", "完整轮次");
        working.commitRound(persisted, successful);
        Files.createDirectories(directory.resolve("blocked"));
        Files.writeString(directory.resolve("blocked").resolve("placeholder"), "");
        // 用目标路径为目录模拟原子替换失败，上一份完整文件必须仍然存在。
        Path target = snapshotFile(directory);
        Path backup = directory.resolve("backup.json");
        Files.move(target, backup);
        Files.createDirectory(target);
        SessionMemoryManager.RoundDraft failed = working.startRound(persisted);
        failed.appendMsg("user", "user", "不应写入");
        assertThrows(SessionMemoryManager.SessionStorageException.class, () -> working.commitRound(persisted, failed));
        assertTrue(Files.readString(backup).contains("完整轮次"));
        assertEquals(1, working.messages(persisted).size());
    }

    @Test
    void concurrentRoundsSerializeAndDoNotLoseMessages() throws Exception {
        Path directory = workspace.resolve("sessions");
        SessionMemoryManager memory = new SessionMemoryManager(directory, new ObjectMapper());
        SessionMemoryManager.SessionRow session = memory.getOrCreate("trip-1", "demo-user", "tenant-demo");
        Thread first = new Thread(() -> commit(memory, session, "第一轮"));
        Thread second = new Thread(() -> commit(memory, session, "第二轮"));
        first.start();
        second.start();
        first.join(5000);
        second.join(5000);
        assertFalse(first.isAlive() || second.isAlive());
        SessionMemoryManager restarted = new SessionMemoryManager(directory, new ObjectMapper());
        var messages = restarted.getOwned("trip-1", "demo-user", "tenant-demo").messages();
        assertEquals(List.of("第一轮", "第二轮"), messages.stream().map(row -> row.text).sorted().toList());
    }

    private static void commit(SessionMemoryManager memory, SessionMemoryManager.SessionRow session, String text) {
        synchronized (session) {
            SessionMemoryManager.RoundDraft draft = memory.startRound(session);
            draft.appendMsg("user", "user", text);
            memory.commitRound(session, draft);
        }
    }

    private static Path snapshotFile(Path directory) throws Exception {
        try (var files = Files.list(directory)) {
            return files.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
        }
    }
}
