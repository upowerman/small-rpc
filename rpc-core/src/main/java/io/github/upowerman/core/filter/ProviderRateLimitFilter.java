package io.github.upowerman.core.filter;

import io.github.upowerman.core.governance.RateLimitRule;
import io.github.upowerman.core.governance.RateLimiter;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.exception.RpcException;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;

/**
 * 服务端限流 Filter：速率闸门（RateLimiter SPI）+ 并发闸门（每资源 Semaphore）。
 * <p>
 * 与消费端 {@link RateLimitFilter} 的关键差异：
 * <ul>
 *   <li>拒绝计数记入 {@link RpcMetrics#provider()}；</li>
 *   <li>拒绝结果统一返回 {@link Status#SERVER_ERROR}，保持传输协议线状态码向后兼容；</li>
 *   <li>{@code maxConcurrent < 0} 在构造阶段抛出 {@link IllegalArgumentException}。</li>
 * </ul>
 */
public class ProviderRateLimitFilter implements Filter {

    private final RateLimiter limiter;
    private final RateLimitRule rule;
    private final int maxConcurrent;
    private final ConcurrentMap<String, Semaphore> semaphores = new ConcurrentHashMap<String, Semaphore>();

    public ProviderRateLimitFilter(RateLimiter limiter, RateLimitRule rule, int maxConcurrent) {
        if (maxConcurrent < 0) {
            throw new IllegalArgumentException("max-concurrent must be >= 0: " + maxConcurrent);
        }
        this.limiter = limiter;
        this.rule = rule;
        this.maxConcurrent = maxConcurrent;
    }

    @Override
    public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
        final String resource = invocation.serviceName() + "#" + invocation.methodName();
        if (limiter != null && rule != null && !limiter.tryAcquire(resource, rule)) {
            RpcMetrics.provider().recordRejection(resource, "rate-limit");
            return CompletableFuture.completedFuture(DefaultResult.failure(Status.SERVER_ERROR,
                    new RpcException("provider rate limited for " + resource)));
        }
        if (maxConcurrent <= 0) {
            return next.invoke(invocation);
        }
        Semaphore semaphore = semaphores.computeIfAbsent(resource, k -> new Semaphore(maxConcurrent));
        if (!semaphore.tryAcquire()) {
            RpcMetrics.provider().recordRejection(resource, "concurrent-limit");
            return CompletableFuture.completedFuture(DefaultResult.failure(Status.SERVER_ERROR,
                    new RpcException("provider concurrent limit reached for " + resource)));
        }
        CompletableFuture<Result> future;
        try {
            future = next.invoke(invocation);
        } catch (Throwable t) {
            // 下游同步抛出时 future 不存在，whenComplete 挂不上——此处必须释放防许可永久泄漏
            semaphore.release();
            throw t;
        }
        if (future == null) {
            semaphore.release();
            return null;
        }
        return future.whenComplete((result, error) -> semaphore.release());
    }
}
