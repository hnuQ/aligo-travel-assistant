package io.aligo.travel.web;

import io.aligo.travel.agent.OrchestratorService;
import io.aligo.travel.agent.OrchestratorService.ChatRequest;
import io.aligo.travel.agent.OrchestratorService.EventSink;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 聊天SSE端点：已认证用户、服务端租户白名单、可取消的有界后台执行。 */
@RestController
@RequestMapping("/api/chat")
public class ChatController extends AuthenticatedUserController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private static final int MAX_CHAT_WORKERS = 32;
    private static final long MAX_QUERY_LENGTH = 4_000;
    private static final long MAX_ID_LENGTH = 128;

    private final OrchestratorService orchestrator;
    private final ObjectMapper om = new ObjectMapper();
    private final ExecutorService worker;
    private final Semaphore slots = new Semaphore(MAX_CHAT_WORKERS);

    public ChatController(OrchestratorService orchestrator) {
        this.orchestrator = orchestrator;
        this.worker = new ThreadPoolExecutor(0, MAX_CHAT_WORKERS,
                60L, TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "chat-worker");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }

    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(required = false) String sessionId,
                             @RequestParam(required = false) String tenantId,
                             @RequestParam String query,
                             @RequestParam(required = false) String requestId,
                             @ModelAttribute("authenticatedUser") io.aligo.travel.context.AuthenticatedUser user) {
        requireId(sessionId, "sessionId");
        String tenant = WebIdentitySupport.tenantId(tenantId, user);
        if (query == null || query.isBlank()) {
            throw badRequest("query不能为空");
        }
        requireLength(query, MAX_QUERY_LENGTH, "query");
        String idempotencyKey = requestKey(requestId);
        if (!slots.tryAcquire()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "当前聊天请求过多，请稍后重试");
        }
        return start(sessionId, user.userId(), tenant, query, idempotencyKey);
    }

    private SseEmitter start(String sessionId, String userId, String tenant, String query,
                             String idempotencyKey) {
        AtomicBoolean finished = new AtomicBoolean();
        AtomicBoolean permitReleased = new AtomicBoolean();
        AtomicReference<Future<?>> task = new AtomicReference<>();
        SseEmitter emitter = new SseEmitter(180_000L);
        Object lifecycleLock = new Object();
        Runnable release = () -> {
            if (permitReleased.compareAndSet(false, true)) {
                slots.release();
            }
        };
        Runnable stop = () -> {
            synchronized (lifecycleLock) {
                if (!finished.compareAndSet(false, true)) {
                    return;
                }
                Future<?> future = task.get();
                if (future != null) {
                    future.cancel(true);
                }
                release.run();
            }
        };
        // 完成与关闭回调不向已关闭的Emitter重复写入，避免IllegalStateException竞态。
        Runnable complete = () -> {
            synchronized (lifecycleLock) {
                if (finished.compareAndSet(false, true)) {
                    release.run();
                    try {
                        emitter.complete();
                    } catch (RuntimeException e) {
                        log.debug("sse complete after disconnect: {}", e.getMessage());
                    }
                }
            }
        };
        emitter.onError(error -> {
            log.debug("sse connection error: {}", error.getMessage());
            stop.run();
        });
        emitter.onTimeout(() -> {
            log.debug("sse timeout");
            stop.run();
        });
        emitter.onCompletion(stop);

        EventSink sink = new EventSink() {
            @Override
            public void send(String type, Object payload) {
                synchronized (lifecycleLock) {
                    if (finished.get()) {
                        throw new IllegalStateException("SSE连接已关闭");
                    }
                    try {
                        emitter.send(SseEmitter.event().name(type).data(om.writeValueAsString(payload)));
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(new IOException("SSE发送失败", e));
                    }
                }
            }

            @Override
            public void complete() {
                complete.run();
            }
        };
        try {
            Future<?> future = worker.submit(() -> {
                try {
                    if (!finished.get()) {
                        orchestrator.handle(new ChatRequest(sessionId, userId, tenant, query,
                                idempotencyKey), sink);
                    }
                } catch (RuntimeException e) {
                    log.error("chat worker failed", e);
                } finally {
                    synchronized (lifecycleLock) {
                        finished.set(true);
                        release.run();
                    }
                }
            });
            task.set(future);
            if (finished.get()) {
                future.cancel(true);
            }
        } catch (RejectedExecutionException e) {
            stop.run();
            throw e;
        } catch (RuntimeException e) {
            stop.run();
            throw e;
        }
        return emitter;
    }

    private static org.springframework.web.server.ResponseStatusException badRequest(String message) {
        return new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, message);
    }

    /** 客户端为同一次业务操作复用该键；缺失时退回单次请求键，兼容旧调用方。 */
    private static String requestKey(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return java.util.UUID.randomUUID().toString();
        }
        requireId(requestId, "requestId");
        if (requestId.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
            throw badRequest("requestId必须为可见ASCII字符");
        }
        return requestId;
    }

    private static void requireLength(String value, long max, String field) {
        if (value != null && value.length() > max) {
            throw badRequest(field + "长度不能超过" + max);
        }
    }

    private static void requireId(String value, String field) {
        requireLength(value, MAX_ID_LENGTH, field);
        if (value != null && (value.contains("/") || value.contains("\\") || value.contains("?"))) {
            throw badRequest(field + "包含非法路径字符");
        }
    }
}
