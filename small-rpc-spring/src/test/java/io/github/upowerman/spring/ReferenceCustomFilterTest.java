package io.github.upowerman.spring;

import io.github.upowerman.annotation.RpcReference;
import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.directory.ServiceInstance;
import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.provider.ReflectiveInvoker;
import io.github.upowerman.core.registry.Registry;
import io.github.upowerman.core.registry.ServiceListener;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.core.transport.InMemoryTransport;
import io.github.upowerman.exception.RpcException;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 3.1.0 消费端自定义 Filter 链序回归测试：
 * 验证链序严格为 TraceFilter → MetricsFilter → [customConsumerFilters] → [FallbackFilter] → RateLimit → CircuitBreaker → Failover。
 */
public class ReferenceCustomFilterTest {

    public interface GreetService {
        String greet(String name);
    }

    public static class FailingGreetService implements GreetService {
        @Override
        public String greet(String name) {
            throw new IllegalStateException("downstream failure");
        }
    }

    public static class GreetFallback implements GreetService {
        @Override
        public String greet(String name) {
            return "fallback:" + name;
        }
    }

    public static class HolderWithFallback {
        @RpcReference(retries = 0, fallback = GreetFallback.class)
        public GreetService greetService;
    }

    @Before
    public void resetMetrics() {
        RpcMetrics.consumer().reset();
    }

    @Test
    public void customConsumerFiltersSitAfterMetricsAndBeforeFallback() throws Exception {
        InMemoryTransport transport = new InMemoryTransport();
        transport.register("127.0.0.1:7080",
                new ReflectiveInvoker(GreetService.class, new FailingGreetService()));

        final List<String> traceEvents = Collections.synchronizedList(new ArrayList<String>());
        final AtomicReference<Object> seenTraceId = new AtomicReference<Object>();
        final AtomicReference<Status> seenResultStatus = new AtomicReference<Status>();
        final AtomicReference<Object> seenResultValue = new AtomicReference<Object>();

        Filter outerCustom = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                traceEvents.add("outer:before");
                seenTraceId.set(invocation.attachments().get(RpcConstants.ATTACH_TRACE_ID));
                // 位于 MetricsFilter 内部：进入自定义 Filter 时本次调用尚未计入 consumer 指标
                assertEquals(0L, consumerTotalFor(GreetService.class.getName() + "#greet"));
                return next.invoke(invocation).whenComplete((res, err) -> {
                    if (res != null) {
                        seenResultStatus.set(res.status());
                        seenResultValue.set(res.value());
                    }
                    traceEvents.add("outer:after");
                });
            }
        };

        Filter innerCustom = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                traceEvents.add("inner:before");
                return next.invoke(invocation).whenComplete((res, err) -> traceEvents.add("inner:after"));
            }
        };

        HolderWithFallback holder = new HolderWithFallback();
        ReferenceBeanPostProcessor processor = new ReferenceBeanPostProcessor(
                transport, stubRegistry(), "", 2000, 0,
                null, null, 0, null,
                Arrays.asList(outerCustom, innerCustom));
        processor.injectReferences(holder);

        String reply = holder.greetService.greet("alice");
        assertEquals("fallback:alice", reply);

        // 1. 位于 TraceFilter 之后：traceId 已就绪
        assertNotNull("TraceFilter 必须在自定义消费端 Filter 之前注入 traceId", seenTraceId.get());
        // 2. 位于 FallbackFilter 之前：下游失败已被内层 FallbackFilter 接管，自定义 Filter 观察到的是降级后的 SUCCESS
        assertEquals(Status.SUCCESS, seenResultStatus.get());
        assertEquals("fallback:alice", seenResultValue.get());
        // 3. 多个自定义 Filter 按列表顺序外→内进入、内→外退出
        assertEquals(Arrays.asList("outer:before", "inner:before", "inner:after", "outer:after"),
                traceEvents);
        // 4. 位于 MetricsFilter 之后：调用返回后 MetricsFilter 记录了本次调用
        assertEquals(1L, consumerTotalFor(GreetService.class.getName() + "#greet"));
    }

    @Test
    public void customFilterShortCircuitBypassesInnerFallback() throws Exception {
        InMemoryTransport transport = new InMemoryTransport();
        transport.register("127.0.0.1:7080",
                new ReflectiveInvoker(GreetService.class, new FailingGreetService()));

        Filter rejectingCustom = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                return CompletableFuture.completedFuture(
                        DefaultResult.failure(Status.SERVER_ERROR, new RpcException("blocked-by-custom")));
            }
        };

        HolderWithFallback holder = new HolderWithFallback();
        ReferenceBeanPostProcessor processor = new ReferenceBeanPostProcessor(
                transport, stubRegistry(), "", 2000, 0,
                null, null, 0, null,
                Collections.singletonList(rejectingCustom));
        processor.injectReferences(holder);

        try {
            holder.greetService.greet("bob");
            fail("自定义 Filter 在 FallbackFilter 外层，短路失败不应被内层 Fallback 吞掉");
        } catch (RpcException expected) {
            assertTrue(expected.getMessage().contains("blocked-by-custom"));
        }
    }

    private static long consumerTotalFor(String key) {
        for (RpcMetrics.Stat stat : RpcMetrics.consumer().snapshot()) {
            if (key.equals(stat.key())) {
                return stat.total();
            }
        }
        return 0L;
    }

    private static Registry stubRegistry() {
        final List<ServiceInstance> instances = new ArrayList<ServiceInstance>();
        instances.add(new ServiceInstance("127.0.0.1:7080"));
        return new Registry() {
            @Override public void init(Map<String, String> param) { }
            @Override public void destroy() { }
            @Override public void register(String service, ServiceInstance instance) { }
            @Override public void unregister(String service, ServiceInstance instance) { }
            @Override public void subscribe(String service, ServiceListener listener) {
                listener.onChange(new ArrayList<ServiceInstance>(instances));
            }
            @Override public void unsubscribe(String service, ServiceListener listener) { }
        };
    }
}
