package io.github.upowerman.core.filter;

import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.metrics.RpcMetrics;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Results;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.exception.RpcException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 降级 Filter（3.0 治理）：下游非 SUCCESS 或链路异常 → 调用 fallback 实例的同名方法兜底。
 * 异步方法天然适配——fallback 实现同一接口，future 签名方法的返回值在此解包。
 * 成功路径直接在当前线程透传，失败兜底派发至独立守护线程池以免阻塞 Netty EventLoop / 重试线程；
 * fallback 自身失败：状态沿用原失败（throwable 分支 NETWORK_ERROR），原异常进 suppressed，不计 degraded。
 */
public class FallbackFilter implements Filter {

    private static final ThreadPoolExecutor FALLBACK_EXECUTOR = createFallbackExecutor();

    private final Object fallbackInstance;
    private final ConcurrentMap<MethodKey, Method> methodCache = new ConcurrentHashMap<MethodKey, Method>();

    public FallbackFilter(Object fallbackInstance) {
        this.fallbackInstance = fallbackInstance;
    }

    private static ThreadPoolExecutor createFallbackExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                4, 16, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(256),
                new ThreadFactory() {
                    private final AtomicInteger counter = new AtomicInteger();

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "small-rpc-fallback-" + counter.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    @Override
    public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
        final CompletableFuture<Result> downstream = new CompletableFuture<Result>();
        final CompletableFuture<Result> nextFuture;
        try {
            nextFuture = next.invoke(invocation);
        } catch (Throwable t) {
            dispatchFallback(next, invocation, null, t, downstream);
            return downstream;
        }
        nextFuture.whenComplete((result, error) -> {
            if (error == null && result != null && result.status() == Status.SUCCESS) {
                downstream.complete(result);
                return;
            }
            dispatchFallback(next, invocation, result, error, downstream);
        });
        return downstream;
    }

    private void dispatchFallback(Invoker next, Invocation invocation,
                                  Result result, Throwable error,
                                  CompletableFuture<Result> downstream) {
        final Status originalStatus = error == null && result != null
                ? result.status() : Status.NETWORK_ERROR;
        final RpcException original = toOriginalException(result, error);
        final String resource = invocation.serviceName() + "#" + invocation.methodName();
        try {
            FALLBACK_EXECUTOR.execute(() -> invokeFallback(
                    next.interfaceClass(), invocation, resource, originalStatus, original, downstream));
        } catch (Throwable t) {
            downstream.complete(fallbackFailure(resource, originalStatus, original, t));
        }
    }

    private void invokeFallback(Class<?> interfaceClass, Invocation invocation, String resource,
                                Status originalStatus, RpcException original,
                                CompletableFuture<Result> downstream) {
        try {
            Object value = resolveMethod(interfaceClass, invocation)
                    .invoke(fallbackInstance, invocation.arguments());
            if (value instanceof CompletableFuture) {
                ((CompletableFuture<?>) value).whenComplete((v, ft) -> {
                    if (ft != null) {
                        downstream.complete(fallbackFailure(resource, originalStatus, original, ft));
                    } else {
                        RpcMetrics.getInstance().recordDegraded(resource);
                        downstream.complete(DefaultResult.success(v));
                    }
                });
            } else {
                RpcMetrics.getInstance().recordDegraded(resource);
                downstream.complete(DefaultResult.success(value));
            }
        } catch (Throwable t) {
            downstream.complete(fallbackFailure(resource, originalStatus, original, t));
        }
    }

    /** 优先通过业务接口查找方法，避免非 public 实现类（如包级私有/匿名类）触发反射访问受限 */
    private Method resolveMethod(Class<?> interfaceClass, Invocation invocation) throws NoSuchMethodException {
        MethodKey key = new MethodKey(invocation.methodName(), invocation.parameterTypes());
        Method cached = methodCache.get(key);
        if (cached != null) {
            return cached;
        }
        Class<?> targetClass = interfaceClass != null
                && interfaceClass.isAssignableFrom(fallbackInstance.getClass())
                ? interfaceClass : fallbackInstance.getClass();
        Method method = targetClass.getMethod(invocation.methodName(), invocation.parameterTypes());
        methodCache.putIfAbsent(key, method);
        return method;
    }

    private static RpcException toOriginalException(Result result, Throwable error) {
        if (error != null) {
            Throwable unwrapped = error instanceof CompletionException && error.getCause() != null
                    ? error.getCause() : error;
            return unwrapped instanceof RpcException ? (RpcException) unwrapped : new RpcException(unwrapped);
        }
        return result != null ? Results.toRpcException(result)
                : new RpcException("rpc call failed with null result");
    }

    private static Result fallbackFailure(String resource, Status status,
                                          RpcException original, Throwable fallbackError) {
        Throwable cause = fallbackError;
        while ((cause instanceof InvocationTargetException || cause instanceof CompletionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        RpcException ex = new RpcException("fallback invocation failed for " + resource, cause);
        ex.addSuppressed(original);
        return DefaultResult.failure(status, ex);
    }

    private static final class MethodKey {
        private final String name;
        private final Class<?>[] parameterTypes;
        private final int hash;

        MethodKey(String name, Class<?>[] parameterTypes) {
            this.name = name;
            this.parameterTypes = parameterTypes == null ? new Class<?>[0] : parameterTypes;
            this.hash = 31 * name.hashCode() + Arrays.hashCode(this.parameterTypes);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof MethodKey)) {
                return false;
            }
            MethodKey that = (MethodKey) o;
            return name.equals(that.name) && Arrays.equals(parameterTypes, that.parameterTypes);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
