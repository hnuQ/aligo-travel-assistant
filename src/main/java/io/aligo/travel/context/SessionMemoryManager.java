package io.aligo.travel.context;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 会话记忆管理（三张表，对应文章上下文工程-数据表关系）。
 *
 * <p>单进程部署时每会话保存一份带版本号的JSON快照；同一会话的读改写在会话锁内串行，
 * 通过同目录临时文件原子替换，完整一轮成功后才发布内存快照。
 */
@Component
public class SessionMemoryManager {

    public static class SessionRow {
        public String sessionId;
        public String userId;
        public String tenantId;
        public String title;
        public long createdAt = Instant.now().toEpochMilli();
        public long lastActiveAt = createdAt;
        /** 行程槽位状态（动态 Prompt 状态机的输入） */
        public TripState trip = new TripState();
    }

    public static class MsgRow {
        public long ts = Instant.now().toEpochMilli();
        public String role;    // user | assistant
        public String agent;   // 产出该消息的 agent 名
        public String text;
        public List<String> cards = new ArrayList<>();
    }

    public static class TurnRow {
        public long ts = Instant.now().toEpochMilli();
        public String query;
        public String answer;
        public String intent;   // 本轮识别出的意图（慢车道）/ 规则命中（快车道）
        public String agents;
    }

    public static class TripState {
        public String departure;
        public String destination;
        public String date;
        public String budget;
        public String stage = "COLLECT"; // COLLECT | PLAN | BOOK | DONE
    }

    /** 一轮聊天的暂存副本，只有成功落盘后才对外可见。 */
    public static final class RoundDraft {
        private final SessionRow session;
        private final List<MsgRow> messages;
        private final List<TurnRow> turns;
        private String itineraryDraft;

        RoundDraft(SessionSnapshot snapshot, ObjectMapper mapper) {
            this.session = copy(snapshot.session, mapper);
            this.messages = new ArrayList<>(snapshot.messages);
            this.turns = new ArrayList<>(snapshot.turns);
            this.itineraryDraft = snapshot.itineraryDraft;
        }

        public String itineraryDraft() {
            return itineraryDraft;
        }

        public SessionRow session() {
            return session;
        }

        public TripState trip() {
            return session.trip;
        }

        public void appendMsg(String role, String agent, String text) {
            MsgRow msg = new MsgRow();
            msg.role = role;
            msg.agent = agent;
            msg.text = text;
            messages.add(msg);
        }

        public void appendTurn(String query, String answer, String intent, String agents) {
            TurnRow turn = new TurnRow();
            turn.query = query;
            turn.answer = answer;
            turn.intent = intent;
            turn.agents = agents;
            turns.add(turn);
        }

        public void itineraryDraft(String cardJson) {
            this.itineraryDraft = cardJson;
        }
    }

    static final class SessionSnapshot {
        public int schemaVersion = SCHEMA_VERSION;
        transient boolean pending;
        public SessionRow session;
        public List<MsgRow> messages = new ArrayList<>();
        public List<TurnRow> turns = new ArrayList<>();
        public String itineraryDraft;
    }

    public record SessionSnapshotView(SessionRow session, List<MsgRow> messages, List<TurnRow> turns,
                                      String itineraryDraft) {
    }

    public static class SessionAccessDeniedException extends RuntimeException {
        public SessionAccessDeniedException() {
            super("会话不属于当前用户或租户，拒绝访问");
        }
    }

    public static class SessionStorageException extends RuntimeException {
        public SessionStorageException(String message, Exception cause) {
            super(message, cause);
        }
    }

    public static class SessionNotFoundException extends RuntimeException {
        public SessionNotFoundException(String sessionId) {
            super("会话不存在：" + sessionId);
        }
    }

    private static final int SCHEMA_VERSION = 1;
    private final Map<SessionKey, SessionSnapshot> snapshots = new ConcurrentHashMap<>();
    private boolean indexed;
    private final Path directory;
    private final ObjectMapper mapper;

    /** 兼容测试和纯内存调用；Spring使用带目录的构造器。 */
    public SessionMemoryManager() {
        this(null, new ObjectMapper());
    }

    @Autowired
    public SessionMemoryManager(@Value("${travel.session-dir:data/sessions}") String directory) {
        this(directory == null || directory.isBlank() ? null : Path.of(directory), new ObjectMapper());
    }

    SessionMemoryManager(Path directory, ObjectMapper mapper) {
        this.directory = directory;
        this.mapper = mapper;
    }

    /** 已存在的会话只能由其所属用户和租户访问。 */
    public SessionRow getOrCreate(String sessionId, String userId, String tenantId) {
        String id = sessionId == null || sessionId.isBlank()
                ? UUID.randomUUID().toString() : sessionId;
        SessionKey key = new SessionKey(tenantId, userId, id);
        synchronized (snapshots) {
            SessionSnapshot snapshot = findOwned(key);
            if (snapshot != null) {
                return snapshot.session;
            }
            SessionRow row = new SessionRow();
            row.sessionId = id;
            row.userId = userId;
            row.tenantId = tenantId;
            snapshot = new SessionSnapshot();
            snapshot.pending = true;
            snapshot.session = row;
            snapshots.put(key, snapshot);
            return row;
        }
    }

    /** 调试读取必须校验租户与用户，且只读取已提交的同一份快照。 */
    public SessionSnapshotView getOwned(String sessionId, String userId, String tenantId) {
        SessionKey key = new SessionKey(tenantId, userId, sessionId);
        synchronized (snapshots) {
            SessionSnapshot snapshot = findOwned(key);
            if (snapshot == null || snapshot.pending) {
                return null;
            }
            return new SessionSnapshotView(copy(snapshot.session, mapper), new ArrayList<>(snapshot.messages),
                    new ArrayList<>(snapshot.turns), snapshot.itineraryDraft);
        }
    }

    public List<SessionRow> listSessions() {
        return listSessions(null, null);
    }

    /** 调试列表只返回指定用户和租户已提交的会话。 */
    public List<SessionRow> listSessions(String userId, String tenantId) {
        synchronized (snapshots) {
            indexDirectory();
            List<SessionRow> all = new ArrayList<>();
            for (SessionSnapshot snapshot : snapshots.values()) {
                if (snapshot.pending) continue;
                SessionRow row = snapshot.session;
                if ((userId == null || java.util.Objects.equals(row.userId, userId))
                        && (tenantId == null || java.util.Objects.equals(row.tenantId, tenantId))) {
                    all.add(copy(row, mapper));
                }
            }
            all.sort(Comparator.comparingLong((SessionRow row) -> row.lastActiveAt).reversed());
            return all;
        }
    }

    /** 旧调试路径；需要身份校验的Web读取使用 {@link #getOwned}。 */
    public List<MsgRow> messages(SessionRow session) {
        return List.copyOf(snapshot(session).messages);
    }

    public RoundDraft startRound(SessionRow session) {
        synchronized (snapshots) {
            return new RoundDraft(snapshot(session), mapper);
        }
    }

    public List<TurnRow> turns(SessionRow session, int last) {
        List<TurnRow> all = snapshot(session).turns;
        if (last <= 0) {
            return List.of();
        }
        return List.copyOf(all.subList(Math.max(0, all.size() - last), all.size()));
    }

    /** 调用方持有会话锁；失败时内存仍指向上一份完整快照。 */
    public void commitRound(SessionRow session, RoundDraft draft) {
        synchronized (session) {
            snapshot(session);
            if (!key(session).equals(key(draft.session))) {
                throw new SessionAccessDeniedException();
            }
            SessionSnapshot persisted = new SessionSnapshot();
            persisted.session = draft.session;
            persisted.session.lastActiveAt = Instant.now().toEpochMilli();
            persisted.messages = new ArrayList<>(draft.messages);
            persisted.turns = new ArrayList<>(draft.turns);
            persisted.itineraryDraft = draft.itineraryDraft;
            if (directory != null) {
                write(session, persisted);
            }
            synchronized (snapshots) {
                copyInto(session, persisted.session);
                persisted.session = session;
                snapshots.put(key(session), persisted);
            }
        }
    }

    /** 文件删除成功后才移除内存记录；与同会话写入共用会话锁。 */
    public void deleteOwned(String sessionId, String userId, String tenantId) {
        SessionKey key = new SessionKey(tenantId, userId, sessionId);
        SessionRow session;
        synchronized (snapshots) {
            SessionSnapshot current = findOwned(key);
            if (current == null) throw new SessionNotFoundException(sessionId);
            session = current.session;
        }
        synchronized (session) {
            // 等待会话锁期间可能已被清理并重建，不能删除新会话。
            if (snapshot(session).pending) throw new SessionNotFoundException(sessionId);
            try {
                if (directory != null) {
                    Files.delete(path(session));
                }
            } catch (IOException e) {
                throw new SessionStorageException("删除会话失败：" + sessionId, e);
            }
            synchronized (snapshots) {
                snapshots.remove(key);
            }
        }
    }

    public int count() {
        return listSessions().size();
    }

    private SessionSnapshot snapshot(SessionRow session) {
        SessionSnapshot snapshot = snapshots.get(key(session));
        if (snapshot == null || snapshot.session != session) {
            throw new SessionNotFoundException(session.sessionId);
        }
        return snapshot;
    }

    /** 持有 snapshots 锁。旧版同名快照只对各自原主可见，禁止新身份复用已有 ID。 */
    private SessionSnapshot findOwned(SessionKey key) {
        indexDirectory();
        SessionSnapshot snapshot = snapshots.get(key);
        if (snapshot != null) return snapshot;
        if (directory != null) {
            Path file = directory.resolve(fileName(key) + ".json");
            // 索引时跳过的坏文件，访问其所属会话时必须明确报错。
            if (!Files.notExists(file)) {
                snapshot = read(file);
                if (!key.equals(key(snapshot.session))) throw new SessionAccessDeniedException();
                snapshots.put(key, snapshot);
                return snapshot;
            }
        }
        if (snapshots.keySet().stream().anyMatch(existing -> existing.sessionId().equals(key.sessionId()))) {
            throw new SessionAccessDeniedException();
        }
        return null;
    }

    /** 单进程首次访问时恢复归属信息。损坏的单份快照不阻塞其他会话。 */
    private void indexDirectory() {
        if (indexed || directory == null) return;
        if (!Files.notExists(directory)) {
            try (var files = Files.list(directory)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".json")).toList()) {
                    try {
                        SessionSnapshot loaded = read(file);
                        snapshots.putIfAbsent(key(loaded.session), loaded);
                    } catch (SessionStorageException e) {
                        org.slf4j.LoggerFactory.getLogger(SessionMemoryManager.class)
                                .warn("无法索引会话快照，已保留原件：{}", file, e);
                    }
                }
            } catch (IOException e) {
                throw new SessionStorageException("读取会话目录失败：" + directory, e);
            }
        }
        indexed = true;
    }

    private SessionSnapshot read(Path file) {
        try (var input = Files.newInputStream(file)) {
            JsonNode root = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(input);
            if (root == null || !root.path("schemaVersion").isInt()
                    || root.path("schemaVersion").intValue() != SCHEMA_VERSION) {
                throw new SessionStorageException("会话快照格式或版本不受支持：" + file, null);
            }
            JsonNode row = root.path("session");
            if (!root.path("messages").isArray() || !root.path("turns").isArray()
                    || !row.path("trip").path("stage").isTextual()
                    || !row.path("createdAt").isIntegralNumber() || !row.path("lastActiveAt").isIntegralNumber()
                    || row.path("sessionId").asText("").isBlank() || row.path("userId").asText("").isBlank()
                    || row.path("tenantId").asText("").isBlank()) {
                throw new SessionStorageException("会话快照缺少必要字段：" + file, null);
            }
            SessionSnapshot snapshot = mapper.treeToValue(root, SessionSnapshot.class);
            if (snapshot.messages.contains(null) || snapshot.turns.contains(null)
                    || (snapshot.itineraryDraft != null
                    && !"itinerary".equals(mapper.readTree(snapshot.itineraryDraft).path("_card").asText()))) {
                throw new SessionStorageException("会话消息或草稿损坏：" + file, null);
            }
            SessionKey key = key(snapshot.session);
            if (!file.getFileName().toString().equals(fileName(key) + ".json")) {
                throw new SessionStorageException("会话快照标识与文件名不符：" + file, null);
            }
            return snapshot;
        } catch (SessionStorageException e) {
            throw e;
        } catch (Exception e) {
            throw new SessionStorageException("会话快照损坏，原件已保留：" + file, e);
        }
    }

    /** 单独提取以便测试在替换步骤注入失败。 */
    protected void write(SessionRow session, SessionSnapshot snapshot) {
        Path target = path(session);
        Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.createDirectories(directory);
            mapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), snapshot);
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException("会话保存已取消");
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new SessionStorageException("文件系统不支持原子替换，拒绝覆盖会话：" + target, e);
            }
        } catch (IOException e) {
            throw new SessionStorageException("写入会话快照失败：" + target, e);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException e) {
                logWriteCleanupFailure(temporary, e);
            }
        }
    }

    private static void logWriteCleanupFailure(Path temporary, IOException e) {
        org.slf4j.LoggerFactory.getLogger(SessionMemoryManager.class)
                .warn("清理会话临时文件失败：{}", temporary, e);
    }

    private Path path(SessionRow session) {
        return directory.resolve(fileName(key(session)) + ".json");
    }

    private static String fileName(SessionKey key) {
        return safeFileId(key.tenantId() + "\n" + key.userId() + "\n" + key.sessionId());
    }

    /** 服务端生成文件名，身份变化不会让不同用户读到彼此的路径。 */
    private static String safeFileId(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256不可用", e);
        }
    }

    private static SessionKey key(SessionRow session) {
        return new SessionKey(session.tenantId, session.userId, session.sessionId);
    }

    private record SessionKey(String tenantId, String userId, String sessionId) {
    }

    private static SessionRow copy(SessionRow source, ObjectMapper mapper) {
        try {
            return mapper.readValue(mapper.writeValueAsBytes(source), SessionRow.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void copyInto(SessionRow target, SessionRow source) {
        target.userId = source.userId;
        target.tenantId = source.tenantId;
        target.title = source.title;
        target.createdAt = source.createdAt;
        target.lastActiveAt = source.lastActiveAt;
        target.trip = source.trip;
    }
}
