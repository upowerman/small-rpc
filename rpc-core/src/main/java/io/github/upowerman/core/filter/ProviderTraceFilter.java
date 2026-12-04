package io.github.upowerman.core.filter;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.context.RpcContext;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.result.Result;
import org.slf4j.MDC;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 服务端入站上下文与 MDC 绑定 Filter：
 * <ol>
 *   <li>进入前保存当前线程 {@link RpcContext.Snapshot} 与原 {@code MDC.get("traceId")}；</li>
 *   <li>从 {@code invocation.attachments()} 绑定 {@code traceId}（同步写入 {@link RpcContext} 与 MDC）、
 *       业务隐式参数（排除系统保留键）以及正数 {@code rpc.timeout} 换算后的 {@code deadlineNanos}；</li>
 *   <li>在 {@code finally} 中严格恢复 {@link RpcContext} 与 MDC（原值为 null 时执行 remove），
 *       杜绝业务线程池复用场景下的上下文与 MDC 泄漏。</li>
 * </ol>
 */
public class ProviderTraceFilter implements Filter {

    @Override
    public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
        RpcContext.Snapshot prevContext = RpcContext.snapshot();
        String prevMdcTraceId = MDC.get(RpcConstants.ATTACH_TRACE_ID);
        try {
            RpcContext.clear();
            Map<String, Object> attachments = invocation.attachments();
            if (attachments != null && !attachments.isEmpty()) {
                RpcContext ctx = RpcContext.getContext();
                String traceId = asNonEmptyString(attachments.get(RpcConstants.ATTACH_TRACE_ID));
                if (traceId != null) {
                    ctx.setTraceId(traceId);
                    MDC.put(RpcConstants.ATTACH_TRACE_ID, traceId);
                } else {
                    MDC.remove(RpcConstants.ATTACH_TRACE_ID);
                }

                long timeoutMs = parsePositiveLong(attachments.get(RpcConstants.ATTACH_TIMEOUT));
                if (timeoutMs > 0L) {
                    ctx.setDeadlineNanos(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
                }

                for (Map.Entry<String, Object> entry : attachments.entrySet()) {
                    String key = entry.getKey();
                    if (isReservedKey(key)) {
                        continue;
                    }
                    ctx.setAttachment(key, entry.getValue());
                }
            } else {
                MDC.remove(RpcConstants.ATTACH_TRACE_ID);
            }
            return next.invoke(invocation);
        } finally {
            RpcContext.restore(prevContext);
            if (prevMdcTraceId == null) {
                MDC.remove(RpcConstants.ATTACH_TRACE_ID);
            } else {
                MDC.put(RpcConstants.ATTACH_TRACE_ID, prevMdcTraceId);
            }
        }
    }

    private static String asNonEmptyString(Object value) {
        if (value == null) {
            return null;
        }
        String str = String.valueOf(value);
        return str.trim().isEmpty() ? null : str;
    }

    private static long parsePositiveLong(Object value) {
        if (value instanceof Number) {
            long num = ((Number) value).longValue();
            return num > 0L ? num : -1L;
        }
        if (value instanceof String) {
            try {
                long num = Long.parseLong(((String) value).trim());
                return num > 0L ? num : -1L;
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    private static boolean isReservedKey(String key) {
        return RpcConstants.ATTACH_ADDRESS.equals(key)
                || RpcConstants.ATTACH_TIMEOUT.equals(key)
                || RpcConstants.ATTACH_TRACE_ID.equals(key);
    }
}
