package io.github.upowerman.core.context;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 轻量级 ThreadLocal 调用上下文：在同线程内承载 {@code traceId}、业务隐式参数（attachments）
 * 以及服务端入站调用截止时间（{@code deadlineNanos}）。
 * <p>
 * 生命周期约定：
 * <ul>
 *   <li>消费端隐式参数通过 {@link #setAttachment(String, Object)} 设置，经 {@code TraceFilter}
 *       合入本次调用后立即 {@link #clearAttachments()}，避免污染同线程后续调用；{@code traceId}
 *       保持不变以支持同线程多跳调用继承；</li>
 *   <li>服务端入口（{@code ProviderTraceFilter}）与跨线程透传通过 {@link #snapshot()} /
 *       {@link #restore(Snapshot)} 保护现场；</li>
 *   <li>{@link #clear()} 与 {@link #restore(Snapshot) restore(null)} 均执行
 *       {@link ThreadLocal#remove()}，杜绝线程池复用下的内存与上下文泄漏。</li>
 * </ul>
 */
public final class RpcContext {

    private static final ThreadLocal<RpcContext> LOCAL = new ThreadLocal<RpcContext>();

    private String traceId;
    private final Map<String, Object> attachments = new HashMap<String, Object>();
    private boolean deadlineSet;
    private long deadlineNanos;

    private RpcContext() {
    }

    /** 获取当前线程上下文（若尚未绑定则懒创建并绑定到当前线程） */
    public static RpcContext getContext() {
        RpcContext ctx = LOCAL.get();
        if (ctx == null) {
            ctx = new RpcContext();
            LOCAL.set(ctx);
        }
        return ctx;
    }

    /** 读取当前线程已绑定的上下文；未绑定时返回 null（不触发 ThreadLocal 写入） */
    public static RpcContext peek() {
        return LOCAL.get();
    }

    /** 清理当前线程上下文，执行 {@link ThreadLocal#remove()} */
    public static void clear() {
        LOCAL.remove();
    }

    /**
     * 捕获当前线程上下文的不可变快照；当前线程未绑定上下文时返回 {@code null}。
     * 搭配 {@link #restore(Snapshot)} 用于服务端线程隔离或异步跨线程透传。
     */
    public static Snapshot snapshot() {
        RpcContext ctx = LOCAL.get();
        if (ctx == null) {
            return null;
        }
        Map<String, Object> copiedAttachments = ctx.attachments.isEmpty()
                ? Collections.<String, Object>emptyMap()
                : Collections.unmodifiableMap(new HashMap<String, Object>(ctx.attachments));
        return new Snapshot(ctx.traceId, copiedAttachments, ctx.deadlineSet, ctx.deadlineNanos);
    }

    /**
     * 将当前线程上下文恢复为指定快照；传入 {@code null} 时执行 {@link ThreadLocal#remove()}。
     */
    public static void restore(Snapshot snapshot) {
        if (snapshot == null) {
            LOCAL.remove();
            return;
        }
        RpcContext ctx = new RpcContext();
        ctx.traceId = snapshot.traceId;
        if (!snapshot.attachments.isEmpty()) {
            ctx.attachments.putAll(snapshot.attachments);
        }
        ctx.deadlineSet = snapshot.deadlineSet;
        ctx.deadlineNanos = snapshot.deadlineNanos;
        LOCAL.set(ctx);
    }

    public String getTraceId() {
        return traceId;
    }

    public RpcContext setTraceId(String traceId) {
        this.traceId = traceId;
        return this;
    }

    public RpcContext setAttachment(String key, Object value) {
        if (key == null) {
            return this;
        }
        if (value == null) {
            attachments.remove(key);
        } else {
            attachments.put(key, value);
        }
        return this;
    }

    public Object getAttachment(String key) {
        if (key == null) {
            return null;
        }
        return attachments.get(key);
    }

    /** 返回当前隐式参数的只读快照视图 */
    public Map<String, Object> getAttachments() {
        if (attachments.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new HashMap<String, Object>(attachments));
    }

    /** 仅清空隐式参数，保留 {@code traceId} 与 {@code deadlineNanos} */
    public void clearAttachments() {
        attachments.clear();
    }

    /** 设置本次调用截止时间（基于 {@link System#nanoTime()} 单调时钟） */
    public RpcContext setDeadlineNanos(long deadlineNanos) {
        this.deadlineNanos = deadlineNanos;
        this.deadlineSet = true;
        return this;
    }

    /** 返回设置的截止时间纳秒值；未设置时为 0L */
    public long getDeadlineNanos() {
        return deadlineNanos;
    }

    /**
     * 返回距截止时间的剩余毫秒数：
     * <ul>
     *   <li>未设置 deadline 返回 {@code -1L}；</li>
     *   <li>已超过截止时间返回 {@code 0L}；</li>
     *   <li>否则返回非负剩余毫秒数。</li>
     * </ul>
     */
    public long getRemainingTimeoutMillis() {
        if (!deadlineSet) {
            return -1L;
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        return remainingNanos / 1_000_000L;
    }

    /** 线程上下文不可变快照 */
    public static final class Snapshot {
        private final String traceId;
        private final Map<String, Object> attachments;
        private final boolean deadlineSet;
        private final long deadlineNanos;

        Snapshot(String traceId, Map<String, Object> attachments,
                 boolean deadlineSet, long deadlineNanos) {
            this.traceId = traceId;
            this.attachments = attachments;
            this.deadlineSet = deadlineSet;
            this.deadlineNanos = deadlineNanos;
        }
    }
}
