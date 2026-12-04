package io.github.upowerman.spring.boot;

import io.github.upowerman.annotation.RpcReference;
import io.github.upowerman.annotation.RpcService;
import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.context.RpcContext;
import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.filter.RpcFilter;
import io.github.upowerman.core.generic.GenericService;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.server.RpcServer;
import io.github.upowerman.exception.RpcException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cglib.proxy.Enhancer;
import org.springframework.cglib.proxy.MethodInterceptor;
import org.springframework.cglib.proxy.MethodProxy;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 3.1.0 Spring Boot Starter 回归测试：
 * <ul>
 *   <li>{@link FilterSupport}：@RpcFilter 自动发现（含 CGLIB 解包）、Side 隔离、order 排序、SPI 加载与非法名大声失败；</li>
 *   <li>消费端与服务端自定义 Filter、ProviderTraceFilter（RpcContext/MDC 绑定与清理）、ProviderMetricsFilter（双端统计隔离）；</li>
 *   <li>ProviderRateLimitFilter（默认关闭、开启后超限返回 SERVER_ERROR 并记入 provider rejections、负值启动大声失败）；</li>
 *   <li>{@code small-rpc.provider.deadline-check-enabled} 属性绑定与传递至 {@link RpcServer}。</li>
 * </ul>
 */
public class FilterAndProviderGovernanceTest {

    private static final List<String> ORDER_EVENTS = new CopyOnWriteArrayList<String>();

    @Before
    public void setUp() {
        ORDER_EVENTS.clear();
        TestSpiMarkerFilter.EVENTS.clear();
        RpcMetrics.consumer().reset();
        RpcMetrics.provider().reset();
        RpcContext.clear();
        MDC.clear();
    }

    @After
    public void tearDown() {
        RpcContext.clear();
        MDC.clear();
    }

    // ---- 1. FilterSupport 单元测试：自动发现、CGLIB 解包、Side 隔离、order 排序、去重 ----

    @RpcFilter(side = RpcFilter.Side.CONSUMER, order = 20)
    public static class ConsumerOrder20Filter implements Filter {
        @Override
        public int order() {
            return 999; // @RpcFilter.order() 非 0 时优先于 Filter.order()
        }

        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            ORDER_EVENTS.add("consumer-20");
            return next.invoke(invocation);
        }
    }

    @RpcFilter(side = RpcFilter.Side.CONSUMER) // 注解 order 为默认 0，回退取 Filter.order() = -10
    public static class ConsumerMethodOrderNeg10Filter implements Filter {
        @Override
        public int order() {
            return -10;
        }

        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            ORDER_EVENTS.add("consumer--10");
            return next.invoke(invocation);
        }
    }

    @RpcFilter(side = RpcFilter.Side.PROVIDER, order = 5)
    public static class ProviderOrder5Filter implements Filter {
        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            ORDER_EVENTS.add("provider-5");
            return next.invoke(invocation);
        }
    }

    @RpcFilter(side = RpcFilter.Side.BOTH, order = 10)
    public static class BothOrder10Filter implements Filter {
        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            ORDER_EVENTS.add("both-10");
            return next.invoke(invocation);
        }
    }

    /** 未标注 @RpcFilter 的普通 Filter Bean：不应被自动发现 */
    public static class UnannotatedFilter implements Filter {
        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            return next.invoke(invocation);
        }
    }

    @Test
    public void filterSupportDiscoversAnnotatedBeansIsolatesSidesOrdersAndDeduplicates() {
        DefaultListableBeanFactory bf = new DefaultListableBeanFactory();
        ConsumerOrder20Filter cglibConsumer = createCglibProxy(ConsumerOrder20Filter.class);
        ConsumerMethodOrderNeg10Filter consumerNeg10 = new ConsumerMethodOrderNeg10Filter();
        ProviderOrder5Filter provider5 = new ProviderOrder5Filter();
        BothOrder10Filter both10 = new BothOrder10Filter();
        UnannotatedFilter plain = new UnannotatedFilter();

        bf.registerSingleton("consumer20", cglibConsumer);
        bf.registerSingleton("consumerNeg10", consumerNeg10);
        bf.registerSingleton("provider5", provider5);
        bf.registerSingleton("both10", both10);
        bf.registerSingleton("plain", plain);

        List<Filter> consumerFilters = FilterSupport.collect(
                bf, Arrays.asList("test-spi-marker", "test-spi-marker"), RpcFilter.Side.CONSUMER);
        assertEquals("消费端应包含 consumerNeg10(-10), both10(10), cglibConsumer(20), spi(50) 共 4 个（SPI 重复名去重）",
                4, consumerFilters.size());
        assertSame(consumerNeg10, consumerFilters.get(0));
        assertSame(both10, consumerFilters.get(1));
        assertSame(cglibConsumer, consumerFilters.get(2));
        assertTrue(consumerFilters.get(3) instanceof TestSpiMarkerFilter);

        List<Filter> providerFilters = FilterSupport.collect(
                bf, Collections.<String>emptyList(), RpcFilter.Side.PROVIDER);
        assertEquals("服务端应包含 provider5(5), both10(10) 共 2 个", 2, providerFilters.size());
        assertSame(provider5, providerFilters.get(0));
        assertSame(both10, providerFilters.get(1));
    }

    // ---- 2. 非法 SPI Filter 名在启动期大声失败 ----

    @Configuration
    @EnableAutoConfiguration
    static class MinimalApp {
    }

    @Test
    public void unknownConsumerSpiFilterFailsLoudlyAtStartup() {
        try {
            new SpringApplicationBuilder(MinimalApp.class)
                    .web(WebApplicationType.NONE)
                    .properties(
                            "small-rpc.provider.enabled=false",
                            "small-rpc.registry.type=local",
                            "small-rpc.consumer.filters=no-such-consumer-filter")
                    .run();
            fail("未知消费端 SPI Filter 名应在启动期大声失败");
        } catch (RuntimeException e) {
            assertTrue("异常链应包含非法扩展名，实际: " + allCauses(e),
                    allCauses(e).contains("no-such-consumer-filter"));
        }
    }

    @Test
    public void unknownProviderSpiFilterFailsLoudlyAtStartup() throws Exception {
        int port = freePort();
        try {
            new SpringApplicationBuilder(MinimalApp.class)
                    .web(WebApplicationType.NONE)
                    .properties(
                            "small-rpc.consumer.enabled=false",
                            "small-rpc.provider.rpc2-port=" + port,
                            "small-rpc.registry.type=local",
                            "small-rpc.provider.filters=no-such-provider-filter")
                    .run();
            fail("未知服务端 SPI Filter 名应在启动期大声失败");
        } catch (RuntimeException e) {
            assertTrue("异常链应包含非法扩展名，实际: " + allCauses(e),
                    allCauses(e).contains("no-such-provider-filter"));
        }
    }

    // ---- 3. 端到端 Spring Boot 上下文：自定义 Filter、Trace/MDC 透传与清理、双端 Metrics 隔离 ----

    public interface ContextEchoService {
        String inspect(String payload);
    }

    @RpcService
    public static class ContextEchoServiceImpl implements ContextEchoService {
        @Override
        public String inspect(String payload) {
            RpcContext ctx = RpcContext.peek();
            String trace = ctx == null ? "null" : String.valueOf(ctx.getTraceId());
            String mdc = String.valueOf(MDC.get(RpcConstants.ATTACH_TRACE_ID));
            String user = ctx == null ? "null" : String.valueOf(ctx.getAttachment("user"));
            return payload + "|trace=" + trace + "|mdc=" + mdc + "|user=" + user
                    + "|thread=" + Thread.currentThread().getName();
        }
    }

    public static class ContextEchoHolder {
        @RpcReference(timeout = 5000, retries = 0)
        private ContextEchoService service;

        public ContextEchoService get() {
            return service;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class FullFilterApp {
        @Bean
        public ContextEchoServiceImpl contextEchoService() {
            return new ContextEchoServiceImpl();
        }

        @Bean
        public ContextEchoHolder contextEchoHolder() {
            return new ContextEchoHolder();
        }

        @Bean
        public ConsumerOrder20Filter consumerOrder20Filter() {
            return new ConsumerOrder20Filter();
        }

        @Bean
        public ProviderOrder5Filter providerOrder5Filter() {
            return new ProviderOrder5Filter();
        }

        @Bean
        public BothOrder10Filter bothOrder10Filter() {
            return new BothOrder10Filter();
        }

        @Bean
        public UnannotatedFilter unannotatedFilter() {
            return new UnannotatedFilter();
        }
    }

    @Test
    public void endToEndFiltersTraceContextMdcAndMetricsIsolation() throws Exception {
        int port = freePort();
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(FullFilterApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.provider.rpc2-port=" + port,
                        "small-rpc.provider.address=127.0.0.1:" + port,
                        "small-rpc.provider.business-threads=1",
                        "small-rpc.registry.type=local",
                        "small-rpc.consumer.filters=test-spi-marker",
                        "small-rpc.provider.filters=test-spi-marker")
                .run();
        try {
            ContextEchoService client = ctx.getBean(ContextEchoHolder.class).get();

            // 第一次调用：携带 traceId 和业务隐式参数
            RpcContext.getContext()
                    .setTraceId("trace-boot-01")
                    .setAttachment("user", "alice");
            String firstReply = client.inspect("p1");
            assertTrue("服务端应读到 traceId、MDC 与业务隐式参数，实际: " + firstReply,
                    firstReply.startsWith("p1|trace=trace-boot-01|mdc=trace-boot-01|user=alice|thread="));

            // 验证消费端与服务端自定义 Filter 链序严格按 order 且按 side 隔离：
            // 消费端：both-10 -> consumer-20 -> spi(50)
            // 服务端：provider-5 -> both-10 -> spi(50)
            assertEquals(Arrays.asList("both-10", "consumer-20", "provider-5", "both-10"), ORDER_EVENTS);
            assertEquals("消费端与服务端均配置了 test-spi-marker，应共执行 2 次", 2, TestSpiMarkerFilter.EVENTS.size());

            // 第二次调用：清空消费端上下文后复用同一服务端业务线程，验证无旧 traceId / 隐式参数残留
            RpcContext.clear();
            MDC.clear();
            String secondReply = client.inspect("p2");
            String thread1 = firstReply.substring(firstReply.indexOf("|thread="));
            String thread2 = secondReply.substring(secondReply.indexOf("|thread="));
            assertEquals("单业务线程服务端应复用同一线程", thread1, thread2);
            assertFalse("服务端业务线程不得残留旧 traceId: " + secondReply, secondReply.contains("trace-boot-01"));
            assertTrue("服务端业务线程不得残留旧隐式参数: " + secondReply, secondReply.contains("|user=null|"));

            // 验证 GenericService 同样挂载了消费端自定义 Filter
            ORDER_EVENTS.clear();
            GenericService generic = ctx.getBean(GenericService.class);
            Object genericReply = generic.$invoke(
                    ContextEchoService.class.getName(), "inspect",
                    new String[]{"java.lang.String"}, new Object[]{"gen"});
            assertNotNull(genericReply);
            assertTrue(String.valueOf(genericReply).startsWith("gen|trace="));
            assertEquals(Arrays.asList("both-10", "consumer-20", "provider-5", "both-10"), ORDER_EVENTS);

            // 验证 RpcMetrics.provider() 与 RpcMetrics.consumer() 独立统计、互不串话
            String key = ContextEchoService.class.getName() + "#inspect";
            RpcMetrics.Stat consumerStat = findStat(RpcMetrics.consumer(), key);
            RpcMetrics.Stat providerStat = findStat(RpcMetrics.provider(), key);
            assertNotNull(consumerStat);
            assertNotNull(providerStat);
            assertEquals(3L, consumerStat.total());
            assertEquals(3L, consumerStat.success());
            assertEquals(3L, providerStat.total());
            assertEquals(3L, providerStat.success());

            // 重置消费端统计，不影响服务端统计
            RpcMetrics.consumer().reset();
            assertNull(findStat(RpcMetrics.consumer(), key));
            RpcMetrics.Stat providerStillIntact = findStat(RpcMetrics.provider(), key);
            assertNotNull(providerStillIntact);
            assertEquals(3L, providerStillIntact.total());
        } finally {
            ctx.close();
        }
    }

    // ---- 4. ProviderRateLimitFilter：默认关闭、开启后拒绝并记 provider rejections、负值大声失败 ----

    public interface GateAsyncService {
        CompletableFuture<String> hold(String msg);
    }

    @RpcService
    public static class GateAsyncServiceImpl implements GateAsyncService {
        final BlockingQueue<String> arrived = new LinkedBlockingQueue<String>();
        final CompletableFuture<Void> gate = new CompletableFuture<Void>();

        @Override
        public CompletableFuture<String> hold(String msg) {
            arrived.offer(msg);
            return gate.thenApply(ignored -> "ok:" + msg);
        }
    }

    public static class GateAsyncHolder {
        @RpcReference(timeout = 5000, retries = 0)
        private GateAsyncService service;

        public GateAsyncService get() {
            return service;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class ProviderRateLimitApp {
        @Bean
        public GateAsyncServiceImpl gateAsyncService() {
            return new GateAsyncServiceImpl();
        }

        @Bean
        public GateAsyncHolder gateAsyncHolder() {
            return new GateAsyncHolder();
        }
    }

    @Test
    public void providerRateLimitDefaultOffAndEnforcesConcurrentLimitWhenEnabled() throws Exception {
        // (1) 默认关闭（enabled=false）：即使设置 qps=1, max-concurrent=1 也不拦截
        int portOff = freePort();
        ConfigurableApplicationContext offCtx = new SpringApplicationBuilder(ProviderRateLimitApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.provider.rpc2-port=" + portOff,
                        "small-rpc.provider.address=127.0.0.1:" + portOff,
                        "small-rpc.registry.type=local",
                        "small-rpc.provider.governance.rate-limit.enabled=false",
                        "small-rpc.provider.governance.rate-limit.qps=1",
                        "small-rpc.provider.governance.rate-limit.max-concurrent=1")
                .run();
        try {
            GateAsyncServiceImpl server = offCtx.getBean(GateAsyncServiceImpl.class);
            GateAsyncService client = offCtx.getBean(GateAsyncHolder.class).get();

            CompletableFuture<String> first = client.hold("one");
            assertEquals("one", server.arrived.poll(3, TimeUnit.SECONDS));
            CompletableFuture<String> second = client.hold("two");
            assertEquals("enabled=false 时服务端不得拦截第 2 个并发请求",
                    "two", server.arrived.poll(3, TimeUnit.SECONDS));

            server.gate.complete(null);
            assertEquals("ok:one", first.get(3, TimeUnit.SECONDS));
            assertEquals("ok:two", second.get(3, TimeUnit.SECONDS));
        } finally {
            offCtx.getBean(GateAsyncServiceImpl.class).gate.complete(null);
            offCtx.close();
        }

        // (2) 开启（enabled=true, max-concurrent=1）：超限由服务端返回 SERVER_ERROR 并记入 provider rejections
        RpcMetrics.consumer().reset();
        RpcMetrics.provider().reset();
        int portOn = freePort();
        ConfigurableApplicationContext onCtx = new SpringApplicationBuilder(ProviderRateLimitApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.provider.rpc2-port=" + portOn,
                        "small-rpc.provider.address=127.0.0.1:" + portOn,
                        "small-rpc.registry.type=local",
                        "small-rpc.provider.governance.rate-limit.enabled=true",
                        "small-rpc.provider.governance.rate-limit.qps=0",
                        "small-rpc.provider.governance.rate-limit.max-concurrent=1")
                .run();
        try {
            GateAsyncServiceImpl server = onCtx.getBean(GateAsyncServiceImpl.class);
            GateAsyncService client = onCtx.getBean(GateAsyncHolder.class).get();

            CompletableFuture<String> first = client.hold("one");
            assertEquals("one", server.arrived.poll(3, TimeUnit.SECONDS));

            CompletableFuture<String> second = client.hold("two");
            try {
                second.get(3, TimeUnit.SECONDS);
                fail("服务端并发超限应返回 SERVER_ERROR 并在消费端抛出 RpcException");
            } catch (ExecutionException e) {
                assertTrue(e.getCause() instanceof RpcException);
                assertTrue("异常消息应包含服务端并发限流原因: " + e.getCause().getMessage(),
                        e.getCause().getMessage().contains("provider concurrent limit"));
            }

            String key = GateAsyncService.class.getName() + "#hold";
            RpcMetrics.Stat providerStat = findStat(RpcMetrics.provider(), key);
            assertNotNull(providerStat);
            assertEquals(Long.valueOf(1L), providerStat.rejections().get("concurrent-limit"));

            RpcMetrics.Stat consumerStat = findStat(RpcMetrics.consumer(), key);
            assertNotNull(consumerStat);
            assertTrue("消费端 rejections 不得混入服务端限流计数",
                    consumerStat.rejections().isEmpty());

            server.gate.complete(null);
            assertEquals("ok:one", first.get(3, TimeUnit.SECONDS));
        } finally {
            onCtx.getBean(GateAsyncServiceImpl.class).gate.complete(null);
            onCtx.close();
        }
    }

    @Test
    public void providerRateLimitNegativeValuesFailLoudlyAtStartup() throws Exception {
        int port1 = freePort();
        try {
            new SpringApplicationBuilder(MinimalApp.class)
                    .web(WebApplicationType.NONE)
                    .properties(
                            "small-rpc.consumer.enabled=false",
                            "small-rpc.provider.rpc2-port=" + port1,
                            "small-rpc.registry.type=local",
                            "small-rpc.provider.governance.rate-limit.enabled=true",
                            "small-rpc.provider.governance.rate-limit.qps=-1")
                    .run();
            fail("provider rate-limit qps=-1 应在启动期大声失败");
        } catch (RuntimeException e) {
            assertTrue("异常链应指向 qps 配置非法，实际: " + allCauses(e),
                    allCauses(e).contains("small-rpc.provider.governance.rate-limit.qps"));
        }

        int port2 = freePort();
        try {
            new SpringApplicationBuilder(MinimalApp.class)
                    .web(WebApplicationType.NONE)
                    .properties(
                            "small-rpc.consumer.enabled=false",
                            "small-rpc.provider.rpc2-port=" + port2,
                            "small-rpc.registry.type=local",
                            "small-rpc.provider.governance.rate-limit.enabled=true",
                            "small-rpc.provider.governance.rate-limit.max-concurrent=-1")
                    .run();
            fail("provider rate-limit max-concurrent=-1 应在启动期大声失败");
        } catch (RuntimeException e) {
            assertTrue("异常链应指向 max-concurrent 配置非法，实际: " + allCauses(e),
                    allCauses(e).contains("small-rpc.provider.governance.rate-limit.max-concurrent"));
        }
    }

    // ---- 5. small-rpc.provider.deadline-check-enabled 属性绑定与传递验证 ----

    @Test
    public void providerDeadlineCheckEnabledBindsAndFlowsToRpcServer() throws Exception {
        // 默认值为 true
        assertTrue(new Rpc2Properties().getProvider().isDeadlineCheckEnabled());

        int port = freePort();
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(MinimalApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.consumer.enabled=false",
                        "small-rpc.provider.rpc2-port=" + port,
                        "small-rpc.provider.deadline-check-enabled=false",
                        "small-rpc.registry.type=local")
                .run();
        try {
            Rpc2Properties properties = ctx.getBean(Rpc2Properties.class);
            assertFalse(properties.getProvider().isDeadlineCheckEnabled());

            RpcServer server = ctx.getBean(RpcServer.class);
            Field field = RpcServer.class.getDeclaredField("deadlineCheckEnabled");
            field.setAccessible(true);
            assertFalse("deadline-check-enabled=false 必须传递给 RpcServer",
                    field.getBoolean(server));
        } finally {
            ctx.close();
        }
    }

    // ---- 6. 双端上下文中 @RpcFilter(side = PROVIDER) Bean 注入 @RpcReference 不被提前实例化跳过 ----

    public interface AuditService {
        String audit(String tag);
    }

    @RpcService
    public static class AuditServiceImpl implements AuditService {
        @Override
        public String audit(String tag) {
            return "audited:" + tag;
        }
    }

    public interface WorkService {
        String work(String item);
    }

    @RpcService
    public static class WorkServiceImpl implements WorkService {
        @Override
        public String work(String item) {
            return "done:" + item;
        }
    }

    @RpcFilter(side = RpcFilter.Side.PROVIDER, order = 5)
    public static class ProviderAuditFilter implements Filter {
        @RpcReference(timeout = 5000, retries = 0)
        private AuditService auditService;

        final List<String> auditResults = new CopyOnWriteArrayList<String>();

        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            if (WorkService.class.getName().equals(invocation.serviceName())) {
                auditResults.add(auditService.audit(String.valueOf(invocation.arguments()[0])));
            }
            return next.invoke(invocation);
        }
    }

    public static class WorkClientHolder {
        @RpcReference(timeout = 5000, retries = 0)
        private WorkService workService;

        public WorkService get() {
            return workService;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class ProviderFilterWithReferenceApp {
        @Bean
        public AuditServiceImpl auditService() {
            return new AuditServiceImpl();
        }

        @Bean
        public WorkServiceImpl workService() {
            return new WorkServiceImpl();
        }

        @Bean
        public ProviderAuditFilter providerAuditFilter() {
            return new ProviderAuditFilter();
        }

        @Bean
        public WorkClientHolder workClientHolder() {
            return new WorkClientHolder();
        }
    }

    @Test
    public void providerFilterBeanReceivesRpcReferenceInjectionInDualModeContext() throws Exception {
        int port = freePort();
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ProviderFilterWithReferenceApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "small-rpc.provider.rpc2-port=" + port,
                        "small-rpc.provider.address=127.0.0.1:" + port,
                        "small-rpc.registry.type=local")
                .run();
        try {
            ProviderAuditFilter filter = ctx.getBean(ProviderAuditFilter.class);
            assertNotNull("Side.PROVIDER 的 @RpcFilter Bean 不得在 BPP 注册前被提前实例化，其 @RpcReference 字段必须完成注入",
                    filter.auditService);

            WorkService client = ctx.getBean(WorkClientHolder.class).get();
            assertEquals("done:task-1", client.work("task-1"));
            assertEquals("ProviderAuditFilter 内注入的 @RpcReference 应能真实远程调用",
                    Collections.singletonList("audited:task-1"), filter.auditResults);
        } finally {
            ctx.close();
        }
    }

    // ---- 帮助方法 ----

    @SuppressWarnings("unchecked")
    private static <T> T createCglibProxy(Class<T> superClass) {
        Enhancer enhancer = new Enhancer();
        enhancer.setSuperclass(superClass);
        enhancer.setCallback(new MethodInterceptor() {
            @Override
            public Object intercept(Object obj, Method method, Object[] args, MethodProxy proxy) throws Throwable {
                return proxy.invokeSuper(obj, args);
            }
        });
        return (T) enhancer.create();
    }

    private static RpcMetrics.Stat findStat(RpcMetrics metrics, String key) {
        for (RpcMetrics.Stat stat : metrics.snapshot()) {
            if (key.equals(stat.key())) {
                return stat;
            }
        }
        return null;
    }

    private static int freePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
    }

    private static String allCauses(Throwable error) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = error; t != null && t != t.getCause(); t = t.getCause()) {
            sb.append(t.getClass().getName()).append(": ").append(t.getMessage()).append('\n');
        }
        return sb.toString();
    }
}
