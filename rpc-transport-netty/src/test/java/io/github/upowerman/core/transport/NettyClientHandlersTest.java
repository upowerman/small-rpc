package io.github.upowerman.core.transport;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.protocol.Frame;
import io.github.upowerman.core.protocol.FrameCodec;
import io.github.upowerman.core.protocol.FrameDecoder;
import io.github.upowerman.core.protocol.FrameEncoder;
import io.github.upowerman.core.protocol.ProtocolStatus;
import io.github.upowerman.core.protocol.RpcRequestBody;
import io.github.upowerman.core.protocol.RpcResponseBody;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.core.serialize.HessianSerializer;
import io.github.upowerman.core.serialize.Serializer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.IdleStateEvent;
import org.junit.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NettyClientHandlersTest {

    private static final Serializer HESSIAN = new HessianSerializer();

    private static final long TIMEOUT_MILLIS = 30000L;

    private static Invocation invocation() {
        Map<String, Object> attachments = new HashMap<String, Object>();
        attachments.put(RpcConstants.ATTACH_ADDRESS, "127.0.0.1:7080");
        return new GenericInvocation("com.test.EchoService", "echo",
                new Class<?>[]{String.class}, new Object[]{"world"}, attachments);
    }

    private static EmbeddedChannel responseChannel(PendingRequests pending) {
        return new EmbeddedChannel(new FrameDecoder(), new FrameEncoder(),
                new ResponseHandler(pending, HESSIAN));
    }

    private static void writeInbound(EmbeddedChannel channel, Frame frame) {
        ByteBuf buf = Unpooled.buffer();
        FrameCodec.encode(frame, buf);
        channel.writeInbound(buf);
    }

    private static Frame readOutbound(EmbeddedChannel channel) {
        ByteBuf outbound = channel.readOutbound();
        return outbound == null ? null : FrameCodec.decodeOne(outbound);
    }

    // ---------- NettyConnection ----------

    @Test
    public void requestWritesRequestFrameCarryingInvocation() {
        EmbeddedChannel channel = new EmbeddedChannel(new FrameDecoder(), new FrameEncoder());
        PendingRequests pending = new PendingRequests();
        NettyConnection connection = new NettyConnection(channel, pending, HESSIAN, TIMEOUT_MILLIS, "127.0.0.1:7080");

        CompletableFuture<Result> future = connection.request(invocation());
        Frame sent = readOutbound(channel);
        assertNotNull(sent);
        assertEquals(Frame.TYPE_REQUEST, sent.type());
        assertEquals(HESSIAN.typeId(), sent.codec());
        assertTrue("requestId must be a positive long", sent.requestId() > 0L);
        assertFalse("request must stay in flight until answered", future.isDone());
        assertEquals(1, pending.size());

        RpcRequestBody body = (RpcRequestBody) HESSIAN.deserialize(sent.body(), RpcRequestBody.class);
        assertEquals("com.test.EchoService", body.getServiceName());
        assertEquals("echo", body.getMethodName());
        assertEquals("java.lang.String", body.getParameterTypes()[0]);
        assertEquals("world", body.getArguments()[0]);
        assertEquals("127.0.0.1:7080", body.getAttachments().get(RpcConstants.ATTACH_ADDRESS));

        // 清理：应答以结算 in-flight 条目
        pending.complete(sent.requestId(), DefaultResult.success("ok"));
        channel.finishAndReleaseAll();
    }

    @Test
    public void serializationFailureSettlesAsSerializationErrorAndEvictsPending() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new FrameDecoder(), new FrameEncoder());
        PendingRequests pending = new PendingRequests();
        Serializer broken = new Serializer() {
            @Override
            public byte typeId() {
                return 42;
            }

            @Override
            public byte[] serialize(Object obj) {
                throw new IllegalStateException("cannot serialize");
            }

            @Override
            public Object deserialize(byte[] bytes, Class<?> clazz) {
                throw new IllegalStateException("cannot deserialize");
            }
        };
        NettyConnection connection = new NettyConnection(channel, pending, broken, TIMEOUT_MILLIS, "127.0.0.1:7080");

        Result result = connection.request(invocation()).get(1, TimeUnit.SECONDS);

        assertEquals(Status.SERIALIZATION_ERROR, result.status());
        assertEquals(0, pending.size());
        assertNull("nothing must be written when the request cannot be encoded", readOutbound(channel));
        channel.finishAndReleaseAll();
    }

    /** I-1：请求 body 超 Frame.MAX_BODY_LENGTH → 本地以 SERIALIZATION_ERROR 结算，不写出任何字节 */
    @Test
    public void oversizedRequestBodySettlesAsSerializationErrorWithoutWrite() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new FrameDecoder(), new FrameEncoder());
        PendingRequests pending = new PendingRequests();
        Serializer oversized = new Serializer() {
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
                throw new IllegalStateException("not expected in this test");
            }
        };
        NettyConnection connection = new NettyConnection(channel, pending, oversized, TIMEOUT_MILLIS, "127.0.0.1:7080");

        Result result = connection.request(invocation()).get(1, TimeUnit.SECONDS);

        assertEquals(Status.SERIALIZATION_ERROR, result.status());
        assertTrue("诊断信息必须指明请求过大", result.exception().getMessage().contains("too large"));
        assertEquals("超限请求必须当场驱逐 in-flight 条目", 0, pending.size());
        assertNull("超限请求不得写出任何字节", readOutbound(channel));
        channel.finishAndReleaseAll();
    }

    @Test
    public void sendFailureSettlesAsNetworkErrorAndEvictsPending() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new FrameDecoder(), new FrameEncoder());
        PendingRequests pending = new PendingRequests();
        NettyConnection connection = new NettyConnection(channel, pending, HESSIAN, TIMEOUT_MILLIS, "127.0.0.1:7080");
        channel.close();

        Result result = connection.request(invocation()).get(1, TimeUnit.SECONDS);

        assertEquals(Status.NETWORK_ERROR, result.status());
        assertEquals(0, pending.size());
    }

    // ---------- ResponseHandler ----------

    @Test
    public void successResponseCompletesMatchingPendingRequest() throws Exception {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);
        long requestId = pending.nextRequestId();
        CompletableFuture<Result> future = pending.register(requestId);

        RpcResponseBody body = new RpcResponseBody();
        body.setValue("echo:world");
        writeInbound(channel, Frame.response(HESSIAN.typeId(), ProtocolStatus.SUCCESS, requestId,
                HESSIAN.serialize(body)));

        assertEquals("echo:world", future.get(1, TimeUnit.SECONDS).value());
        assertEquals(0, pending.size());
        channel.finishAndReleaseAll();
    }

    @Test
    public void responseForUnknownRequestIdIsIgnored() {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);

        RpcResponseBody body = new RpcResponseBody();
        body.setValue("late");
        writeInbound(channel, Frame.response(HESSIAN.typeId(), ProtocolStatus.SUCCESS, 999L,
                HESSIAN.serialize(body)));

        assertEquals(0, pending.size());
        assertTrue(channel.isOpen());
        channel.finishAndReleaseAll();
    }

    @Test
    public void errorStatusMapsBackToResultStatusWithRebuiltException() throws Exception {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);
        long requestId = pending.nextRequestId();
        CompletableFuture<Result> future = pending.register(requestId);

        RpcResponseBody body = new RpcResponseBody();
        body.setErrorClassName("java.lang.IllegalStateException");
        body.setErrorMessage("boom happened");
        writeInbound(channel, Frame.response(HESSIAN.typeId(), ProtocolStatus.SERVER_ERROR, requestId,
                HESSIAN.serialize(body)));

        Result result = future.get(1, TimeUnit.SECONDS);
        assertEquals(Status.SERVER_ERROR, result.status());
        assertNotNull(result.exception());
        assertTrue(result.exception().getMessage().contains("boom happened"));
        assertTrue(result.exception().getMessage().contains("java.lang.IllegalStateException"));
        channel.finishAndReleaseAll();
    }

    @Test
    public void corruptResponseBodySettlesAsSerializationError() throws Exception {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);
        long requestId = pending.nextRequestId();
        CompletableFuture<Result> future = pending.register(requestId);

        writeInbound(channel, Frame.response(HESSIAN.typeId(), ProtocolStatus.SUCCESS, requestId,
                new byte[]{1, 2, 3}));

        assertEquals(Status.SERIALIZATION_ERROR, future.get(1, TimeUnit.SECONDS).status());
        channel.finishAndReleaseAll();
    }

    @Test
    public void unknownStatusByteSettlesAsSerializationError() throws Exception {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);
        long requestId = pending.nextRequestId();
        CompletableFuture<Result> future = pending.register(requestId);

        RpcResponseBody body = new RpcResponseBody();
        body.setValue("ok");
        writeInbound(channel, Frame.response(HESSIAN.typeId(), (byte) 99, requestId,
                HESSIAN.serialize(body)));

        assertEquals(Status.SERIALIZATION_ERROR, future.get(1, TimeUnit.SECONDS).status());
        channel.finishAndReleaseAll();
    }

    @Test
    public void heartbeatResponseIsIgnoredWithoutSideEffects() {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);

        writeInbound(channel, Frame.heartbeat(1L));

        assertEquals(0, pending.size());
        assertNull(channel.readOutbound());
        assertTrue(channel.isOpen());
        channel.finishAndReleaseAll();
    }

    @Test
    public void unknownFrameTypeClosesChannel() {
        PendingRequests pending = new PendingRequests();
        EmbeddedChannel channel = responseChannel(pending);

        // type=9 非法：Frame 工厂只产三种 type，这里直接编码非法 type 字节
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
        channel.finishAndReleaseAll();
    }

    // ---------- HeartbeatTrigger ----------

    @Test
    public void writeIdleEventTriggersHeartbeatFrame() {
        EmbeddedChannel channel = new EmbeddedChannel(new FrameEncoder(), new HeartbeatTrigger());

        // Netty 4.1 的 IdleStateEvent(IdleState, boolean) 构造器是 protected，
        // 首次写空闲事件的公开等价物即 FIRST_WRITER_IDLE_STATE_EVENT
        channel.pipeline().fireUserEventTriggered(IdleStateEvent.FIRST_WRITER_IDLE_STATE_EVENT);

        Frame heartbeat = readOutbound(channel);
        assertNotNull("write-idle must emit a heartbeat frame", heartbeat);
        assertEquals(Frame.TYPE_HEARTBEAT, heartbeat.type());
        assertEquals(0, heartbeat.body().length);
        assertTrue("write-idle must keep channel open", channel.isOpen());
        channel.finishAndReleaseAll();
    }

    @Test
    public void readIdleEventClosesHalfOpenChannelAndFailsInFlightRequests() throws Exception {
        PendingRequests pending = new PendingRequests(2);
        final AtomicInteger inactiveCallbacks = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel(
                new FrameDecoder(),
                new FrameEncoder(),
                new ResponseHandler(pending, HESSIAN, new Runnable() {
                    @Override
                    public void run() {
                        inactiveCallbacks.incrementAndGet();
                    }
                }),
                new HeartbeatTrigger());

        CompletableFuture<Result> inFlight = pending.register(pending.nextRequestId(), 30_000, channel);
        assertFalse(inFlight.isDone());

        // 触发客户端读空闲：HeartbeatTrigger 关连接 → ResponseHandler.channelInactive 触发 failChannel + onInactive
        channel.pipeline().fireUserEventTriggered(IdleStateEvent.FIRST_READER_IDLE_STATE_EVENT);

        assertFalse("READER_IDLE 必须关闭半开连接", channel.isOpen());
        assertNull("READER_IDLE 不应发心跳帧", readOutbound(channel));
        assertEquals(1, inactiveCallbacks.get());
        assertTrue("在途请求必须随断连立即结算", inFlight.isDone());
        assertEquals(Status.NETWORK_ERROR, inFlight.get(1, TimeUnit.SECONDS).status());
        assertEquals(0, pending.size());
        channel.finishAndReleaseAll();
    }

    @Test
    public void channelInactiveFailsOnlyItsOwnChannelAndReleasesCapacity() throws Exception {
        PendingRequests pending = new PendingRequests(2);
        final AtomicInteger inactiveCallbacks = new AtomicInteger();
        EmbeddedChannel channelA = new EmbeddedChannel(
                new FrameDecoder(),
                new FrameEncoder(),
                new ResponseHandler(pending, HESSIAN, new Runnable() {
                    @Override
                    public void run() {
                        inactiveCallbacks.incrementAndGet();
                    }
                }));
        EmbeddedChannel channelB = responseChannel(pending);
        try {
            CompletableFuture<Result> fA = pending.register(pending.nextRequestId(), 30_000, channelA);
            long idB = pending.nextRequestId();
            CompletableFuture<Result> fB = pending.register(idB, 30_000, channelB);

            // 容量已满（2/2）
            assertEquals(Status.CLIENT_BUSY,
                    pending.register(pending.nextRequestId(), 30_000, channelB).get(1, TimeUnit.SECONDS).status());

            // 关闭 channelA：fA 快速失败且释放 1 个容量，fB 不受影响
            channelA.close();
            assertEquals(Status.NETWORK_ERROR, fA.get(1, TimeUnit.SECONDS).status());
            assertEquals(1, inactiveCallbacks.get());
            assertFalse("断连 A 不得影响连接 B", fB.isDone());
            assertEquals(1, pending.size());

            // 释放出的 1 个名额可立即被连接 B 使用
            long idB2 = pending.nextRequestId();
            CompletableFuture<Result> fB2 = pending.register(idB2, 30_000, channelB);
            assertFalse(fB2.isDone());
            assertEquals(2, pending.size());

            pending.complete(idB, DefaultResult.success("b1"));
            pending.complete(idB2, DefaultResult.success("b2"));
            assertEquals(0, pending.size());
        } finally {
            channelA.finishAndReleaseAll();
            channelB.finishAndReleaseAll();
        }
    }

    @Test
    public void exceptionCaughtFailsInFlightWithCauseAndClosesChannel() throws Exception {
        PendingRequests pending = new PendingRequests(1);
        final AtomicInteger inactiveCallbacks = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel(
                new FrameDecoder(),
                new FrameEncoder(),
                new ResponseHandler(pending, HESSIAN, new Runnable() {
                    @Override
                    public void run() {
                        inactiveCallbacks.incrementAndGet();
                    }
                }));
        EmbeddedChannel other = new EmbeddedChannel();
        try {
            CompletableFuture<Result> future = pending.register(pending.nextRequestId(), 30_000, channel);
            IOException cause = new IOException("connection reset by peer");
            channel.pipeline().fireExceptionCaught(cause);

            assertFalse("exceptionCaught 必须关闭连接", channel.isOpen());
            assertEquals(1, inactiveCallbacks.get());
            Result result = future.get(1, TimeUnit.SECONDS);
            assertEquals(Status.NETWORK_ERROR, result.status());
            assertEquals(cause, result.exception().getCause());
            assertEquals(0, pending.size());

            // 确认 exceptionCaught + channelInactive 不会重复扣减 inFlight
            long id2 = pending.nextRequestId();
            CompletableFuture<Result> f2 = pending.register(id2, 30_000, other);
            assertFalse(f2.isDone());
            assertEquals(Status.CLIENT_BUSY,
                    pending.register(pending.nextRequestId(), 30_000, other).get(1, TimeUnit.SECONDS).status());
            pending.complete(id2, DefaultResult.success("ok"));
        } finally {
            channel.finishAndReleaseAll();
            other.finishAndReleaseAll();
        }
    }
}
