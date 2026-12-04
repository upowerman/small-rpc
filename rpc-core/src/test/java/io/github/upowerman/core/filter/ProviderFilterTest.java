package io.github.upowerman.core.filter;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.context.RpcContext;
import io.github.upowerman.core.governance.RateLimitRule;
import io.github.upowerman.core.governance.TokenBucketRateLimiter;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 覆盖 3.1.0 TraceFilter 上下文透传、ProviderTraceFilter、RpcMetrics 双端隔离、
 * ProviderMetricsFilter 与 ProviderRateLimitFilter 完整语义。
 */
public class ProviderFilterTest {

    @Before
    @After
    public void resetAll() {
        RpcContext.clear();
        MDC.remove(RpcConstants.ATTACH_TRACE_ID);
        RpcMetrics.consumer().reset();
        RpcMetrics.provider().reset();
    }

    private static Invocation invocation(String method, Map<String, Object> attachments) {
        return new GenericInvocation("com.test.OrderService", method,
                new Class<?>[0], new Object[0], attachments);
    }

    private static Invoker passthrough() {
        return new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                return CompletableFuture.completedFuture(DefaultResult.success("ok"));
            }
        };
    }

    // ==================== TraceFilter (Consumer) ====================

    @Test
    public void traceFilterPrecedenceAndAttachmentMergeWithSingleHopCleanup() {
        TraceFilter filter = new TraceFilter();

        // 1. invocation.attachments > RpcContext > MDC > UUID
        MDC.put(RpcConstants.ATTACH_TRACE_ID, "mdc-trace");
        RpcContext.getContext().setTraceId("ctx-trace");
        Map<String, Object> att1 = new HashMap<String, Object>();
        att1.put(RpcConstants.ATTACH_TRACE_ID, "inv-trace");
        filter.invoke(passthrough(), invocation("m", att1)).join();
        assertEquals("inv-trace", att1.get(RpcConstants.ATTACH_TRACE_ID));

        // 2. RpcContext > MDC
        Map<String, Object> att2 = new HashMap<String, Object>();
        filter.invoke(passthrough(), invocation("m", att2)).join();
        assertEquals("ctx-trace", att2.get(RpcConstants.ATTACH_TRACE_ID));

        // 3. MDC > UUID
        RpcContext.clear();
        Map<String, Object> att3 = new HashMap<String, Object>();
        filter.invoke(passthrough(), invocation("m", att3)).join();
        assertEquals("mdc-trace", att3.get(RpcConstants.ATTACH_TRACE_ID));
        assertNull("未绑定 RpcContext 时不应污染 ThreadLocal", RpcContext.peek());

        // 4. Fallback to new UUID
        MDC.remove(RpcConstants.ATTACH_TRACE_ID);
        Map<String, Object> att4 = new HashMap<String, Object>();
        filter.invoke(passthrough(), invocation("m", att4)).join();
        assertNotNull(att4.get(RpcConstants.ATTACH_TRACE_ID));
        assertTrue(String.valueOf(att4.get(RpcConstants.ATTACH_TRACE_ID)).length() > 0);
    }

    @Test
    public void traceFilterMergesBusinessAttachmentsWithoutOverwritingReservedOrExistingKeys() {
        TraceFilter filter = new TraceFilter();
        RpcContext.getContext()
                .setTraceId("multi-hop-trace")
                .setAttachment("tenant", "t1")
                .setAttachment("existing", "from-ctx")
                .setAttachment(RpcConstants.ATTACH_ADDRESS, "evil-addr")
                .setAttachment(RpcConstants.ATTACH_TIMEOUT, 99999L)
                .setAttachment(RpcConstants.ATTACH_TRACE_ID, "evil-trace");

        Map<String, Object> firstAtt = new HashMap<String, Object>();
        firstAtt.put("existing", "from-inv");
        filter.invoke(passthrough(), invocation("m", firstAtt)).join();

        assertEquals("multi-hop-trace", firstAtt.get(RpcConstants.ATTACH_TRACE_ID));
        assertEquals("t1", firstAtt.get("tenant"));
        assertEquals("from-inv", firstAtt.get("existing"));
        assertNull(firstAtt.get(RpcConstants.ATTACH_ADDRESS));
        assertNull(firstAtt.get(RpcConstants.ATTACH_TIMEOUT));

        // 单次调用后 attachments 已清理，但 traceId 保留供同线程下一跳继承
        assertTrue(RpcContext.getContext().getAttachments().isEmpty());
        assertEquals("multi-hop-trace", RpcContext.getContext().getTraceId());

        Map<String, Object> secondAtt = new HashMap<String, Object>();
        filter.invoke(passthrough(), invocation("m", secondAtt)).join();
        assertEquals("multi-hop-trace", secondAtt.get(RpcConstants.ATTACH_TRACE_ID));
        assertNull("上一跳临时附件不得泄漏到下一跳", secondAtt.get("tenant"));
    }

    // ==================== ProviderTraceFilter ====================

    @Test
    public void providerTraceFilterBindsContextMdcDeadlineAndCleansUp() {
        ProviderTraceFilter filter = new ProviderTraceFilter();
        Map<String, Object> att = new HashMap<String, Object>();
        att.put(RpcConstants.ATTACH_TRACE_ID, "srv-trace-1");
        att.put(RpcConstants.ATTACH_TIMEOUT, 2000L);
        att.put(RpcConstants.ATTACH_ADDRESS, "127.0.0.1:8080");
        att.put("tenant", "acme");

        final AtomicReference<String> insideTrace = new AtomicReference<String>();
        final AtomicReference<String> insideMdc = new AtomicReference<String>();
        final AtomicReference<Object> insideTenant = new AtomicReference<Object>();
        final AtomicReference<Object> insideAddr = new AtomicReference<Object>();
        final AtomicLong insideRemaining = new AtomicLong(-99L);

        Invoker probe = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                RpcContext ctx = RpcContext.getContext();
                insideTrace.set(ctx.getTraceId());
                insideMdc.set(MDC.get(RpcConstants.ATTACH_TRACE_ID));
                insideTenant.set(ctx.getAttachment("tenant"));
                insideAddr.set(ctx.getAttachment(RpcConstants.ATTACH_ADDRESS));
                insideRemaining.set(ctx.getRemainingTimeoutMillis());
                return CompletableFuture.completedFuture(DefaultResult.success("ok"));
            }
        };

        Result result = filter.invoke(probe, invocation("create", att)).join();
        assertEquals(Status.SUCCESS, result.status());
        assertEquals("srv-trace-1", insideTrace.get());
        assertEquals("srv-trace-1", insideMdc.get());
        assertEquals("acme", insideTenant.get());
        assertNull("系统保留键不应写入 RpcContext attachments", insideAddr.get());
        assertTrue("deadline 剩余毫秒应落在 (0, 2000]: " + insideRemaining.get(),
                insideRemaining.get() > 0L && insideRemaining.get() <= 2000L);

        // 调用结束后彻底清理 ThreadLocal 与 MDC
        assertNull(RpcContext.peek());
        assertNull(RpcContext.snapshot());
        assertNull(MDC.get(RpcConstants.ATTACH_TRACE_ID));
    }

    @Test
    public void providerTraceFilterRestoresPreviousContextAndMdcEvenOnSyncException() {
        ProviderTraceFilter filter = new ProviderTraceFilter();
        RpcContext.getContext().setTraceId("outer-trace").setAttachment("outerKey", "outerVal");
        MDC.put(RpcConstants.ATTACH_TRACE_ID, "outer-mdc");

        Map<String, Object> att = new HashMap<String, Object>();
        att.put(RpcConstants.ATTACH_TRACE_ID, "inner-trace");
        att.put("innerKey", "innerVal");

        Invoker exploding = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                assertEquals("inner-trace", RpcContext.getContext().getTraceId());
                assertEquals("inner-trace", MDC.get(RpcConstants.ATTACH_TRACE_ID));
                assertNull("外层附件不应泄露到内层入站调用", RpcContext.getContext().getAttachment("outerKey"));
                assertEquals("innerVal", RpcContext.getContext().getAttachment("innerKey"));
                assertEquals(-1L, RpcContext.getContext().getRemainingTimeoutMillis());
                throw new IllegalStateException("provider sync boom");
            }
        };

        try {
            filter.invoke(exploding, invocation("create", att));
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertEquals("provider sync boom", expected.getMessage());
        }

        // 异常路径也必须完整恢复原上下文与 MDC
        assertEquals("outer-trace", RpcContext.getContext().getTraceId());
        assertEquals("outerVal", RpcContext.getContext().getAttachment("outerKey"));
        assertNull(RpcContext.getContext().getAttachment("innerKey"));
        assertEquals("outer-mdc", MDC.get(RpcConstants.ATTACH_TRACE_ID));
    }

    // ==================== RpcMetrics & ProviderMetricsFilter ====================

    @Test
    public void rpcMetricsConsumerAndProviderAreIsolated() {
        assertSame(RpcMetrics.getInstance(), RpcMetrics.consumer());
        assertNotSame(RpcMetrics.consumer(), RpcMetrics.provider());

        RpcMetrics.consumer().record("svc#c", true, 10L);
        RpcMetrics.provider().record("svc#p", false, 20L);

        assertEquals(1, RpcMetrics.consumer().snapshot().size());
        assertEquals("svc#c", RpcMetrics.consumer().snapshot().get(0).key());
        assertEquals(1, RpcMetrics.provider().snapshot().size());
        assertEquals("svc#p", RpcMetrics.provider().snapshot().get(0).key());
    }

    @Test
    public void providerMetricsFilterRecordsSuccessFailureAsyncExceptionAndSyncThrow() {
        ProviderMetricsFilter filter = new ProviderMetricsFilter();

        // 1. success
        filter.invoke(passthrough(), invocation("pay", new HashMap<String, Object>())).join();

        // 2. status failure
        Invoker statusFail = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                return CompletableFuture.completedFuture(
                        DefaultResult.failure(Status.SERVER_ERROR, new RuntimeException("err")));
            }
        };
        filter.invoke(statusFail, invocation("pay", new HashMap<String, Object>())).join();

        // 3. exceptional future
        Invoker asyncEx = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                CompletableFuture<Result> f = new CompletableFuture<Result>();
                f.completeExceptionally(new RuntimeException("async boom"));
                return f;
            }
        };
        try {
            filter.invoke(asyncEx, invocation("pay", new HashMap<String, Object>())).join();
            fail("expected exception");
        } catch (RuntimeException expected) {
            // ok
        }

        // 4. synchronous throw
        Invoker syncEx = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                throw new IllegalArgumentException("sync boom");
            }
        };
        try {
            filter.invoke(syncEx, invocation("pay", new HashMap<String, Object>()));
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertEquals("sync boom", expected.getMessage());
        }

        assertTrue("不应污染消费端指标", RpcMetrics.consumer().snapshot().isEmpty());
        List<RpcMetrics.Stat> stats = RpcMetrics.provider().snapshot();
        assertEquals(1, stats.size());
        RpcMetrics.Stat stat = stats.get(0);
        assertEquals("com.test.OrderService#pay", stat.key());
        assertEquals(4L, stat.total());
        assertEquals(1L, stat.success());
        assertEquals(3L, stat.failure());
    }

    // ==================== ProviderRateLimitFilter ====================

    @Test(expected = IllegalArgumentException.class)
    public void providerRateLimitFilterRejectsNegativeMaxConcurrent() {
        new ProviderRateLimitFilter(null, null, -1);
    }

    @Test
    public void providerRateLimitFilterRateRejectionUsesServerErrorAndProviderMetrics() {
        final AtomicLong now = new AtomicLong(0L);
        ProviderRateLimitFilter filter = new ProviderRateLimitFilter(
                new TokenBucketRateLimiter(new LongSupplier() {
                    @Override
                    public long getAsLong() {
                        return now.get();
                    }
                }), new RateLimitRule(1), 0);

        assertEquals(Status.SUCCESS,
                filter.invoke(passthrough(), invocation("submit", new HashMap<String, Object>())).join().status());

        Result rejected = filter.invoke(passthrough(), invocation("submit", new HashMap<String, Object>())).join();
        assertEquals(Status.SERVER_ERROR, rejected.status());
        assertNotNull(rejected.exception());
        assertTrue("异常消息应包含 provider rate limited for <resource>: " + rejected.exception().getMessage(),
                rejected.exception().getMessage().contains("provider rate limited for com.test.OrderService#submit"));

        assertTrue(RpcMetrics.consumer().snapshot().isEmpty());
        List<RpcMetrics.Stat> stats = RpcMetrics.provider().snapshot();
        assertEquals(1, stats.size());
        assertEquals(Long.valueOf(1L), stats.get(0).rejections().get("rate-limit"));
    }

    @Test
    public void providerRateLimitFilterConcurrentRejectionAndPermitRelease() throws Exception {
        ProviderRateLimitFilter filter = new ProviderRateLimitFilter(null, null, 1);
        final CountDownLatch inFlight = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CompletableFuture<Result> pending = new CompletableFuture<Result>();

        Invoker slow = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                inFlight.countDown();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            release.await();
                            pending.complete(DefaultResult.success("ok"));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            pending.completeExceptionally(e);
                        }
                    }
                }).start();
                return pending;
            }
        };

        CompletableFuture<Result> first = filter.invoke(slow, invocation("run", new HashMap<String, Object>()));
        assertTrue(inFlight.await(2, TimeUnit.SECONDS));

        Result rejected = filter.invoke(passthrough(), invocation("run", new HashMap<String, Object>())).join();
        assertEquals(Status.SERVER_ERROR, rejected.status());
        assertTrue(rejected.exception().getMessage()
                .contains("provider concurrent limit reached for com.test.OrderService#run"));

        List<RpcMetrics.Stat> stats = RpcMetrics.provider().snapshot();
        assertEquals(1, stats.size());
        assertEquals(Long.valueOf(1L), stats.get(0).rejections().get("concurrent-limit"));

        release.countDown();
        assertEquals(Status.SUCCESS, first.get(2, TimeUnit.SECONDS).status());

        // 许可释放后可再次通过
        assertEquals(Status.SUCCESS,
                filter.invoke(passthrough(), invocation("run", new HashMap<String, Object>())).join().status());

        // 下游同步抛异常也必须释放信号量许可，不泄漏
        Invoker exploding = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation inv) {
                throw new IllegalStateException("sync throw");
            }
        };
        try {
            filter.invoke(exploding, invocation("run", new HashMap<String, Object>()));
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // ok
        }
        assertEquals("同步异常释放许可后应可再次通过", Status.SUCCESS,
                filter.invoke(passthrough(), invocation("run", new HashMap<String, Object>())).join().status());
    }
}
