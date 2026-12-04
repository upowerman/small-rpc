package io.github.upowerman.core.filter;

import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.spi.SpiLoader;
import org.junit.Test;

import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class FilterSpiTest {

    @RpcFilter
    static class DefaultAnnotatedFilter implements Filter {
        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            return next.invoke(invocation);
        }
    }

    @RpcFilter(side = RpcFilter.Side.BOTH, order = -10)
    static class CustomAnnotatedFilter implements Filter {
        @Override
        public CompletableFuture<Result> invoke(Invoker next, Invocation invocation) {
            return next.invoke(invocation);
        }

        @Override
        public int order() {
            return -10;
        }
    }

    @Test
    public void builtInFiltersAreRegisteredInSpi() {
        SpiLoader<Filter> loader = SpiLoader.of(Filter.class);
        Set<String> supported = loader.getSupportedExtensions();
        assertTrue(supported.contains("trace"));
        assertTrue(supported.contains("metrics"));
        assertTrue(supported.contains("provider-trace"));
        assertTrue(supported.contains("provider-metrics"));

        Filter trace = loader.getExtension("trace");
        Filter metrics = loader.getExtension("metrics");
        Filter providerTrace = loader.getExtension("provider-trace");
        Filter providerMetrics = loader.getExtension("provider-metrics");

        assertTrue(trace instanceof TraceFilter);
        assertTrue(metrics instanceof MetricsFilter);
        assertTrue(providerTrace instanceof ProviderTraceFilter);
        assertTrue(providerMetrics instanceof ProviderMetricsFilter);

        assertSame("SPI 扩展应为单例", trace, loader.getExtension("trace"));
        assertSame("SPI 扩展应为单例", providerTrace, loader.getExtension("provider-trace"));
    }

    @Test
    public void filterRemainsFunctionalInterfaceWithDefaultOrderZero() {
        Filter lambdaFilter = (next, invocation) -> next.invoke(invocation);
        assertEquals(0, lambdaFilter.order());

        Invoker terminal = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                return CompletableFuture.completedFuture(DefaultResult.success("lambda-ok"));
            }
        };
        Result result = lambdaFilter.invoke(terminal,
                new GenericInvocation("svc", "m", new Class<?>[0], new Object[0],
                        new HashMap<String, Object>())).join();
        assertEquals("lambda-ok", result.value());
    }

    @Test
    public void rpcFilterAnnotationDefaultsAndCustomAttributes() {
        RpcFilter defaultAnno = DefaultAnnotatedFilter.class.getAnnotation(RpcFilter.class);
        assertNotNull(defaultAnno);
        assertEquals(RpcFilter.Side.CONSUMER, defaultAnno.side());
        assertEquals(0, defaultAnno.order());
        assertEquals(0, new DefaultAnnotatedFilter().order());

        RpcFilter customAnno = CustomAnnotatedFilter.class.getAnnotation(RpcFilter.class);
        assertNotNull(customAnno);
        assertEquals(RpcFilter.Side.BOTH, customAnno.side());
        assertEquals(-10, customAnno.order());
        assertEquals(-10, new CustomAnnotatedFilter().order());

        // 确保 Side 枚举三值完整
        assertEquals(3, RpcFilter.Side.values().length);
        assertNotNull(RpcFilter.Side.valueOf("CONSUMER"));
        assertNotNull(RpcFilter.Side.valueOf("PROVIDER"));
        assertNotNull(RpcFilter.Side.valueOf("BOTH"));
    }
}
