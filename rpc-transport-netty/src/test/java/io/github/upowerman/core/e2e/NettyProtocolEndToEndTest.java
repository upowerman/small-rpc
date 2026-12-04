package io.github.upowerman.core.e2e;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.cluster.FailoverClusterInvoker;
import io.github.upowerman.core.context.RpcContext;
import io.github.upowerman.core.directory.ServiceDirectory;
import io.github.upowerman.core.directory.ServiceInstance;
import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.filter.ProviderTraceFilter;
import io.github.upowerman.core.filter.TraceFilter;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.invoker.RemoteInvoker;
import io.github.upowerman.core.loadbalance.RoundRobinLoadBalancer;
import io.github.upowerman.core.provider.ReflectiveInvoker;
import io.github.upowerman.core.proxy.RpcProxyFactory;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.core.serialize.HessianSerializer;
import io.github.upowerman.core.serialize.JsonSerializer;
import io.github.upowerman.core.serialize.SerializerRegistry;
import io.github.upowerman.core.server.RpcServer;
import io.github.upowerman.core.testsupport.EchoDTO;
import io.github.upowerman.core.testsupport.EchoService;
import io.github.upowerman.core.testsupport.EchoServiceImpl;
import io.github.upowerman.core.transport.NettyTransport;
import io.github.upowerman.core.transport.PendingRequests;
import io.github.upowerman.exception.RpcException;
import io.netty.channel.Channel;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.MDC;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 2.0 协议栈全链路（真 Netty、真端口）：
 * Proxy → TraceFilter → FailoverClusterInvoker → 匿名 Directory → RoundRobin →
 * RemoteInvoker → NettyTransport → 协议帧 → RpcServer → ReflectiveInvoker → 回帧。
 * 全程不经过任何 1.x 组件。
 */
public class NettyProtocolEndToEndTest {

    private static final HessianSerializer HESSIAN = new HessianSerializer();

    private static int port;
    private static RpcServer server;
    private static NettyTransport transport;

    /** 端口随测试运行时取空闲端口；存在极小的 bind 竞态，本地串行测试可接受 */
    private static int freePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
    }

    @BeforeClass
    public static void startServer() throws Exception {
        port = freePort();
        SerializerRegistry registry = new SerializerRegistry().register(HESSIAN);
        server = new RpcServer(port, registry);
        server.register(EchoService.class.getName(),
                new ReflectiveInvoker(EchoService.class, new EchoServiceImpl()));
        server.start();   // bind().sync() 返回即已监听

        transport = new NettyTransport(HESSIAN);
    }

    @AfterClass
    public static void stopAll() {
        if (transport != null) {
            transport.shutdown();
        }
        if (server != null) {
            server.shutdown();
        }
    }

    private static String address() {
        return "127.0.0.1:" + port;
    }

    private static EchoService newProxy(int retries, long timeoutMillis) {
        final List<ServiceInstance> instances =
                Arrays.asList(new ServiceInstance(address()));
        ServiceDirectory directory = new ServiceDirectory() {
            @Override
            public List<ServiceInstance> list(String service) {
                return instances;
            }

            @Override
            public void subscribe(String service) {
                // P0/P1 适配器为空实现
            }
        };
        Invoker cluster = new FailoverClusterInvoker(directory, new RoundRobinLoadBalancer(),
                new RemoteInvoker(transport, EchoService.class), retries, timeoutMillis);
        return new RpcProxyFactory<EchoService>(EchoService.class,
                Collections.<Filter>singletonList(new TraceFilter()), cluster).getProxy();
    }

    // ---- [Task 5 加固] 白盒直探辅助：brief 已知弱点（repeatedCallsReuseOneConnection 的
    // 收尾一致性检查证不了复用也探不到泄漏）。NettyTransport 无公开池/in-flight 视图，
    // 为不新增生产 API，测试侧反射读取既有私有字段 —— 生产代码零改动。
    // 泄漏断言的确定性依据：PendingRequests.complete() 先 remove 后 complete，
    // 调用方 get() 返回时表项必已移除，无需轮询等待。

    @SuppressWarnings("unchecked")
    private static ConcurrentMap<String, Channel> pooledChannels() throws Exception {
        Field field = NettyTransport.class.getDeclaredField("channels");
        field.setAccessible(true);
        return (ConcurrentMap<String, Channel>) field.get(transport);
    }

    private static PendingRequests pendingRequests() throws Exception {
        Field field = NettyTransport.class.getDeclaredField("pending");
        field.setAccessible(true);
        return (PendingRequests) field.get(transport);
    }

    @Test
    public void fullChainEchoOverRealNetty() {
        EchoService echo = newProxy(1, 10000L);
        EchoDTO out = echo.echo(new EchoDTO("world"));
        assertEquals("echo:world", out.getMsg());
    }

    /** A2：异步签名经真实协议帧往返——服务端解包 future、传输携带最终值、代理透传 */
    @Test
    public void asyncMethodRoundTripsOverRealNetty() throws Exception {
        EchoService echo = newProxy(0, 10000L);
        CompletableFuture<EchoDTO> future = echo.echoAsync(new EchoDTO("world"));
        EchoDTO out = future.get(10, TimeUnit.SECONDS);
        assertEquals("async:world", out.getMsg());
    }

    /** C6：JSON codec 全链路——服务端按帧 typeId 自动识别并与 Hessian 实例共存 */
    @Test
    public void jsonCodecEndToEndWithAutoDetectedSerializer() throws Exception {
        int jsonPort = freePort();
        SerializerRegistry bothCodecs = SerializerRegistry.fromSpi();
        RpcServer jsonServer = new RpcServer(jsonPort, bothCodecs);
        jsonServer.register(EchoService.class.getName(),
                new ReflectiveInvoker(EchoService.class, new EchoServiceImpl()));
        jsonServer.start();
        NettyTransport jsonTransport = new NettyTransport(new JsonSerializer());
        try {
            Map<String, Object> attachments = new HashMap<String, Object>();
            attachments.put(RpcConstants.ATTACH_ADDRESS, "127.0.0.1:" + jsonPort);
            attachments.put(RpcConstants.ATTACH_TIMEOUT, 10000L);
            Result result = new RemoteInvoker(jsonTransport, EchoService.class).invoke(
                    new GenericInvocation(EchoService.class.getName(), "echo",
                            new Class<?>[]{EchoDTO.class}, new Object[]{new EchoDTO("json")},
                            attachments)).get(10, TimeUnit.SECONDS);

            assertEquals(Status.SUCCESS, result.status());
            assertEquals("echo:json", ((EchoDTO) result.value()).getMsg());
        } finally {
            jsonTransport.shutdown();
            jsonServer.shutdown();
        }
    }

    @Test
    public void serverSideExceptionSurfacesAsRpcExceptionToCaller() {
        EchoService echo = newProxy(0, 10000L);
        try {
            echo.echo(new EchoDTO("boom-now"));
            fail("expected RpcException for SERVER_ERROR result");
        } catch (RpcException expected) {
            assertTrue(expected.getMessage().contains("boom happened"));
        }
    }

    /** 直连 RemoteInvoker 观察原始状态码，不经 Failover 的重试语义 */
    @Test
    public void unknownServiceSettlesAsServiceNotFound() throws Exception {
        Map<String, Object> attachments = new HashMap<String, Object>();
        attachments.put(RpcConstants.ATTACH_ADDRESS, address());
        Invocation invocation = new GenericInvocation("no.such.Service", "go",
                new Class<?>[0], new Object[0], attachments);

        Result result = new RemoteInvoker(transport, EchoService.class)
                .invoke(invocation).get(10, TimeUnit.SECONDS);

        assertEquals(Status.SERVICE_NOT_FOUND, result.status());
    }

    /** Review Focus #5：并发请求必须按 requestId 各自回包，不串 */
    @Test
    public void concurrentRequestsRouteByRequestId() throws Exception {
        final EchoService echo = newProxy(0, 10000L);
        final int threads = 8;
        final int callsPerThread = 10;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger failures = new AtomicInteger();
        try {
            for (int t = 0; t < threads; t++) {
                final int base = t * 1000;
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            for (int i = 0; i < callsPerThread; i++) {
                                String name = "t" + base + "-" + i;
                                EchoDTO out = echo.echo(new EchoDTO(name));
                                if (!("echo:" + name).equals(out.getMsg())) {
                                    failures.incrementAndGet();
                                }
                            }
                        } catch (Exception e) {
                            failures.incrementAndGet();
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            assertTrue("all concurrent calls must finish", done.await(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, failures.get());
    }

    /** 连接复用：同一地址的多次调用共用一条 Channel，且调用后无悬挂 in-flight 条目 */
    @Test
    public void repeatedCallsReuseOneConnection() throws Exception {
        EchoService echo = newProxy(0, 10000L);
        // [Task 5 加固] 先让池对该地址建立 Channel 再取快照：使"全部调用复用同一实例"
        // 成为无条件断言（不依赖 JUnit 方法执行顺序），对下方 20+1 次 brief 调用全程生效
        assertEquals("echo:warmup", echo.echo(new EchoDTO("warmup")).getMsg());
        Channel before = pooledChannels().get(address());
        assertNotNull(before);
        for (int i = 0; i < 20; i++) {
            assertEquals("echo:c" + i, echo.echo(new EchoDTO("c" + i)).getMsg());
        }
        // 若前序调用有 in-flight 泄漏，后续调用仍会即时成功——本断言只是收尾一致性检查
        assertEquals("echo:final", echo.echo(new EchoDTO("final")).getMsg());
        // [Task 5 加固] 直探断言（不改动生产代码）：
        // (a) 池内该地址有且仅有一条活跃 Channel，且与调用前是同一实例——
        //     任何隐性重连都会以实例变化暴露，直接证明"复用"而非仅"仍可用"；
        // (b) 全部调用已结算后 in-flight 表必须为空（complete 先 remove 后 complete，
        //     JUnit 串行执行下前序测试的调用也已结算），直接探测泄漏。
        ConcurrentMap<String, Channel> pool = pooledChannels();
        assertEquals("one address must map to exactly one pooled channel", 1, pool.size());
        Channel reused = pool.get(address());
        assertNotNull(reused);
        assertTrue("pooled channel must still be active", reused.isActive());
        assertSame("all calls must reuse the same channel (silent reconnect would change identity)",
                before, reused);
        assertEquals("no in-flight entries may leak after settled calls",
                0, pendingRequests().size());
    }

    /** 3.1.0 真实 Netty 断连在途 Fail-Fast：对端突然关闭连接，在途请求应毫秒级以 NETWORK_ERROR 结算且清理死连接引用 */
    @Test
    public void peerDisconnectFailsInFlightFastAndRemovesDeadChannelFromPool() throws Exception {
        int ephemeralPort = freePort();
        final CountDownLatch received = new CountDownLatch(1);
        final CompletableFuture<Result> neverCompletes = new CompletableFuture<Result>();
        Invoker hangingInvoker = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return EchoService.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                received.countDown();
                return neverCompletes;
            }
        };
        // drainTimeoutMillis=0 模拟服务端异常崩溃/强制断连
        RpcServer ephemeralServer = new RpcServer(ephemeralPort,
                new SerializerRegistry().register(HESSIAN), 1, 0, 0L);
        ephemeralServer.register(EchoService.class.getName(), hangingInvoker);
        ephemeralServer.start();

        NettyTransport localTransport = new NettyTransport(HESSIAN, 30000L, 1);
        try {
            String addr = "127.0.0.1:" + ephemeralPort;
            Map<String, Object> attachments = new HashMap<String, Object>();
            attachments.put(RpcConstants.ATTACH_ADDRESS, addr);
            attachments.put(RpcConstants.ATTACH_TIMEOUT, 30000L);

            long startNanos = System.nanoTime();
            CompletableFuture<Result> inFlight = new RemoteInvoker(localTransport, EchoService.class)
                    .invoke(new GenericInvocation(EchoService.class.getName(), "echo",
                            new Class<?>[]{EchoDTO.class}, new Object[]{new EchoDTO("hang")}, attachments));

            assertTrue("请求应已到达服务端", received.await(3, TimeUnit.SECONDS));

            // 强制关闭服务端（触发 TCP 断连）
            ephemeralServer.shutdown();

            // 应在远小于 30s 超时的时间内立即 NETWORK_ERROR 结算
            Result result = inFlight.get(3, TimeUnit.SECONDS);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertEquals(Status.NETWORK_ERROR, result.status());
            assertTrue("断连 Fail-Fast 应远快于 30s 超时，实际耗时=" + elapsedMillis + "ms",
                    elapsedMillis < 5000L);

            // 验证 PendingRequests 已空（容量已释放）且 NettyTransport.channels 已清理死连接引用
            Field pendingField = NettyTransport.class.getDeclaredField("pending");
            pendingField.setAccessible(true);
            PendingRequests localPending = (PendingRequests) pendingField.get(localTransport);
            assertEquals(0, localPending.size());

            Field channelsField = NettyTransport.class.getDeclaredField("channels");
            channelsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            ConcurrentMap<String, Channel> localChannels =
                    (ConcurrentMap<String, Channel>) channelsField.get(localTransport);
            // onInactive 在 IO 线程执行，稍微等待其完成清理
            long deadline = System.currentTimeMillis() + 2000L;
            while (localChannels.containsKey(addr) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue("断连后死连接引用必须从 NettyTransport.channels 清理", !localChannels.containsKey(addr));
        } finally {
            localTransport.shutdown();
            ephemeralServer.shutdown();
        }
    }

    /**
     * 3.1.0 真实 Netty 端到端链路追踪与上下文透传（A → B → C）：
     * 验证消费端 TraceFilter → Netty → 服务端 ProviderTraceFilter 的 traceId / MDC / RpcContext 隐式参数透传、
     * 多跳 traceId 自动继承、以及请求结束后服务端业务线程 RpcContext 与 MDC 的干净清理。
     */
    @Test
    public void traceContextAndMdcPropagateAcrossMultiHopAndCleanUpServerThreads() throws Exception {
        int portB = freePort();
        int portC = freePort();
        final String addrB = "127.0.0.1:" + portB;
        final String addrC = "127.0.0.1:" + portC;

        final NettyTransport hopTransport = new NettyTransport(HESSIAN);
        final AtomicBoolean bContextCleanedAfterCall = new AtomicBoolean(false);
        final AtomicBoolean bMdcCleanedAfterCall = new AtomicBoolean(false);
        final AtomicBoolean cContextCleanedAfterCall = new AtomicBoolean(false);
        final AtomicBoolean cMdcCleanedAfterCall = new AtomicBoolean(false);
        final AtomicReference<String> cThreadName1 = new AtomicReference<String>();
        final AtomicReference<String> cThreadName2 = new AtomicReference<String>();

        Filter bCleanupObserver = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                try {
                    return next.invoke(invocation);
                } finally {
                    bContextCleanedAfterCall.set(RpcContext.peek() == null);
                    bMdcCleanedAfterCall.set(MDC.get(RpcConstants.ATTACH_TRACE_ID) == null);
                }
            }
        };
        Filter cCleanupObserver = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                try {
                    return next.invoke(invocation);
                } finally {
                    cContextCleanedAfterCall.set(RpcContext.peek() == null);
                    cMdcCleanedAfterCall.set(MDC.get(RpcConstants.ATTACH_TRACE_ID) == null);
                }
            }
        };

        // 单业务线程服务端，确保第二次调用复用同一线程，直观验证线程上下文零泄漏
        RpcServer serverC = new RpcServer(portC, new SerializerRegistry().register(HESSIAN), 1, 0, 2000L, true);
        serverC.setFilters(Arrays.<Filter>asList(cCleanupObserver, new ProviderTraceFilter()));
        serverC.register(EchoService.class.getName(),
                new ReflectiveInvoker(EchoService.class, new EchoService() {
                    @Override
                    public EchoDTO echo(EchoDTO dto) {
                        if ("first".equals(dto.getMsg())) {
                            cThreadName1.set(Thread.currentThread().getName());
                        } else {
                            cThreadName2.set(Thread.currentThread().getName());
                        }
                        RpcContext ctx = RpcContext.peek();
                        String trace = ctx == null ? "null" : String.valueOf(ctx.getTraceId());
                        String mdc = String.valueOf(MDC.get(RpcConstants.ATTACH_TRACE_ID));
                        String tenant = ctx == null ? "null" : String.valueOf(ctx.getAttachment("tenant"));
                        String hop = ctx == null ? "null" : String.valueOf(ctx.getAttachment("hop"));
                        boolean hasDeadline = ctx != null && ctx.getRemainingTimeoutMillis() > 0L;
                        return new EchoDTO("C[trace=" + trace + ",mdc=" + mdc
                                + ",tenant=" + tenant + ",hop=" + hop + ",deadline=" + hasDeadline + "]");
                    }

                    @Override
                    public CompletableFuture<EchoDTO> echoAsync(EchoDTO dto) {
                        return CompletableFuture.completedFuture(echo(dto));
                    }
                }));
        serverC.start();

        final EchoService clientBToC = newProxyForAddress(hopTransport, addrC, 0, 10000L);

        RpcServer serverB = new RpcServer(portB, new SerializerRegistry().register(HESSIAN), 1, 0, 2000L, true);
        serverB.setFilters(Arrays.<Filter>asList(bCleanupObserver, new ProviderTraceFilter()));
        serverB.register(EchoService.class.getName(),
                new ReflectiveInvoker(EchoService.class, new EchoService() {
                    @Override
                    public EchoDTO echo(EchoDTO dto) {
                        RpcContext ctx = RpcContext.peek();
                        String trace = ctx == null ? "null" : String.valueOf(ctx.getTraceId());
                        String mdc = String.valueOf(MDC.get(RpcConstants.ATTACH_TRACE_ID));
                        String tenant = ctx == null ? "null" : String.valueOf(ctx.getAttachment("tenant"));
                        if ("first".equals(dto.getMsg()) && ctx != null) {
                            // B 仅追加业务隐式参数，不手动设置 traceId，验证下游调用自动继承同一 traceId
                            ctx.setAttachment("hop", "B->C");
                        }
                        EchoDTO fromC = clientBToC.echo(dto);
                        return new EchoDTO("B[trace=" + trace + ",mdc=" + mdc
                                + ",tenant=" + tenant + "]|" + fromC.getMsg());
                    }

                    @Override
                    public CompletableFuture<EchoDTO> echoAsync(EchoDTO dto) {
                        return CompletableFuture.completedFuture(echo(dto));
                    }
                }));
        serverB.start();

        EchoService clientAToB = newProxyForAddress(hopTransport, addrB, 0, 10000L);
        try {
            // 第一跳：A 显式注入 traceId 与业务隐式参数
            RpcContext.clear();
            MDC.clear();
            RpcContext.getContext()
                    .setTraceId("trace-e2e-abc")
                    .setAttachment("tenant", "t-alpha");

            EchoDTO firstOut = clientAToB.echo(new EchoDTO("first"));
            String firstMsg = firstOut.getMsg();
            assertEquals("B[trace=trace-e2e-abc,mdc=trace-e2e-abc,tenant=t-alpha]|"
                    + "C[trace=trace-e2e-abc,mdc=trace-e2e-abc,tenant=t-alpha,hop=B->C,deadline=true]",
                    firstMsg);

            // 消费端单次调用后：附件已自动清理，traceId 保持不变供同线程多跳复用
            assertEquals("trace-e2e-abc", RpcContext.peek().getTraceId());
            assertNull(RpcContext.peek().getAttachment("tenant"));

            // 服务端 B / C 业务线程在 ProviderTraceFilter 退出后必须完全清理 RpcContext 与 MDC
            assertTrue("server B RpcContext must be cleared after request", bContextCleanedAfterCall.get());
            assertTrue("server B MDC must be cleared after request", bMdcCleanedAfterCall.get());
            assertTrue("server C RpcContext must be cleared after request", cContextCleanedAfterCall.get());
            assertTrue("server C MDC must be cleared after request", cMdcCleanedAfterCall.get());

            // 第二跳：清空 A 端上下文后再发一次不带业务隐式参数的调用，验证服务端线程复用无历史残留
            RpcContext.clear();
            MDC.clear();
            EchoDTO secondOut = clientAToB.echo(new EchoDTO("second"));
            String secondMsg = secondOut.getMsg();
            assertEquals("单线程服务端两次请求应复用同一业务线程", cThreadName1.get(), cThreadName2.get());
            assertFalse("第二次请求不得残留旧 traceId", secondMsg.contains("trace-e2e-abc"));
            assertTrue("第二次请求 B 不得残留 tenant", secondMsg.contains("tenant=null"));
            assertTrue("第二次请求 C 不得残留 hop", secondMsg.contains("hop=null"));
            assertTrue("第二次请求后 server B RpcContext 仍应干净清理", bContextCleanedAfterCall.get());
            assertTrue("第二次请求后 server B MDC 仍应干净清理", bMdcCleanedAfterCall.get());
            assertTrue("第二次请求后 server C RpcContext 仍应干净清理", cContextCleanedAfterCall.get());
            assertTrue("第二次请求后 server C MDC 仍应干净清理", cMdcCleanedAfterCall.get());
        } finally {
            RpcContext.clear();
            MDC.clear();
            hopTransport.shutdown();
            serverB.shutdown();
            serverC.shutdown();
        }
    }

    private static EchoService newProxyForAddress(NettyTransport customTransport,
                                                  String targetAddress,
                                                  int retries,
                                                  long timeoutMillis) {
        final List<ServiceInstance> instances =
                Arrays.asList(new ServiceInstance(targetAddress));
        ServiceDirectory directory = new ServiceDirectory() {
            @Override
            public List<ServiceInstance> list(String service) {
                return instances;
            }

            @Override
            public void subscribe(String service) {
            }
        };
        Invoker cluster = new FailoverClusterInvoker(directory, new RoundRobinLoadBalancer(),
                new RemoteInvoker(customTransport, EchoService.class), retries, timeoutMillis);
        return new RpcProxyFactory<EchoService>(EchoService.class,
                Collections.<Filter>singletonList(new TraceFilter()), cluster).getProxy();
    }
}
