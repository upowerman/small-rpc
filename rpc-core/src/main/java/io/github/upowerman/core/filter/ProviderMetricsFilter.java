package io.github.upowerman.core.filter;

import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;

import java.util.concurrent.CompletableFuture;

/**
 * 服务端调用指标 Filter：按 {@code service#method} 维度统计调用量、成败与 RT 到
 * {@link RpcMetrics#provider()}，与消费端 {@link MetricsFilter} 统计口径隔离。
 * <p>
 * 同时覆盖下游异步完成（{@code whenComplete}）与同步抛异常路径（记录失败后原样重抛）。
 */
public class ProviderMetricsFilter implements Filter {

    private final RpcMetrics metrics = RpcMetrics.provider();

    @Override
    public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
        final String key = invocation.serviceName() + "#" + invocation.methodName();
        final long startNanos = System.nanoTime();
        CompletableFuture<Result> future;
        try {
            future = next.invoke(invocation);
        } catch (Throwable t) {
            metrics.record(key, false, System.nanoTime() - startNanos);
            throw t;
        }
        if (future == null) {
            metrics.record(key, false, System.nanoTime() - startNanos);
            return null;
        }
        return future.whenComplete((result, error) -> {
            boolean success = error == null && result != null && result.status() == Status.SUCCESS;
            metrics.record(key, success, System.nanoTime() - startNanos);
        });
    }
}
