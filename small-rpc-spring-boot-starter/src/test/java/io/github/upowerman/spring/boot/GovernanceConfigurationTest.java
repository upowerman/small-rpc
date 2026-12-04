package io.github.upowerman.spring.boot;

import io.github.upowerman.annotation.RpcReference;
import io.github.upowerman.annotation.RpcService;
import io.github.upowerman.exception.RpcException;
import org.junit.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 治理配置绑定：默认关闭、嵌套绑定、非法值经 Rule 构造器大声失败 */
public class GovernanceConfigurationTest {

    private Rpc2Properties bind(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        Iterable<ConfigurationPropertySource> sources = ConfigurationPropertySources.get(env);
        Rpc2Properties target = new Rpc2Properties();
        new Binder(sources).bind("small-rpc", Bindable.ofInstance(target));
        return target;
    }

    @Test
    public void defaultsAreAllOff() {
        Rpc2Properties p = new Rpc2Properties();
        assertFalse(p.getConsumer().getGovernance().getCircuitBreaker().isEnabled());
        assertFalse(p.getConsumer().getGovernance().getRateLimit().isEnabled());
        assertEquals(0, p.getConsumer().getGovernance().getRateLimit().getQps());
        assertEquals(0, p.getConsumer().getGovernance().getRateLimit().getMaxConcurrent());
        assertEquals(0, p.getConsumer().getMaxInFlight());
    }

    @Test
    public void nestedBindingWorks() {
        Map<String, Object> props = new HashMap<String, Object>();
        props.put("small-rpc.consumer.governance.circuit-breaker.enabled", "true");
        props.put("small-rpc.consumer.governance.circuit-breaker.min-calls", "5");
        props.put("small-rpc.consumer.governance.circuit-breaker.open-ms", "5000");
        props.put("small-rpc.consumer.governance.rate-limit.qps", "100");
        props.put("small-rpc.consumer.governance.rate-limit.max-concurrent", "8");
        props.put("small-rpc.consumer.max-in-flight", "500");
        Rpc2Properties p = bind(props);
        assertTrue(p.getConsumer().getGovernance().getCircuitBreaker().isEnabled());
        assertEquals(5, p.getConsumer().getGovernance().getCircuitBreaker().getMinCalls());
        assertEquals(5000, p.getConsumer().getGovernance().getCircuitBreaker().getOpenMs());
        assertEquals(100, p.getConsumer().getGovernance().getRateLimit().getQps());
        assertEquals(8, p.getConsumer().getGovernance().getRateLimit().getMaxConcurrent());
        assertEquals(500, p.getConsumer().getMaxInFlight());
    }

    @Test
    public void invalidRuleValuesFailLoudlyAtAssembly() {
        Rpc2Properties.Governance.CircuitBreaker cb =
                new Rpc2Properties.Governance.CircuitBreaker();
        cb.setEnabled(true);
        cb.setOpenMs(0);                                   // 非法
        try {
            new io.github.upowerman.core.governance.CircuitBreakerRule(
                    cb.getErrorRateThreshold(), cb.getSlowCallRateThreshold(), cb.getSlowRtMs(),
                    cb.getMinCalls(), cb.getWindowMs(), cb.getOpenMs(), cb.getHalfOpenProbes());
            fail("open-ms=0 应大声失败");
        } catch (IllegalArgumentException expected) {
            // 装配期失败即启动失败——预期
        }
    }

    public interface AsyncEchoService {
        CompletableFuture<String> echoAsync(String msg);
    }

    @RpcService
    public static class BlockingAsyncEchoService implements AsyncEchoService {
        final BlockingQueue<String> arrived = new LinkedBlockingQueue<String>();
        final CompletableFuture<Void> releaseGate = new CompletableFuture<Void>();

        @Override
        public CompletableFuture<String> echoAsync(String msg) {
            arrived.offer(msg);
            return releaseGate.thenApply(ignored -> "echo:" + msg);
        }
    }

    public static class AsyncEchoHolder {
        @RpcReference(timeout = 5000, retries = 0)
        private AsyncEchoService service;

        public AsyncEchoService get() {
            return service;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class RateLimitGateApp {
        @Bean
        public BlockingAsyncEchoService blockingAsyncEchoService() {
            return new BlockingAsyncEchoService();
        }

        @Bean
        public AsyncEchoHolder asyncEchoHolder() {
            return new AsyncEchoHolder();
        }
    }

    @Test
    public void disabledRateLimitIgnoresMaxConcurrent() throws Exception {
        int portOff = freePort();
        ConfigurableApplicationContext disabledCtx = new SpringApplicationBuilder(RateLimitGateApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.provider.rpc2-port=" + portOff,
                        "small-rpc.provider.address=127.0.0.1:" + portOff,
                        "small-rpc.registry.type=local",
                        "small-rpc.consumer.governance.rate-limit.enabled=false",
                        "small-rpc.consumer.governance.rate-limit.qps=1",
                        "small-rpc.consumer.governance.rate-limit.max-concurrent=1")
                .run();
        try {
            BlockingAsyncEchoService server = disabledCtx.getBean(BlockingAsyncEchoService.class);
            AsyncEchoService client = disabledCtx.getBean(AsyncEchoHolder.class).get();

            CompletableFuture<String> first = client.echoAsync("one");
            assertEquals("one", server.arrived.poll(3, TimeUnit.SECONDS));

            CompletableFuture<String> second = client.echoAsync("two");
            assertEquals("enabled=false 时第 2 个并发调用不得被 max-concurrent 拦截",
                    "two", server.arrived.poll(3, TimeUnit.SECONDS));
            assertFalse(first.isDone());
            assertFalse(second.isDone());

            server.releaseGate.complete(null);
            assertEquals("echo:one", first.get(3, TimeUnit.SECONDS));
            assertEquals("echo:two", second.get(3, TimeUnit.SECONDS));
        } finally {
            disabledCtx.getBean(BlockingAsyncEchoService.class).releaseGate.complete(null);
            disabledCtx.close();
        }

        int portOn = freePort();
        ConfigurableApplicationContext enabledCtx = new SpringApplicationBuilder(RateLimitGateApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.provider.rpc2-port=" + portOn,
                        "small-rpc.provider.address=127.0.0.1:" + portOn,
                        "small-rpc.registry.type=local",
                        "small-rpc.consumer.governance.rate-limit.enabled=true",
                        "small-rpc.consumer.governance.rate-limit.qps=0",
                        "small-rpc.consumer.governance.rate-limit.max-concurrent=1")
                .run();
        try {
            BlockingAsyncEchoService server = enabledCtx.getBean(BlockingAsyncEchoService.class);
            AsyncEchoService client = enabledCtx.getBean(AsyncEchoHolder.class).get();

            CompletableFuture<String> first = client.echoAsync("one");
            assertEquals("one", server.arrived.poll(3, TimeUnit.SECONDS));

            CompletableFuture<String> second = client.echoAsync("two");
            assertTrue("enabled=true 时超并发上限应立即本地拒绝", second.isDone());
            try {
                second.get(1, TimeUnit.SECONDS);
                fail("expected concurrent limit RpcException");
            } catch (ExecutionException e) {
                assertTrue(e.getCause() instanceof RpcException);
                assertTrue("消息应指向并发限流: " + e.getCause().getMessage(),
                        e.getCause().getMessage().contains("concurrent limit"));
            }

            server.releaseGate.complete(null);
            assertEquals("echo:one", first.get(3, TimeUnit.SECONDS));
        } finally {
            enabledCtx.getBean(BlockingAsyncEchoService.class).releaseGate.complete(null);
            enabledCtx.close();
        }
    }

    @Test
    public void negativeGovernanceLimitsFailLoudly() {
        Rpc2ConsumerAutoConfiguration autoConfig = new Rpc2ConsumerAutoConfiguration();

        Rpc2Properties badMaxInFlight = new Rpc2Properties();
        badMaxInFlight.getConsumer().setMaxInFlight(-1);
        try {
            autoConfig.nettyTransport(badMaxInFlight);
            fail("max-in-flight=-1 应大声失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("max-in-flight"));
        }

        Rpc2Properties badQps = new Rpc2Properties();
        badQps.getConsumer().getGovernance().getRateLimit().setEnabled(true);
        badQps.getConsumer().getGovernance().getRateLimit().setQps(-1);
        try {
            autoConfig.referenceBeanPostProcessor(null, null, badQps, null);
            fail("qps=-1 应大声失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("qps"));
        }

        Rpc2Properties badMaxConcurrent = new Rpc2Properties();
        badMaxConcurrent.getConsumer().getGovernance().getRateLimit().setEnabled(true);
        badMaxConcurrent.getConsumer().getGovernance().getRateLimit().setMaxConcurrent(-1);
        try {
            autoConfig.referenceBeanPostProcessor(null, null, badMaxConcurrent, null);
            fail("max-concurrent=-1 应大声失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("max-concurrent"));
        }
    }

    private static int freePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
    }
}
