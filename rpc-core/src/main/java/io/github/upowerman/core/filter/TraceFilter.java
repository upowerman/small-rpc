package io.github.upowerman.core.filter;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.context.RpcContext;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.result.Result;
import org.slf4j.MDC;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 消费端上下文与 Trace 透传 Filter：
 * <ol>
 *   <li>{@code traceId} 继承优先级：{@code invocation.attachments()[traceId]} &gt;
 *       {@link RpcContext#getTraceId()} &gt; {@code MDC.get("traceId")} &gt; 新 UUID；</li>
 *   <li>将 {@link RpcContext#getAttachments()} 中非系统保留键合入 {@code invocation.attachments()}
 *       （不覆盖 invocation 已有键，且排除 {@code rpc.address} / {@code rpc.timeout} / {@code traceId}）；</li>
 *   <li>合并后立即 {@link RpcContext#clearAttachments()} 清理消费端单次调用临时附件，
 *       保留 {@code traceId} 供同线程多跳调用继承。</li>
 * </ol>
 */
public class TraceFilter implements Filter {

    @Override
    public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
        Map<String, Object> attachments = invocation.attachments();
        RpcContext ctx = RpcContext.peek();
        if (attachments != null) {
            Object existingTrace = attachments.get(RpcConstants.ATTACH_TRACE_ID);
            String traceId = asNonEmptyString(existingTrace);
            if (traceId == null && ctx != null) {
                traceId = asNonEmptyString(ctx.getTraceId());
            }
            if (traceId == null) {
                traceId = asNonEmptyString(MDC.get(RpcConstants.ATTACH_TRACE_ID));
            }
            if (traceId == null) {
                traceId = UUID.randomUUID().toString();
            }
            if (asNonEmptyString(existingTrace) == null) {
                attachments.put(RpcConstants.ATTACH_TRACE_ID, traceId);
            }
        }

        if (ctx != null) {
            Map<String, Object> ctxAttachments = ctx.getAttachments();
            if (!ctxAttachments.isEmpty()) {
                if (attachments != null) {
                    for (Map.Entry<String, Object> entry : ctxAttachments.entrySet()) {
                        String key = entry.getKey();
                        if (isReservedKey(key)) {
                            continue;
                        }
                        if (!attachments.containsKey(key)) {
                            attachments.put(key, entry.getValue());
                        }
                    }
                }
                ctx.clearAttachments();
            }
        }
        return next.invoke(invocation);
    }

    private static String asNonEmptyString(Object value) {
        if (value == null) {
            return null;
        }
        String str = String.valueOf(value);
        return str.trim().isEmpty() ? null : str;
    }

    private static boolean isReservedKey(String key) {
        return RpcConstants.ATTACH_ADDRESS.equals(key)
                || RpcConstants.ATTACH_TIMEOUT.equals(key)
                || RpcConstants.ATTACH_TRACE_ID.equals(key);
    }
}
