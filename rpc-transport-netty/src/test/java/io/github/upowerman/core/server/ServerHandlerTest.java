package io.github.upowerman.core.server;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.invoker.RemoteInvoker;
import io.github.upowerman.core.protocol.Frame;
import io.github.upowerman.core.protocol.FrameCodec;
import io.github.upowerman.core.protocol.FrameDecoder;
import io.github.upowerman.core.protocol.FrameEncoder;
import io.github.upowerman.core.protocol.ProtocolStatus;
import io.github.upowerman.core.protocol.RpcRequestBody;
import io.github.upowerman.core.protocol.RpcResponseBody;
import io.github.upowerman.core.provider.ReflectiveInvoker;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.core.serialize.HessianSerializer;
import io.github.upowerman.core.serialize.Serializer;
import io.github.upowerman.core.serialize.SerializerRegistry;
import io.github.upowerman.core.testsupport.EchoDTO;
import io.github.upowerman.core.testsupport.EchoService;
import io.github.upowerman.core.testsupport.EchoServiceImpl;
import io.github.upowerman.core.transport.NettyTransport;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.IdleStateEvent;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ServerHandlerTest {

    private static final Serializer HESSIAN = new HessianSerializer();

    /** 业务处理在测试线程同步完成，便于断言 */
    private static final Executor DIRECT = new Executor() {
        @Override
        public void execute(Runnable command) {
            command.run();
        }
    };

    private EmbeddedChannel channel;

    @Before
    public void setUp() {
        SerializerRegistry registry = new SerializerRegistry().register(HESSIAN);
        Map<String, Invoker> providers = new HashMap<String, Invoker>();
        providers.put(EchoService.class.getName(),
                new ReflectiveInvoker(EchoService.class, new EchoServiceImpl()));
        channel = new EmbeddedChannel(
                new FrameDecoder(), new FrameEncoder(), new ServerHandler(registry, providers, DIRECT));
    }

    @After
    public void tearDown() {
        channel.finishAndReleaseAll();
    }

    private void writeInbound(Frame frame) {
        ByteBuf buf = Unpooled.buffer();
        FrameCodec.encode(frame, buf);
        channel.writeInbound(buf);
    }

    private Frame readResponse() {
        ByteBuf outbound = channel.readOutbound();
        return outbound == null ? null : FrameCodec.decodeOne(outbound);
    }

    private Frame requestEcho(String msg, long requestId) {
        RpcRequestBody body = new RpcRequestBody();
        body.setServiceName(EchoService.class.getName());
        body.setMethodName("echo");
        body.setParameterTypes(new String[]{EchoDTO.class.getName()});
        body.setArguments(new Object[]{new EchoDTO(msg)});
        return Frame.request(HESSIAN.typeId(), requestId, HESSIAN.serialize(body));
    }

    private RpcResponseBody bodyOf(Frame response) {
        return (RpcResponseBody) HESSIAN.deserialize(response.body(), RpcResponseBody.class);
    }

    @Test
    public void requestRoundTripsToSuccessResponse() {
        writeInbound(requestEcho("world", 100L));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(Frame.TYPE_RESPONSE, resp.type());
        assertEquals(100L, resp.requestId());
        assertEquals(HESSIAN.typeId(), resp.codec());
        assertEquals(ProtocolStatus.SUCCESS, resp.status());
        assertEquals("echo:world", ((EchoDTO) bodyOf(resp).getValue()).getMsg());
    }

    /** A2：异步实现方法在服务端解包，响应携带最终值而非 future 对象 */
    @Test
    public void asyncMethodRespondsWithUnwrappedValue() {
        RpcRequestBody body = new RpcRequestBody();
        body.setServiceName(EchoService.class.getName());
        body.setMethodName("echoAsync");
        body.setParameterTypes(new String[]{EchoDTO.class.getName()});
        body.setArguments(new Object[]{new EchoDTO("world")});
        writeInbound(Frame.request(HESSIAN.typeId(), 101L, HESSIAN.serialize(body)));

        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals("异步响应应 SUCCESS，实际 status=" + resp.status()
                + " bodyLen=" + (resp.body() == null ? -1 : resp.body().length),
                ProtocolStatus.SUCCESS, resp.status());
        assertEquals("async:world", ((EchoDTO) bodyOf(resp).getValue()).getMsg());
    }

    @Test
    public void heartbeatIsEchoedBack() {
        writeInbound(Frame.heartbeat(55L));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(Frame.TYPE_HEARTBEAT, resp.type());
        assertEquals(55L, resp.requestId());
    }

    @Test
    public void unknownCodecRespondsSerializationErrorNotThrow() {
        RpcRequestBody body = new RpcRequestBody();
        body.setServiceName(EchoService.class.getName());
        body.setMethodName("echo");
        body.setParameterTypes(new String[]{EchoDTO.class.getName()});
        body.setArguments(new Object[]{new EchoDTO("x")});
        // codec=99：服务端没有注册该序列化器
        writeInbound(Frame.request((byte) 99, 101L, HESSIAN.serialize(body)));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(ProtocolStatus.SERIALIZATION_ERROR, resp.status());
        assertEquals(101L, resp.requestId());
    }

    @Test
    public void corruptBodyRespondsSerializationError() {
        writeInbound(Frame.request(HESSIAN.typeId(), 102L, new byte[]{1, 2, 3}));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(ProtocolStatus.SERIALIZATION_ERROR, resp.status());
        assertEquals(102L, resp.requestId());
    }

    /** Review Focus #4：合法 Hessian 但不是 RpcRequestBody 的负载，必须被类型防线拦下 */
    @Test
    public void wrongBodyTypeRespondsSerializationError() {
        writeInbound(Frame.request(HESSIAN.typeId(), 106L, HESSIAN.serialize("not a request body")));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(ProtocolStatus.SERIALIZATION_ERROR, resp.status());
        assertEquals(106L, resp.requestId());
    }

    @Test
    public void unknownServiceRespondsServiceNotFound() {
        RpcRequestBody body = new RpcRequestBody();
        body.setServiceName("no.such.Service");
        body.setMethodName("go");
        body.setParameterTypes(new String[0]);
        body.setArguments(new Object[0]);
        writeInbound(Frame.request(HESSIAN.typeId(), 103L, HESSIAN.serialize(body)));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(ProtocolStatus.SERVICE_NOT_FOUND, resp.status());
        assertEquals(103L, resp.requestId());
        assertTrue(bodyOf(resp).getErrorMessage().contains("no.such.Service"));
    }

    @Test
    public void missingMethodRespondsMethodNotFound() {
        RpcRequestBody body = new RpcRequestBody();
        body.setServiceName(EchoService.class.getName());
        body.setMethodName("noSuchMethod");
        body.setParameterTypes(new String[]{EchoDTO.class.getName()});
        body.setArguments(new Object[]{new EchoDTO("x")});
        writeInbound(Frame.request(HESSIAN.typeId(), 104L, HESSIAN.serialize(body)));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(ProtocolStatus.METHOD_NOT_FOUND, resp.status());
    }

    @Test
    public void businessExceptionRespondsServerErrorWithDescription() {
        writeInbound(requestEcho("boom-now", 105L));
        Frame resp = readResponse();
        assertNotNull(resp);
        assertEquals(ProtocolStatus.SERVER_ERROR, resp.status());
        RpcResponseBody respBody = bodyOf(resp);
        assertNull(respBody.getValue());
        assertEquals("java.lang.IllegalStateException", respBody.getErrorClassName());
        assertTrue(respBody.getErrorMessage().contains("boom happened"));
    }

    /** Review Focus #3：流错位 → 关连接 */
    @Test
    public void protocolViolationClosesChannel() {
        ByteBuf garbage = Unpooled.buffer();
        garbage.writeShort(0x1234);
        garbage.writeBytes(new byte[18]);
        channel.writeInbound(garbage);
        assertFalse("protocol violation must close the channel", channel.isOpen());
        assertNull(readResponse());
    }

    /** I-1：结果序列化超限 MAX_BODY_LENGTH → 降级为空 body 的 SERIALIZATION_ERROR 帧，不写出超大 body */
    @Test
    public void oversizedResponseBodyDegradesToEmptySerializationErrorFrame() {
        final Serializer oversized = new Serializer() {
            @Override
            public byte typeId() {
                return 43;
            }

            @Override
            public byte[] serialize(Object obj) {
                return new byte[Frame.MAX_BODY_LENGTH + 1];
            }

            @Override
            public Object deserialize(byte[] bytes, Class<?> clazz) {
                return HESSIAN.deserialize(bytes, clazz);
            }
        };
        Map<String, Invoker> providers = new HashMap<String, Invoker>();
        providers.put(EchoService.class.getName(),
                new ReflectiveInvoker(EchoService.class, new EchoServiceImpl()));
        EmbeddedChannel local = new EmbeddedChannel(new FrameDecoder(), new FrameEncoder(),
                new ServerHandler(new SerializerRegistry().register(oversized), providers, DIRECT));
        try {
            RpcRequestBody body = new RpcRequestBody();
            body.setServiceName(EchoService.class.getName());
            body.setMethodName("echo");
            body.setParameterTypes(new String[]{EchoDTO.class.getName()});
            body.setArguments(new Object[]{new EchoDTO("big")});
            ByteBuf buf = Unpooled.buffer();
            FrameCodec.encode(Frame.request(oversized.typeId(), 107L, HESSIAN.serialize(body)), buf);
            local.writeInbound(buf);

            ByteBuf outbound = local.readOutbound();
            assertNotNull("超限也必须回帧（降级帧）", outbound);
            Frame resp = FrameCodec.decodeOne(outbound);
            assertEquals(Frame.TYPE_RESPONSE, resp.type());
            assertEquals(ProtocolStatus.SERIALIZATION_ERROR, resp.status());
            assertEquals(107L, resp.requestId());
            assertEquals("降级帧必须空 body", 0, resp.body().length);
        } finally {
            local.finishAndReleaseAll();
        }
    }

    /** 未知帧类型 → 关连接（与客户端 ResponseHandler 的同型分支对称） */
    @Test
    public void unknownFrameTypeClosesChannel() {
        // type=9 非法：Frame 工厂只产三种 type，这里手写头字节构造非法 type
        ByteBuf buf = Unpooled.buffer();
        buf.writeShort(Frame.MAGIC);
        buf.writeByte(Frame.VERSION);
        buf.writeByte(9);
        buf.writeByte(0);
        buf.writeByte(0);
        buf.writeShort(0);
        buf.writeLong(1L);
        buf.writeInt(0);
        channel.writeInbound(buf);
        assertFalse("unknown frame type must close the channel", channel.isOpen());
        assertNull(readResponse());
    }

    @Test
    public void twoRequestsPipelinedOnOneConnectionBothAnswered() {
        writeInbound(requestEcho("one", 200L));
        writeInbound(requestEcho("two", 201L));
        Frame first = readResponse();
        Frame second = readResponse();
        assertNotNull(first);
        assertNotNull(second);
        assertEquals(200L, first.requestId());
        assertEquals("echo:one", ((EchoDTO) bodyOf(first).getValue()).getMsg());
        assertEquals(201L, second.requestId());
        assertEquals("echo:two", ((EchoDTO) bodyOf(second).getValue()).getMsg());
    }

    /** READER_IDLE（服务端连续 SERVER_IDLE_SECONDS 无读）必须关连接——死连接回收唯一的执行点 */
    @Test
    public void readerIdleEventClosesConnection() {
        channel.pipeline().fireUserEventTriggered(new Object());
        assertTrue("非空闲事件不得关闭连接", channel.isOpen());
        channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);
        assertFalse("READER_IDLE 必须关闭连接", channel.isOpen());
    }

    /** 重复 start 必须显式失败，而非静默覆盖 boss/worker 泄漏上一组事件循环线程 */
    @Test
    public void doubleStartThrowsInsteadOfLeakingEventLoops() throws Exception {
        ServerSocket probe = new ServerSocket(0);
        int port = probe.getLocalPort();
        probe.close();
        RpcServer server = new RpcServer(port, new SerializerRegistry());
        server.start();
        try {
            server.start();
            fail("重复 start 应抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            // ok
        } finally {
            server.shutdown();
        }
    }

    /** M-1：bind 失败（端口被占）须释放已创建的 boss/worker 事件循环组，并原样重抛 */
    @Test
    public void bindFailureReleasesEventLoopsAndRethrows() throws Exception {
        ServerSocket blocker = new ServerSocket(0);
        RpcServer server = new RpcServer(blocker.getLocalPort(), new SerializerRegistry());
        try {
            server.start();
            fail("端口被占用时 start 应抛异常");
        } catch (Exception expected) {
            // bind 失败必须原样重抛（Netty 对 BindException 经 sync() sneaky-throw，仍是受检异常形态）
        } finally {
            blocker.close();
        }
        try {
            assertTrue("boss 必须已进入关闭流程", eventLoopGroup(server, "boss").isShuttingDown());
            assertTrue("worker 必须已进入关闭流程", eventLoopGroup(server, "worker").isShuttingDown());
        } finally {
            // 幂等清理：即使断言失败也不在测试里泄漏事件循环线程
            server.shutdown();
        }
    }

    private static EventLoopGroup eventLoopGroup(RpcServer server, String name) throws Exception {
        Field field = RpcServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return (EventLoopGroup) field.get(server);
    }

    /** 3.1.0 真异步：单业务线程可并发受理 2 个未完成 CompletableFuture 异步请求不阻塞，且乱序完成正确回包 */
    @Test
    public void singleBusinessThreadHandlesTwoConcurrentIncompleteAsyncRequestsWithoutBlocking() throws Exception {
        final CompletableFuture<Result> future1 = new CompletableFuture<Result>();
        final CompletableFuture<Result> future2 = new CompletableFuture<Result>();
        final CountDownLatch bothDispatched = new CountDownLatch(2);
        final AtomicInteger inFlight = new AtomicInteger();

        Invoker asyncInvoker = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return EchoService.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                EchoDTO dto = (EchoDTO) invocation.arguments()[0];
                bothDispatched.countDown();
                return "req1".equals(dto.getMsg()) ? future1 : future2;
            }
        };

        Map<String, Invoker> providers = new HashMap<String, Invoker>();
        providers.put(EchoService.class.getName(), asyncInvoker);
        ExecutorService singleThread = Executors.newSingleThreadExecutor();
        EmbeddedChannel local = new EmbeddedChannel(
                new FrameDecoder(), new FrameEncoder(),
                new ServerHandler(new SerializerRegistry().register(HESSIAN), providers, singleThread, inFlight, true));
        try {
            ByteBuf buf1 = Unpooled.buffer();
            FrameCodec.encode(requestEcho("req1", 301L), buf1);
            local.writeInbound(buf1);

            ByteBuf buf2 = Unpooled.buffer();
            FrameCodec.encode(requestEcho("req2", 302L), buf2);
            local.writeInbound(buf2);

            // 若 ServerHandler 仍调用 .get()，第 1 个请求会占死唯一业务线程，第 2 个请求绝无法进入 invoke()
            assertTrue("单业务线程必须不阻塞并发派发 2 个异步请求", bothDispatched.await(3, TimeUnit.SECONDS));
            assertEquals("两个异步请求尚未完成，inFlight 必须仍为 2", 2, inFlight.get());
            assertNull("异步未完成前不得回包", local.readOutbound());

            // 乱序完成：先结算 req2，再结算 req1
            future2.complete(DefaultResult.success(new EchoDTO("resp2")));
            future1.complete(DefaultResult.success(new EchoDTO("resp1")));
            local.runPendingTasks();

            ByteBuf out1 = local.readOutbound();
            ByteBuf out2 = local.readOutbound();
            assertNotNull(out1);
            assertNotNull(out2);
            Map<Long, String> responses = new HashMap<Long, String>();
            Frame f1 = FrameCodec.decodeOne(out1);
            Frame f2 = FrameCodec.decodeOne(out2);
            responses.put(f1.requestId(), ((EchoDTO) bodyOf(f1).getValue()).getMsg());
            responses.put(f2.requestId(), ((EchoDTO) bodyOf(f2).getValue()).getMsg());
            assertEquals("resp1", responses.get(301L));
            assertEquals("resp2", responses.get(302L));
            assertEquals("两个异步请求写回完成后 inFlight 必须归零", 0, inFlight.get());
        } finally {
            singleThread.shutdownNow();
            local.finishAndReleaseAll();
        }
    }

    /** 3.1.0 Deadline 过期感知：排队超时跳过业务执行并回 SERVER_ERROR；未超时则扣减剩余预算透传下游 */
    @Test
    public void queuedRequestExceedingDeadlineSkipsBusinessExecutionAndRespondsServerError() {
        final AtomicInteger invokeCalls = new AtomicInteger();
        final AtomicReference<Object> seenRemainingTimeout = new AtomicReference<Object>();
        final AtomicInteger inFlight = new AtomicInteger();
        Invoker spyInvoker = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return EchoService.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                invokeCalls.incrementAndGet();
                seenRemainingTimeout.set(invocation.attachments().get(RpcConstants.ATTACH_TIMEOUT));
                return CompletableFuture.completedFuture(DefaultResult.success(new EchoDTO("ok")));
            }
        };
        // 模拟业务线程池排队耗时 80ms
        Executor delayedExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                try {
                    Thread.sleep(80L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                command.run();
            }
        };

        Map<String, Invoker> providers = new HashMap<String, Invoker>();
        providers.put(EchoService.class.getName(), spyInvoker);
        EmbeddedChannel local = new EmbeddedChannel(
                new FrameDecoder(), new FrameEncoder(),
                new ServerHandler(new SerializerRegistry().register(HESSIAN), providers, delayedExecutor, inFlight, true));
        try {
            // 1) budget=30ms < queued=80ms → 跳过业务执行
            RpcRequestBody expiredBody = new RpcRequestBody();
            expiredBody.setServiceName(EchoService.class.getName());
            expiredBody.setMethodName("echo");
            expiredBody.setParameterTypes(new String[]{EchoDTO.class.getName()});
            expiredBody.setArguments(new Object[]{new EchoDTO("late")});
            Map<String, Object> expiredAttach = new HashMap<String, Object>();
            expiredAttach.put(RpcConstants.ATTACH_TIMEOUT, 30L);
            expiredBody.setAttachments(expiredAttach);

            ByteBuf buf = Unpooled.buffer();
            FrameCodec.encode(Frame.request(HESSIAN.typeId(), 401L, HESSIAN.serialize(expiredBody)), buf);
            local.writeInbound(buf);

            ByteBuf out = local.readOutbound();
            assertNotNull(out);
            Frame resp = FrameCodec.decodeOne(out);
            assertEquals(ProtocolStatus.SERVER_ERROR, resp.status());
            assertEquals(401L, resp.requestId());
            String errMsg = bodyOf(resp).getErrorMessage();
            assertTrue("错误消息应说明排队超时，实际: " + errMsg,
                    errMsg.contains("server deadline exceeded before execution:"));
            assertEquals("过期请求不得执行业务逻辑", 0, invokeCalls.get());
            assertEquals("过期丢弃必须归还 inFlight", 0, inFlight.get());

            // 2) budget=5000ms > queued=80ms → 执行业务且更新剩余预算
            RpcRequestBody validBody = new RpcRequestBody();
            validBody.setServiceName(EchoService.class.getName());
            validBody.setMethodName("echo");
            validBody.setParameterTypes(new String[]{EchoDTO.class.getName()});
            validBody.setArguments(new Object[]{new EchoDTO("ok")});
            Map<String, Object> validAttach = new HashMap<String, Object>();
            validAttach.put(RpcConstants.ATTACH_TIMEOUT, 5000L);
            validBody.setAttachments(validAttach);

            ByteBuf buf2 = Unpooled.buffer();
            FrameCodec.encode(Frame.request(HESSIAN.typeId(), 402L, HESSIAN.serialize(validBody)), buf2);
            local.writeInbound(buf2);

            ByteBuf out2 = local.readOutbound();
            assertNotNull(out2);
            Frame resp2 = FrameCodec.decodeOne(out2);
            assertEquals(ProtocolStatus.SUCCESS, resp2.status());
            assertEquals(1, invokeCalls.get());
            assertNotNull(seenRemainingTimeout.get());
            long remaining = ((Number) seenRemainingTimeout.get()).longValue();
            assertTrue("剩余预算应扣减排队时间 (0 < remaining < 5000)，实际: " + remaining,
                    remaining > 0L && remaining < 5000L);
            assertEquals(0, inFlight.get());
        } finally {
            local.finishAndReleaseAll();
        }
    }

    /** 3.1.0 Deadline 检查开关关闭时，即使排队超过 ATTACH_TIMEOUT 仍执行业务 */
    @Test
    public void deadlineCheckDisabledStillExecutesQueuedRequest() {
        final AtomicInteger invokeCalls = new AtomicInteger();
        Invoker spyInvoker = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return EchoService.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                invokeCalls.incrementAndGet();
                return CompletableFuture.completedFuture(DefaultResult.success(new EchoDTO("ok")));
            }
        };
        Executor delayedExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                command.run();
            }
        };
        Map<String, Invoker> providers = new HashMap<String, Invoker>();
        providers.put(EchoService.class.getName(), spyInvoker);
        EmbeddedChannel local = new EmbeddedChannel(
                new FrameDecoder(), new FrameEncoder(),
                new ServerHandler(new SerializerRegistry().register(HESSIAN), providers, delayedExecutor,
                        new AtomicInteger(), false));
        try {
            RpcRequestBody body = new RpcRequestBody();
            body.setServiceName(EchoService.class.getName());
            body.setMethodName("echo");
            body.setParameterTypes(new String[]{EchoDTO.class.getName()});
            body.setArguments(new Object[]{new EchoDTO("ok")});
            Map<String, Object> attach = new HashMap<String, Object>();
            attach.put(RpcConstants.ATTACH_TIMEOUT, 20L);
            body.setAttachments(attach);

            ByteBuf buf = Unpooled.buffer();
            FrameCodec.encode(Frame.request(HESSIAN.typeId(), 403L, HESSIAN.serialize(body)), buf);
            local.writeInbound(buf);

            Frame resp = FrameCodec.decodeOne((ByteBuf) local.readOutbound());
            assertEquals(ProtocolStatus.SUCCESS, resp.status());
            assertEquals(1, invokeCalls.get());
        } finally {
            local.finishAndReleaseAll();
        }
    }

    /** 3.1.0 Provider FilterChain：无论 addFilter/setFilters 在 register 前后调用，均按顺序生效且不重复包裹 */
    @Test
    public void rpcServerAddFilterAndSetFiltersApplyInOrderRegardlessOfRegisterTiming() throws Exception {
        ServerSocket probe = new ServerSocket(0);
        int port = probe.getLocalPort();
        probe.close();

        final List<String> trace = new CopyOnWriteArrayList<String>();
        Filter filterA = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                trace.add("A-before");
                return next.invoke(invocation).whenComplete((r, t) -> trace.add("A-after"));
            }
        };
        Filter filterB = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                trace.add("B-before");
                return next.invoke(invocation).whenComplete((r, t) -> trace.add("B-after"));
            }
        };
        Filter filterC = new Filter() {
            @Override
            public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
                trace.add("C-before");
                return next.invoke(invocation).whenComplete((r, t) -> trace.add("C-after"));
            }
        };
        Invoker target = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return EchoService.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                trace.add("target");
                return CompletableFuture.completedFuture(DefaultResult.success(new EchoDTO("filtered")));
            }
        };

        SerializerRegistry registry = new SerializerRegistry().register(HESSIAN);
        RpcServer server = new RpcServer(port, registry);
        // 先 register 再 addFilter(A) 再 addFilter(B)
        server.register("svc.before", target);
        server.addFilter(filterA).addFilter(filterB);
        // 再在 addFilter 之后 register 第二个服务
        server.register("svc.after", target);
        server.start();

        NettyTransport transport = new NettyTransport(HESSIAN);
        try {
            // 验证 register 在 addFilter 之前
            Map<String, Object> attach = new HashMap<String, Object>();
            attach.put(RpcConstants.ATTACH_ADDRESS, "127.0.0.1:" + port);
            attach.put(RpcConstants.ATTACH_TIMEOUT, 5000L);
            Result r1 = new RemoteInvoker(transport, EchoService.class).invoke(
                    new GenericInvocation("svc.before", "echo",
                            new Class<?>[]{EchoDTO.class}, new Object[]{new EchoDTO("1")}, attach))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(Status.SUCCESS, r1.status());
            assertEquals(Arrays.asList("A-before", "B-before", "target", "B-after", "A-after"), trace);

            // 验证 register 在 addFilter 之后
            trace.clear();
            Result r2 = new RemoteInvoker(transport, EchoService.class).invoke(
                    new GenericInvocation("svc.after", "echo",
                            new Class<?>[]{EchoDTO.class}, new Object[]{new EchoDTO("2")}, attach))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(Status.SUCCESS, r2.status());
            assertEquals(Arrays.asList("A-before", "B-before", "target", "B-after", "A-after"), trace);

            // 验证 setFilters 含 null 元素时整体拒绝，且不破坏已生效的 Filter 链
            try {
                server.setFilters(Arrays.asList(filterC, null));
                fail("setFilters 含 null 元素应抛 IllegalArgumentException");
            } catch (IllegalArgumentException expected) {
                // 预期
            }
            trace.clear();
            Result rAfterInvalid = new RemoteInvoker(transport, EchoService.class).invoke(
                    new GenericInvocation("svc.after", "echo",
                            new Class<?>[]{EchoDTO.class}, new Object[]{new EchoDTO("2b")}, attach))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(Status.SUCCESS, rAfterInvalid.status());
            assertEquals("无效 setFilters 不得破坏既有 filter 配置",
                    Arrays.asList("A-before", "B-before", "target", "B-after", "A-after"), trace);

            // 验证 setFilters 替换全部 Filter 且不叠加旧链
            trace.clear();
            server.setFilters(Collections.singletonList(filterC));
            // start() 之后动态 register 也应自动套用当前 FilterChain
            server.register("svc.dynamic", target);
            Result r3 = new RemoteInvoker(transport, EchoService.class).invoke(
                    new GenericInvocation("svc.dynamic", "echo",
                            new Class<?>[]{EchoDTO.class}, new Object[]{new EchoDTO("3")}, attach))
                    .get(5, TimeUnit.SECONDS);
            assertEquals(Status.SUCCESS, r3.status());
            assertEquals(Arrays.asList("C-before", "target", "C-after"), trace);
        } finally {
            transport.shutdown();
            server.shutdown();
        }
    }
}
