package io.github.upowerman.core.transport;

import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.exception.RpcException;
import io.netty.channel.Channel;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * in-flight 请求表：requestId(long, AtomicLong 生成) → Entry(CompletableFuture, Channel)。
 * 取代 1.x 的 RpcFutureResponse(wait/notify) 与 String requestId。
 * <p>
 * 本表拥有 in-flight 条目的生命周期：注册时可附带一个超时，超时未完成会
 * 自动移除表项并以 TIMEOUT 结果完成 future，确保超时调用不会永久滞留
 * （含完整的 RpcRequest 参数图）。{@code timeoutMillis <= 0} 表示不设超时，
 * 仅供明确知情的调用方使用，链路兜底层一律以正值调用。
 * <p>
 * 3.1.0 维护 {@code channelRequests} 索引：连接断开时 {@link #failChannel} 可按 Channel
 * 精确批量结算该连接上的全部在途请求为 NETWORK_ERROR，并立即释放 inFlight 容量。
 */
public class PendingRequests {

    private static final class Entry {
        final CompletableFuture<Result> future;
        final Channel channel;

        Entry(CompletableFuture<Result> future, Channel channel) {
            this.future = future;
            this.channel = channel;
        }
    }

    private static final ScheduledThreadPoolExecutor TIMEOUT_SCHEDULER =
            new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
                private final AtomicInteger counter = new AtomicInteger();

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "small-rpc-pending-" + counter.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            });

    static {
        TIMEOUT_SCHEDULER.setRemoveOnCancelPolicy(true);
    }

    private final ConcurrentMap<Long, Entry> pending = new ConcurrentHashMap<Long, Entry>();
    private final ConcurrentMap<Channel, Set<Long>> channelRequests = new ConcurrentHashMap<Channel, Set<Long>>();
    private final AtomicLong idGenerator = new AtomicLong();
    private final AtomicInteger inFlight = new AtomicInteger();
    /** 在途请求上限；0 = 不限（兼容旧行为） */
    private final int maxInFlight;

    public PendingRequests() {
        this(0);
    }

    public PendingRequests(int maxInFlight) {
        if (maxInFlight < 0) {
            throw new IllegalArgumentException("max-in-flight must be >= 0: " + maxInFlight);
        }
        this.maxInFlight = maxInFlight;
    }

    public long nextRequestId() {
        return idGenerator.incrementAndGet();
    }

    public CompletableFuture<Result> register(long requestId) {
        return register(requestId, 0L, null);
    }

    /**
     * 注册 in-flight 条目。{@code timeoutMillis > 0} 时另行调度一个超时任务：
     * 到期若仍未完成，则移除表项并以 TIMEOUT 结果完成 future。
     * 条目一旦正常（完成/失败）或超时完成，定时任务即被取消。
     */
    public CompletableFuture<Result> register(long requestId, long timeoutMillis) {
        return register(requestId, timeoutMillis, null);
    }

    /**
     * 注册与指定 {@link Channel} 关联的 in-flight 条目，用于断连时按连接批量快速失败。
     * 若入表后检测到连接已失活，立即以 NETWORK_ERROR 结算，防止与 channelInactive 竞态产生孤儿条目。
     */
    public CompletableFuture<Result> register(long requestId, long timeoutMillis, Channel channel) {
        final CompletableFuture<Result> future = new CompletableFuture<Result>();
        if (maxInFlight > 0 && !tryReserveInFlight()) {
            // 客户端在途背压（3.0 治理）：CAS 原子硬上限快速失败，不写表、不调度超时任务
            future.complete(DefaultResult.failure(Status.CLIENT_BUSY,
                    new RpcException("client busy: in-flight requests reached " + maxInFlight)));
            return future;
        }
        Entry prev = pending.put(requestId, new Entry(future, channel));
        if (prev != null && prev.channel != null) {
            detachChannel(prev.channel, requestId);
        }
        if (maxInFlight > 0 && prev != null) {
            // 重复 requestId 覆盖时不增加净表项数，退还本次多预占的计数
            inFlight.decrementAndGet();
        } else if (maxInFlight == 0 && prev == null) {
            inFlight.incrementAndGet();
        }
        if (channel != null) {
            channelRequests.compute(channel, (k, set) -> {
                Set<Long> ids = set != null ? set : ConcurrentHashMap.newKeySet();
                ids.add(requestId);
                return ids;
            });
            if (!channel.isActive()) {
                complete(requestId, DefaultResult.failure(Status.NETWORK_ERROR,
                        new RpcException("connection inactive: " + channel.remoteAddress())));
                return future;
            }
        }
        if (timeoutMillis > 0 && !future.isDone()) {
            final ScheduledFuture<?> task = TIMEOUT_SCHEDULER.schedule(() ->
                    completeEntry(requestId, DefaultResult.failure(Status.TIMEOUT,
                            new RpcException("request " + requestId + " timed out after " + timeoutMillis + "ms"))),
                    timeoutMillis, TimeUnit.MILLISECONDS);
            // future 已结算（完成/失败/超时）即取消定时任务
            future.whenComplete((r, t) -> task.cancel(false));
        }
        return future;
    }

    private boolean tryReserveInFlight() {
        while (true) {
            int current = inFlight.get();
            if (current >= maxInFlight) {
                return false;
            }
            if (inFlight.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /** 完成请求并移除表项；未知 requestId 静默忽略（响应迟到/请求已超时移除） */
    public void complete(long requestId, Result result) {
        completeEntry(requestId, result);
    }

    private boolean completeEntry(long requestId, Result result) {
        Entry entry = pending.remove(requestId);
        if (entry == null) {
            return false;
        }
        inFlight.decrementAndGet();
        detachChannel(entry.channel, requestId);
        entry.future.complete(result);
        return true;
    }

    public void remove(long requestId) {
        Entry entry = pending.remove(requestId);
        if (entry != null) {
            inFlight.decrementAndGet();
            detachChannel(entry.channel, requestId);
        }
    }

    /**
     * 断连快速失败：按 Channel 结算该连接上全部在途请求为 NETWORK_ERROR，
     * 返回实际通过 {@link #complete} 结算的条目数，确保 inFlight 精准扣减且绝不重复扣减。
     */
    public int failChannel(Channel channel, Throwable cause) {
        if (channel == null) {
            return 0;
        }
        Set<Long> ids = channelRequests.remove(channel);
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int failed = 0;
        for (Long id : ids) {
            if (completeEntry(id, DefaultResult.failure(Status.NETWORK_ERROR,
                    new RpcException("connection closed: " + channel.remoteAddress(), cause)))) {
                failed++;
            }
        }
        return failed;
    }

    private void detachChannel(final Channel channel, final long requestId) {
        if (channel == null) {
            return;
        }
        channelRequests.computeIfPresent(channel, (k, ids) -> {
            ids.remove(requestId);
            return (ids.isEmpty() && !channel.isActive()) ? null : ids;
        });
    }

    public int size() {
        return pending.size();
    }
}
