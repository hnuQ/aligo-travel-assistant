package io.aligo.travel.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.aligo.travel.agent.OrchestratorService;
import io.aligo.travel.context.AuthenticatedUser;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** SSE断开取消后台任务，完成和重复回调不能重复释放并发名额。 */
class ChatControllerLifecycleTest {

    private ChatController controller;

    @AfterEach
    void stopWorker() throws Exception {
        if (controller != null) {
            worker().shutdownNow();
        }
    }

    @Test
    void disconnectCancelsWorkerAndReleasesPermitOnlyOnce() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        OrchestratorService orchestrator = mock(OrchestratorService.class);
        doAnswer(invocation -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
                return null;
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            } finally {
                exited.countDown();
            }
        }).when(orchestrator).handle(any(), any());
        controller = new ChatController(orchestrator);

        SseEmitter emitter = controller.stream("session-1", "tenant-demo", "杭州天气怎么样", "request-1",
                new AuthenticatedUser("demo-user"));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertEquals(31, slots().availablePermits());

        ((Runnable) callback(emitter, "completionCallback")).run();
        ((Runnable) callback(emitter, "completionCallback")).run();
        ((java.util.function.Consumer<Throwable>) callback(emitter, "errorCallback"))
                .accept(new IllegalStateException("closed"));
        ((Runnable) callback(emitter, "timeoutCallback")).run();
        assertTrue(exited.await(2, TimeUnit.SECONDS));
        assertTrue(interrupted.get());
        assertEquals(32, slots().availablePermits());
        verify(orchestrator, times(1)).handle(any(), any());
    }

    @Test
    void normalCompletionAndWorkerExitReleaseOnePermit() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        OrchestratorService orchestrator = mock(OrchestratorService.class);
        doAnswer(invocation -> {
            OrchestratorService.EventSink sink = invocation.getArgument(1);
            sink.send("done", java.util.Map.of("traceId", "trace-1"));
            sink.complete();
            started.countDown();
            return null;
        }).when(orchestrator).handle(any(), any());
        controller = new ChatController(orchestrator);

        controller.stream("session-1", "tenant-demo", "杭州天气怎么样", "request-1",
                new AuthenticatedUser("demo-user"));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (slots().availablePermits() != 32 && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertEquals(32, slots().availablePermits());
    }

    @Test
    void invalidRequestDoesNotConsumePermit() throws Exception {
        OrchestratorService orchestrator = mock(OrchestratorService.class);
        controller = new ChatController(orchestrator);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.stream("session-1", "tenant-demo", "", "request-1",
                        new AuthenticatedUser("demo-user")));
        assertEquals(32, slots().availablePermits());
    }

    private static Object callback(SseEmitter emitter, String name) throws Exception {
        Field field = org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.class
                .getDeclaredField(name);
        field.setAccessible(true);
        return field.get(emitter);
    }

    private Semaphore slots() throws Exception {
        Field field = ChatController.class.getDeclaredField("slots");
        field.setAccessible(true);
        return (Semaphore) field.get(controller);
    }

    private ExecutorService worker() throws Exception {
        Field field = ChatController.class.getDeclaredField("worker");
        field.setAccessible(true);
        return (ExecutorService) field.get(controller);
    }
}
