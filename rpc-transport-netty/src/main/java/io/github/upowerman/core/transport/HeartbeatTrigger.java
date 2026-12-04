package io.github.upowerman.core.transport;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.protocol.Frame;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 客户端双向心跳探活：
 * <ul>
 *   <li>{@link IdleState#WRITER_IDLE}：发送心跳帧（协议一等公民，type=HEARTBEAT，无 body）；</li>
 *   <li>{@link IdleState#READER_IDLE}：连续 3 倍心跳周期无读事件（含对端心跳回显），判定半开死连接并关闭，
 *       触发 {@link ResponseHandler#channelInactive} 快速失败该连接上的在途请求。</li>
 * </ul>
 */
class HeartbeatTrigger extends ChannelDuplexHandler {

    private static final Logger logger = LoggerFactory.getLogger(HeartbeatTrigger.class);

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            IdleState state = ((IdleStateEvent) evt).state();
            if (state == IdleState.WRITER_IDLE) {
                ctx.writeAndFlush(Frame.heartbeat(0L));
            } else if (state == IdleState.READER_IDLE) {
                logger.warn("rpc2 client closes idle connection: {} (no read for {}s)",
                        ctx.channel().remoteAddress(), RpcConstants.CLIENT_READ_IDLE_SECONDS);
                ctx.close();
            } else {
                super.userEventTriggered(ctx, evt);
            }
        } else {
            super.userEventTriggered(ctx, evt);
        }
    }
}
