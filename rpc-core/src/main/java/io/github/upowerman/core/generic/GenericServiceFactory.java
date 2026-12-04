package io.github.upowerman.core.generic;

import io.github.upowerman.core.cluster.FailoverClusterInvoker;
import io.github.upowerman.core.directory.CachingServiceDirectory;
import io.github.upowerman.core.directory.ServiceDirectory;
import io.github.upowerman.core.filter.CircuitBreakerFilter;
import io.github.upowerman.core.filter.Filter;
import io.github.upowerman.core.filter.FilterChain;
import io.github.upowerman.core.filter.MetricsFilter;
import io.github.upowerman.core.filter.RateLimitFilter;
import io.github.upowerman.core.filter.TraceFilter;
import io.github.upowerman.core.governance.CircuitBreaker;
import io.github.upowerman.core.governance.CircuitBreakerRule;
import io.github.upowerman.core.governance.RateLimitRule;
import io.github.upowerman.core.governance.RateLimiter;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.invoker.RemoteInvoker;
import io.github.upowerman.core.loadbalance.LoadBalancer;
import io.github.upowerman.core.registry.Registry;
import io.github.upowerman.core.spi.SpiLoader;
import io.github.upowerman.core.transport.Transport;

import java.util.ArrayList;
import java.util.List;

/**
 * 泛化调用装配工厂（C7）：组装与 {@code @RpcReference} 完全一致的消费端链路——
 * TraceFilter → MetricsFilter → [RateLimitFilter] → [CircuitBreakerFilter]
 * → FailoverClusterInvoker → CachingServiceDirectory（懒订阅，按调用到的
 * 服务名建立）→ SPI LoadBalancer → RemoteInvoker（无接口 Class）。
 */
public final class GenericServiceFactory {

    private GenericServiceFactory() {
    }

    /** 缺省参数版：重试 1 次、超时 3000ms、SPI 默认负载均衡（治理关闭） */
    public static GenericService create(Transport transport, Registry registry) {
        return create(transport, registry, "", 1, 3000L);
    }

    /**
     * @param loadBalanceName 负载均衡 SPI 名；空 = 接口 {@code @Spi} 默认扩展
     * @param retries         失败重试次数
     * @param timeoutMillis   单次调用超时（deadline 预算）
     */
    public static GenericService create(Transport transport, Registry registry,
                                        String loadBalanceName, int retries, long timeoutMillis) {
        return create(transport, registry, loadBalanceName, retries, timeoutMillis, null, null, 0);
    }

    /**
     * 带治理配置版（3.0.1）：使泛化调用与 {@code @RpcReference} 共用一致的限流与熔断策略。
     *
     * @param circuitBreakerRule 熔断规则；null = 不挂载熔断 Filter
     * @param rateLimitRule      速率限流规则；null = 不限速
     * @param maxConcurrent      每资源并发上限；0 = 不限并发；负值抛 IllegalArgumentException
     */
    public static GenericService create(Transport transport, Registry registry,
                                        String loadBalanceName, int retries, long timeoutMillis,
                                        CircuitBreakerRule circuitBreakerRule,
                                        RateLimitRule rateLimitRule, int maxConcurrent) {
        return create(transport, registry, loadBalanceName, retries, timeoutMillis,
                circuitBreakerRule, rateLimitRule, maxConcurrent, null);
    }

    /**
     * 完整配置版（3.1.0）：支持注入自定义消费端 Filter 列表，链路顺序固定为：
     * {@code Trace → Metrics → [customFilters] → RateLimit → CircuitBreaker → Failover}。
     *
     * @param circuitBreakerRule 熔断规则；null = 不挂载熔断 Filter
     * @param rateLimitRule      速率限流规则；null = 不限速
     * @param maxConcurrent      每资源并发上限；0 = 不限并发；负值抛 IllegalArgumentException
     * @param customFilters      自定义 Filter 列表；可为 null 或空
     */
    public static GenericService create(Transport transport, Registry registry,
                                        String loadBalanceName, int retries, long timeoutMillis,
                                        CircuitBreakerRule circuitBreakerRule,
                                        RateLimitRule rateLimitRule, int maxConcurrent,
                                        List<Filter> customFilters) {
        if (maxConcurrent < 0) {
            throw new IllegalArgumentException("max-concurrent must be >= 0: " + maxConcurrent);
        }
        ServiceDirectory directory = new CachingServiceDirectory(registry);
        LoadBalancer loadBalancer = (loadBalanceName == null || loadBalanceName.trim().isEmpty())
                ? SpiLoader.of(LoadBalancer.class).getDefaultExtension()
                : SpiLoader.of(LoadBalancer.class).getExtension(loadBalanceName.trim());
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                directory, loadBalancer, new RemoteInvoker(transport, null), retries, timeoutMillis);
        List<Filter> filters = new ArrayList<Filter>();
        filters.add(new TraceFilter());
        filters.add(new MetricsFilter());
        if (customFilters != null && !customFilters.isEmpty()) {
            for (Filter customFilter : customFilters) {
                if (customFilter != null) {
                    filters.add(customFilter);
                }
            }
        }
        if (rateLimitRule != null || maxConcurrent > 0) {
            RateLimiter limiter = rateLimitRule == null ? null
                    : SpiLoader.of(RateLimiter.class).getDefaultExtension();
            filters.add(new RateLimitFilter(limiter, rateLimitRule, maxConcurrent));
        }
        if (circuitBreakerRule != null) {
            CircuitBreaker breaker = SpiLoader.of(CircuitBreaker.class).getDefaultExtension();
            filters.add(new CircuitBreakerFilter(breaker, circuitBreakerRule, timeoutMillis));
        }
        Invoker chainHead = FilterChain.build(filters, cluster);
        return new DefaultGenericService(directory, chainHead, timeoutMillis);
    }
}
