package io.github.upowerman.core.filter;

import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.exception.RpcException;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** Fallback Filter：兜底值接管、降级计数、fallback 异常语义、异步方法适配 */
public class FallbackFilterTest {

    public interface EchoService {
        String echo(String msg);
        CompletableFuture<String> echoAsync(String msg);
    }

    public static class EchoFallback implements EchoService {
        @Override public String echo(String msg) {
            return "fallback:" + msg;
        }
        @Override public CompletableFuture<String> echoAsync(String msg) {
            return CompletableFuture.completedFuture("fallback-async:" + msg);
        }
    }

    public static class ThrowingFallback implements EchoService {
        @Override public String echo(String msg) {
            throw new IllegalStateException("fallback broken");
        }
        @Override public CompletableFuture<String> echoAsync(String msg) {
            throw new IllegalStateException("fallback broken");
        }
    }

    @Before
    public void reset() {
        RpcMetrics.getInstance().reset();
    }

    private static Invocation invocation(String method, Object... args) {
        return new GenericInvocation(EchoService.class.getName(), method,
                new Class<?>[]{String.class}, args, new HashMap<String, Object>());
    }

    private static Invoker failing(final Status status) {
        return new Invoker() {
            @Override public Class<?> interfaceClass() { return EchoService.class; }
            @Override public CompletableFuture<Result> invoke(Invocation inv) {
                return CompletableFuture.completedFuture(DefaultResult.failure(status,
                        new RuntimeException("downstream boom")));
            }
        };
    }

    @Test
    public void fallbackValueReplacesFailureAndCountsDegraded() throws Exception {
        FallbackFilter filter = new FallbackFilter(new EchoFallback());
        Result r = filter.invoke(failing(Status.SERVER_ERROR), invocation("echo", "x")).get();
        assertEquals(Status.SUCCESS, r.status());
        assertEquals("fallback:x", r.value());
        assertEquals(1L, findStat(EchoService.class.getName() + "#echo").degraded());
    }

    @Test
    public void successPassesThroughWithoutFallback() throws Exception {
        FallbackFilter filter = new FallbackFilter(new EchoFallback());
        Result r = filter.invoke(new Invoker() {
            @Override public Class<?> interfaceClass() { return EchoService.class; }
            @Override public CompletableFuture<Result> invoke(Invocation inv) {
                return CompletableFuture.completedFuture(DefaultResult.success("real"));
            }
        }, invocation("echo", "x")).get();
        assertEquals("real", r.value());
    }

    @Test
    public void asyncFallbackFutureIsUnwrapped() throws Exception {   // Review Focus #3
        FallbackFilter filter = new FallbackFilter(new EchoFallback());
        Result r = filter.invoke(failing(Status.TIMEOUT), invocation("echoAsync", "x")).get();
        assertEquals(Status.SUCCESS, r.status());
        assertEquals("fallback-async:x", r.value());
    }

    @Test
    public void throwingFallbackKeepsOriginalSuppressed() throws Exception {
        FallbackFilter filter = new FallbackFilter(new ThrowingFallback());
        Result r = filter.invoke(failing(Status.SERVER_ERROR), invocation("echo", "x")).get();
        assertEquals("沿用原失败状态", Status.SERVER_ERROR, r.status());
        assertTrue(r.exception() instanceof RpcException);
        assertTrue("消息应指向 fallback 失败: " + r.exception().getMessage(),
                r.exception().getMessage() != null
                        && r.exception().getMessage().contains("fallback invocation failed"));
        assertEquals("原失败进 suppressed", 1, r.exception().getSuppressed().length);
    }

    @Test
    public void chainLevelThrowableTriggersFallback() throws Exception {
        FallbackFilter filter = new FallbackFilter(new EchoFallback());
        Invoker exploding = new Invoker() {
            @Override public Class<?> interfaceClass() { return EchoService.class; }
            @Override public CompletableFuture<Result> invoke(Invocation inv) {
                CompletableFuture<Result> f = new CompletableFuture<Result>();
                f.completeExceptionally(new RpcException("chain exploded"));
                return f;
            }
        };
        Result r = filter.invoke(exploding, invocation("echo", "x")).get();
        assertEquals(Status.SUCCESS, r.status());
        assertEquals("fallback:x", r.value());
    }

    @Test
    public void synchronousDownstreamThrowTriggersFallback() throws Exception {
        FallbackFilter filter = new FallbackFilter(new EchoFallback());
        Invoker syncExploding = new Invoker() {
            @Override public Class<?> interfaceClass() { return EchoService.class; }
            @Override public CompletableFuture<Result> invoke(Invocation inv) {
                throw new IllegalStateException("sync throw before future");
            }
        };
        Result r = filter.invoke(syncExploding, invocation("echo", "x")).get();
        assertEquals(Status.SUCCESS, r.status());
        assertEquals("fallback:x", r.value());
        assertEquals(1L, findStat(EchoService.class.getName() + "#echo").degraded());
    }

    @Test
    public void failedAsyncFallbackDoesNotCountDegraded() throws Exception {
        EchoService asyncFailingFallback = new EchoService() {
            @Override public String echo(String msg) {
                return "unused";
            }

            @Override public CompletableFuture<String> echoAsync(String msg) {
                CompletableFuture<String> failed = new CompletableFuture<String>();
                failed.completeExceptionally(new IllegalStateException("async fallback broken"));
                return failed;
            }
        };
        FallbackFilter filter = new FallbackFilter(asyncFailingFallback);
        Result r = filter.invoke(failing(Status.TIMEOUT), invocation("echoAsync", "x")).get();
        assertEquals(Status.TIMEOUT, r.status());
        assertTrue(r.exception() instanceof RpcException);
        assertTrue(r.exception().getCause() instanceof IllegalStateException);
        assertEquals(1, r.exception().getSuppressed().length);
        String key = EchoService.class.getName() + "#echoAsync";
        for (RpcMetrics.Stat s : RpcMetrics.getInstance().snapshot()) {
            if (s.key().equals(key)) {
                assertEquals("异步 fallback 失败不得计入 degraded", 0L, s.degraded());
            }
        }
    }

    private static final class PrivateEchoFallback implements EchoService {
        @Override public String echo(String msg) {
            return "private-fallback:" + msg;
        }

        @Override public CompletableFuture<String> echoAsync(String msg) {
            return CompletableFuture.completedFuture("private-async:" + msg);
        }
    }

    @Test
    public void packagePrivateFallbackImplementationWorksViaInterface() throws Exception {
        // PrivateEchoFallback 对 FallbackFilter 不可见，必须通过 next.interfaceClass()（public EchoService）解析方法
        FallbackFilter filter = new FallbackFilter(new PrivateEchoFallback());
        Result r = filter.invoke(failing(Status.SERVER_ERROR), invocation("echo", "ok")).get();
        assertEquals(Status.SUCCESS, r.status());
        assertEquals("private-fallback:ok", r.value());
    }

    @Test
    public void fallbackRunsOnDedicatedExecutorThread() throws Exception {
        final AtomicReference<String> fallbackThread = new AtomicReference<String>();
        final String completionThreadName = "test-downstream-completion-thread";
        EchoService recordingFallback = new EchoService() {
            @Override public String echo(String msg) {
                fallbackThread.set(Thread.currentThread().getName());
                return "isolated:" + msg;
            }

            @Override public CompletableFuture<String> echoAsync(String msg) {
                return CompletableFuture.completedFuture(msg);
            }
        };
        FallbackFilter filter = new FallbackFilter(recordingFallback);
        final CompletableFuture<Result> upstream = new CompletableFuture<Result>();
        Invoker asyncFailing = new Invoker() {
            @Override public Class<?> interfaceClass() { return EchoService.class; }
            @Override public CompletableFuture<Result> invoke(Invocation inv) {
                return upstream;
            }
        };
        CompletableFuture<Result> resultFuture = filter.invoke(asyncFailing, invocation("echo", "x"));
        Thread completer = new Thread(new Runnable() {
            @Override public void run() {
                upstream.complete(DefaultResult.failure(Status.TIMEOUT, new RuntimeException("timeout")));
            }
        }, completionThreadName);
        completer.start();
        completer.join();

        Result r = resultFuture.get();
        assertEquals(Status.SUCCESS, r.status());
        assertEquals("isolated:x", r.value());
        assertNotEquals("fallback 不应阻塞上游完成线程", completionThreadName, fallbackThread.get());
        assertTrue("fallback 应运行在专用线程池上，实际: " + fallbackThread.get(),
                fallbackThread.get() != null && fallbackThread.get().startsWith("small-rpc-fallback-"));
    }

    private static RpcMetrics.Stat findStat(String key) {
        for (RpcMetrics.Stat s : RpcMetrics.getInstance().snapshot()) {
            if (s.key().equals(key)) {
                return s;
            }
        }
        throw new AssertionError("missing stat " + key);
    }
}
