package io.github.upowerman.core.server;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.protocol.Frame;
import io.github.upowerman.core.protocol.ProtocolStatus;
import io.github.upowerman.core.protocol.RpcRequestBody;
import io.github.upowerman.core.protocol.RpcResponseBody;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.core.serialize.Serializer;
import io.github.upowerman.core.serialize.SerializerRegistry;
import io.github.upowerman.exception.RpcException;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.concurrent.GenericFutureListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 服务端帧处理器：REQUEST → 业务线程池（反序列化 → Deadline 校验 → 异步 Invoker → 序列化）→ RESPONSE；
 * HEARTBEAT 立即回显；未知 type 关连接。业务处理不占用 I/O 线程，且真异步执行不阻塞业务线程。
 * <p>
 * 一切失败都以状态码回帧，不抛裸异常：未知 codec / 反序列化失败 / 类型不符 →
 * SERIALIZATION_ERROR，无 provider → SERVICE_NOT_FOUND，排队超时 / Invoker 侧失败按 Result 状态映射。
 */
public class ServerHandler extends SimpleChannelInboundHandler<Frame> {

    private static final Logger logger = LoggerFactory.getLogger(ServerHandler.class);

    private final SerializerRegistry serializers;
    private final Map<String, Invoker> providers;
    private final Executor businessExecutor;
    private final AtomicInteger inFlight;
    private final boolean deadlineCheckEnabled;

    public ServerHandler(SerializerRegistry serializers, Map<String, Invoker> providers,
                         Executor businessExecutor) {
        this(serializers, providers, businessExecutor, null, true);
    }

    public ServerHandler(SerializerRegistry serializers, Map<String, Invoker> providers,
                         Executor businessExecutor, AtomicInteger inFlight,
                         boolean deadlineCheckEnabled) {
        this.serializers = serializers;
        this.providers = providers;
        this.businessExecutor = businessExecutor;
        this.inFlight = inFlight;
        this.deadlineCheckEnabled = deadlineCheckEnabled;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, final Frame frame) {
        if (frame.type() == Frame.TYPE_HEARTBEAT) {
            ctx.writeAndFlush(Frame.heartbeat(frame.requestId()));
            return;
        }
        if (frame.type() != Frame.TYPE_REQUEST) {
            ctx.close();
            return;
        }
        final Channel channel = ctx.channel();
        final long receivedNanos = System.nanoTime();
        if (inFlight != null) {
            inFlight.incrementAndGet();
        }
        final AtomicBoolean completed = new AtomicBoolean(false);
        final Runnable markDone = new Runnable() {
            @Override
            public void run() {
                if (completed.compareAndSet(false, true) && inFlight != null) {
                    inFlight.decrementAndGet();
                }
            }
        };
        try {
            businessExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    handleRequest(channel, frame, receivedNanos, markDone);
                }
            });
        } catch (Throwable t) {
            markDone.run();
            throw t;
        }
    }

    private void handleRequest(final Channel channel, final Frame frame,
                               long receivedNanos, final Runnable markDone) {
        boolean markDoneDelegated = false;
        try {
            final Serializer serializer = serializers.find(frame.codec());
            if (serializer == null) {
                // codec 是无符号字节：以 & 0xFF 渲染，与 fromCode 的诊断口径一致
                finishWithWrite(writeError(channel, frame, ProtocolStatus.SERIALIZATION_ERROR,
                        "unknown codec: " + (frame.codec() & 0xFF), null), markDone);
                markDoneDelegated = true;
                return;
            }
            RpcRequestBody body;
            try {
                // 委托的 Hessian 反序列化忽略 clazz，转型即类型防线（ClassCastException 在此被捕获）
                body = (RpcRequestBody) serializer.deserialize(frame.body(), RpcRequestBody.class);
            } catch (Exception e) {
                finishWithWrite(writeError(channel, frame, ProtocolStatus.SERIALIZATION_ERROR,
                        "cannot read request body", e), markDone);
                markDoneDelegated = true;
                return;
            }
            Invoker invoker = providers.get(body.getServiceName());
            if (invoker == null) {
                finishWithWrite(writeError(channel, frame, ProtocolStatus.SERVICE_NOT_FOUND,
                        "no provider for " + body.getServiceName(), null), markDone);
                markDoneDelegated = true;
                return;
            }
            Invocation invocation;
            try {
                invocation = toInvocation(body);
            } catch (Exception e) {
                finishWithWrite(writeError(channel, frame, ProtocolStatus.SERVER_ERROR,
                        "server failed to invoke", e), markDone);
                markDoneDelegated = true;
                return;
            }

            if (deadlineCheckEnabled) {
                long budget = resolveTimeoutBudget(invocation);
                if (budget > 0L) {
                    long queuedMillis = Math.max(0L, (System.nanoTime() - receivedNanos) / 1_000_000L);
                    if (queuedMillis >= budget) {
                        finishWithWrite(writeError(channel, frame, ProtocolStatus.SERVER_ERROR,
                                "server deadline exceeded before execution: queued=" + queuedMillis
                                        + "ms, budget=" + budget + "ms", null), markDone);
                        markDoneDelegated = true;
                        return;
                    }
                    invocation.attachments().put(RpcConstants.ATTACH_TIMEOUT, budget - queuedMillis);
                }
            }

            CompletableFuture<Result> future;
            try {
                future = invoker.invoke(invocation);
            } catch (Throwable t) {
                finishWithWrite(writeError(channel, frame, ProtocolStatus.SERVER_ERROR,
                        "server failed to invoke", t), markDone);
                markDoneDelegated = true;
                return;
            }
            if (future == null) {
                finishWithWrite(writeError(channel, frame, ProtocolStatus.SERVER_ERROR,
                        "server failed to invoke: invoker returned null future", null), markDone);
                markDoneDelegated = true;
                return;
            }

            future.whenComplete((result, error) -> {
                boolean delegated = false;
                try {
                    ChannelFuture writeFuture;
                    if (error != null) {
                        Throwable cause = error instanceof CompletionException && error.getCause() != null
                                ? error.getCause() : error;
                        writeFuture = writeError(channel, frame, ProtocolStatus.SERVER_ERROR,
                                "server failed to invoke", cause);
                    } else if (result == null) {
                        writeFuture = writeError(channel, frame, ProtocolStatus.SERVER_ERROR,
                                "server failed to invoke: null result", null);
                    } else {
                        writeFuture = writeResult(channel, frame, serializer, result);
                    }
                    finishWithWrite(writeFuture, markDone);
                    delegated = true;
                } catch (Throwable t) {
                    logger.warn("server failed to write response (requestId={}): {}",
                            frame.requestId(), t.toString());
                } finally {
                    if (!delegated) {
                        markDone.run();
                    }
                }
            });
            markDoneDelegated = true;
        } finally {
            if (!markDoneDelegated) {
                markDone.run();
            }
        }
    }

    private static long resolveTimeoutBudget(Invocation invocation) {
        Map<String, Object> attachments = invocation.attachments();
        if (attachments == null) {
            return 0L;
        }
        Object timeout = attachments.get(RpcConstants.ATTACH_TIMEOUT);
        if (timeout instanceof Number) {
            long value = ((Number) timeout).longValue();
            return value > 0L ? value : 0L;
        }
        return 0L;
    }

    private static void finishWithWrite(ChannelFuture writeFuture, final Runnable markDone) {
        if (writeFuture == null) {
            markDone.run();
            return;
        }
        writeFuture.addListener(new GenericFutureListener<ChannelFuture>() {
            @Override
            public void operationComplete(ChannelFuture future) {
                markDone.run();
            }
        });
    }

    private ChannelFuture writeResult(Channel channel, Frame frame, Serializer serializer, Result result) {
        byte status;
        try {
            status = ProtocolStatus.toCode(result.status());
        } catch (IllegalArgumentException e) {
            // 调用方本地态（TIMEOUT 等）不应出现在服务端；兜底按 SERVER_ERROR 回
            status = ProtocolStatus.SERVER_ERROR;
        }
        RpcResponseBody body = new RpcResponseBody();
        if (result.status() == Status.SUCCESS) {
            body.setValue(result.value());
        } else {
            Throwable error = result.exception();
            body.setErrorClassName(error == null ? RpcException.class.getName() : error.getClass().getName());
            body.setErrorMessage(error == null ? String.valueOf(result.status()) : error.getMessage());
        }
        return writeBody(channel, frame, serializer, status, body);
    }

    private ChannelFuture writeError(Channel channel, Frame frame, byte status, String message, Throwable cause) {
        RpcResponseBody body = new RpcResponseBody();
        body.setErrorClassName(RpcException.class.getName());
        body.setErrorMessage(cause == null ? message : message + ": " + cause);
        return writeBody(channel, frame, serializers.find(frame.codec()), status, body);
    }

    private ChannelFuture writeBody(Channel channel, Frame frame, Serializer serializer, byte status,
                                    RpcResponseBody body) {
        byte[] bytes;
        try {
            bytes = serializer == null ? new byte[0] : serializer.serialize(body);
        } catch (Exception e) {
            // 降级回帧对调用方仍可结算，但根因必须留痕——静默吞掉等于让对端每次面对空 body 猜谜
            logger.warn("serialize response body failed (requestId={}): {}",
                    frame.requestId(), e.toString());
            return writeDegradedFrame(channel, frame);
        }
        if (bytes.length > Frame.MAX_BODY_LENGTH) {
            // encode 侧对称守卫：写出超限 body 会被对端 FrameDecoder 拒帧并关连接，同走降级出口
            return writeDegradedFrame(channel, frame);
        }
        return channel.writeAndFlush(Frame.response(frame.codec(), status, frame.requestId(), bytes));
    }

    /** 结果本体序列化失败或超限 MAX_BODY_LENGTH：降级为空 body 的 SERIALIZATION_ERROR 帧，调用方仍能结算 */
    private ChannelFuture writeDegradedFrame(Channel channel, Frame frame) {
        return channel.writeAndFlush(Frame.response(frame.codec(), ProtocolStatus.SERIALIZATION_ERROR,
                frame.requestId(), new byte[0]));
    }

    private static Invocation toInvocation(RpcRequestBody body) throws ClassNotFoundException {
        String[] typeNames = body.getParameterTypes();
        Class<?>[] types = new Class<?>[typeNames == null ? 0 : typeNames.length];
        for (int i = 0; i < types.length; i++) {
            types[i] = Class.forName(typeNames[i]);
        }
        Map<String, Object> attachments = body.getAttachments();
        Map<String, Object> mutableAttachments = attachments == null
                ? new HashMap<String, Object>()
                : new HashMap<String, Object>(attachments);
        return new GenericInvocation(body.getServiceName(), body.getMethodName(), types,
                body.getArguments() == null ? new Object[0] : body.getArguments(),
                mutableAttachments);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        // READER_IDLE = 连续 SERVER_IDLE_SECONDS 无读事件：对端已死（心跳保活失灵），回收半开连接。
        // IdleStateHandler 只发事件不关连接，这里是死连接回收唯一的执行点。
        if (evt instanceof IdleStateEvent && ((IdleStateEvent) evt).state() == IdleState.READER_IDLE) {
            logger.warn("rpc2 server closes idle connection: {} (no read for {}s)",
                    ctx.channel().remoteAddress(), RpcConstants.SERVER_IDLE_SECONDS);
            ctx.close();
        } else {
            super.userEventTriggered(ctx, evt);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.warn("server channel error, close: {}", cause.toString());
        ctx.close();
    }
}
