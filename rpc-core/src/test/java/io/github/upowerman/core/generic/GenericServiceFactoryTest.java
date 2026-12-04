package io.github.upowerman.core.generic;

import io.github.upowerman.core.directory.ServiceInstance;
import io.github.upowerman.core.governance.CircuitBreakerRule;
import io.github.upowerman.core.governance.RateLimitRule;
import io.github.upowerman.core.provider.ReflectiveInvoker;
import io.github.upowerman.core.registry.Registry;
import io.github.upowerman.core.registry.ServiceListener;
import io.github.upowerman.core.transport.InMemoryTransport;
import io.github.upowerman.exception.RpcException;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** C7：泛化调用——不构建接口代理，直接按服务名+方法名+类型名经完整消费端链路调用。 */
public class GenericServiceFactoryTest {

    public interface CalcService {
        int add(int a, int b);

        String join(String prefix, long suffix);
    }

    public static class CalcServiceImpl implements CalcService {
        @Override
        public int add(int a, int b) {
            return a + b;
        }

        @Override
        public String join(String prefix, long suffix) {
            return prefix + "-" + suffix;
        }
    }

    private static Registry stubRegistry(String... addrs) {
        final List<ServiceInstance> instances = new ArrayList<ServiceInstance>();
        for (String addr : addrs) {
            instances.add(new ServiceInstance(addr));
        }
        return new Registry() {
            @Override
            public void init(Map<String, String> param) {
            }

            @Override
            public void destroy() {
            }

            @Override
            public void register(String service, ServiceInstance instance) {
            }

            @Override
            public void unregister(String service, ServiceInstance instance) {
            }

            @Override
            public void subscribe(String service, ServiceListener listener) {
                listener.onChange(new ArrayList<ServiceInstance>(instances));
            }

            @Override
            public void unsubscribe(String service, ServiceListener listener) {
            }
        };
    }

    private static InMemoryTransport provider() {
        InMemoryTransport transport = new InMemoryTransport();
        transport.register("127.0.0.1:7080",
                new ReflectiveInvoker(CalcService.class, new CalcServiceImpl()));
        return transport;
    }

    @Test
    public void invokeWithoutInterfaceProxyThroughFullChain() {
        GenericService generic = GenericServiceFactory.create(provider(), stubRegistry("127.0.0.1:7080"));
        Object result = generic.$invoke(CalcService.class.getName(), "add",
                new String[]{"int", "int"}, new Object[]{1, 2});
        assertEquals(3, result);
    }

    @Test
    public void asyncInvokeCompletesWithBusinessValue() throws Exception {
        GenericService generic = GenericServiceFactory.create(provider(), stubRegistry("127.0.0.1:7080"));
        CompletableFuture<Object> future = generic.$invokeAsync(CalcService.class.getName(), "join",
                new String[]{"java.lang.String", "long"}, new Object[]{"id", 42L});
        assertEquals("id-42", future.get(3, TimeUnit.SECONDS));
    }

    @Test
    public void missingMethodSurfacesAsRpcException() {
        GenericService generic = GenericServiceFactory.create(provider(), stubRegistry("127.0.0.1:7080"));
        try {
            generic.$invoke(CalcService.class.getName(), "nope",
                    new String[0], new Object[0]);
            fail("expected RpcException");
        } catch (RpcException expected) {
            // ok
        }
    }

    @Test
    public void unknownTypeNameFailsLoudlyWithMethodNameContext() {
        try {
            DefaultGenericService.resolveParameterTypes("com.test.Svc", "m",
                    new String[]{"no.such.Type"});
            fail("expected RpcException");
        } catch (RpcException expected) {
            assertTrue("报错应含类型名与方法上下文: " + expected.getMessage(),
                    expected.getMessage().contains("no.such.Type")
                            && expected.getMessage().contains("com.test.Svc#m"));
        }
    }

    @Test
    public void primitiveAndArrayTypeNamesResolve() {
        Class<?>[] types = DefaultGenericService.resolveParameterTypes("s", "m",
                new String[]{"int", "long[]", "java.lang.String"});
        assertEquals(int.class, types[0]);
        assertEquals(long[].class, types[1]);
        assertEquals(String.class, types[2]);
    }

    public interface GovernanceProbeService {
        String ping();
    }

    public static class FlakyProbeService implements GovernanceProbeService {
        volatile boolean broken;

        @Override
        public String ping() {
            if (broken) {
                throw new IllegalStateException("provider down");
            }
            return "pong";
        }
    }

    @Test
    public void genericServiceAppliesRateLimitAndCircuitBreaker() {
        FlakyProbeService probe = new FlakyProbeService();
        InMemoryTransport transport = new InMemoryTransport();
        transport.register("127.0.0.1:7080",
                new ReflectiveInvoker(GovernanceProbeService.class, probe));

        // 1. 限流（qps=1，不带熔断）：首调成功，立即二调触发 RATE_LIMITED
        GenericService rateLimitedGeneric = GenericServiceFactory.create(
                transport, stubRegistry("127.0.0.1:7080"), "", 0, 1000L,
                null, new RateLimitRule(1), 0);
        assertEquals("pong", rateLimitedGeneric.$invoke(
                GovernanceProbeService.class.getName(), "ping", new String[0], new Object[0]));
        try {
            rateLimitedGeneric.$invoke(
                    GovernanceProbeService.class.getName(), "ping", new String[0], new Object[0]);
            fail("expected rate limited RpcException");
        } catch (RpcException expected) {
            assertTrue("消息应指向限流: " + expected.getMessage(),
                    expected.getMessage() != null && expected.getMessage().contains("rate limited"));
        }

        // 2. 熔断（minCalls=2，独立测试服务名避免与上面限流测试复用同一个 SPI 资源键）：
        FlakyProbeService cbProbe = new FlakyProbeService();
        cbProbe.broken = true;
        String cbServiceName = GovernanceProbeService.class.getName() + ".CbTarget";
        transport.register("127.0.0.1:7080",
                new ReflectiveInvoker(GovernanceProbeService.class, cbProbe));
        CircuitBreakerRule cbRule = new CircuitBreakerRule(0.5, 0, 0, 2, 10_000, 60_000, 1);
        GenericService cbGeneric = GenericServiceFactory.create(
                transport, stubRegistry("127.0.0.1:7080"), "", 0, 1000L,
                cbRule, null, 0);

        for (int i = 0; i < 2; i++) {
            try {
                cbGeneric.$invoke(cbServiceName, "ping", new String[0], new Object[0]);
                fail("broken provider should fail");
            } catch (RpcException expected) {
                // 两次底层失败后跳闸 OPEN
            }
        }
        cbProbe.broken = false;
        try {
            cbGeneric.$invoke(cbServiceName, "ping", new String[0], new Object[0]);
            fail("expected circuit open RpcException");
        } catch (RpcException expected) {
            assertTrue("消息应指向熔断打开: " + expected.getMessage(),
                    expected.getMessage() != null && expected.getMessage().contains("circuit open"));
        }
    }
}
