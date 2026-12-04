package io.github.upowerman.spring;

import io.github.upowerman.annotation.RpcReference;
import io.github.upowerman.core.directory.ServiceInstance;
import io.github.upowerman.core.provider.ReflectiveInvoker;
import io.github.upowerman.core.registry.Registry;
import io.github.upowerman.core.registry.ServiceListener;
import io.github.upowerman.core.transport.InMemoryTransport;
import io.github.upowerman.exception.RpcException;
import org.junit.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** fallback 注解解析与链路装配：反射实例化 / Spring bean 优先 / 类型校验大声失败 */
public class ReferenceFallbackTest {

    public interface EchoService {
        String echo(String msg);
    }

    public static class FlakyEcho implements EchoService {
        @Override public String echo(String msg) {
            throw new IllegalStateException("always down");
        }
    }

    public static class EchoFallback implements EchoService {
        final String tag;

        public EchoFallback() {
            this.tag = "reflective";
        }

        public EchoFallback(String tag) {
            this.tag = tag;
        }

        @Override public String echo(String msg) {
            return tag + ":" + msg;
        }
    }

    public static class ConsumerBean {
        @RpcReference(fallback = EchoFallback.class)
        public EchoService echoService;
    }

    private ReferenceBeanPostProcessor processor(boolean withBean) {
        InMemoryTransport transport = new InMemoryTransport();
        transport.register("127.0.0.1:7080", new ReflectiveInvoker(EchoService.class, new FlakyEcho()));
        if (withBean) {
            DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
            beanFactory.registerSingleton("echoFallback", new EchoFallback("spring-bean"));
            return new ReferenceBeanPostProcessor(transport, stubRegistry(), "", 1000, 0, beanFactory);
        }
        return new ReferenceBeanPostProcessor(transport, stubRegistry(), "", 1000, 0, null);
    }

    @Test
    public void reflectiveFallbackRescuesFailure() throws Exception {
        ConsumerBean bean = new ConsumerBean();
        processor(false).injectReferences(bean);
        assertEquals("reflective:hi", bean.echoService.echo("hi"));
    }

    @Test
    public void springBeanFallbackTakesPriority() throws Exception {
        ConsumerBean bean = new ConsumerBean();
        processor(true).injectReferences(bean);
        assertEquals("spring-bean:hi", bean.echoService.echo("hi"));
    }

    @Test
    public void mismatchedFallbackTypeFailsLoudly() {
        try {
            // String 不是 EchoService 子类
            ReferenceBeanPostProcessor.resolveFallback(EchoService.class, String.class, null);
            fail("类型不匹配应大声失败");
        } catch (IllegalStateException expected) {
            // 预期
        }
    }

    public interface SharedAsyncService {
        CompletableFuture<String> call(String msg);
    }

    public static class DualRefBean {
        @RpcReference(retries = 0)
        public SharedAsyncService firstRef;

        @RpcReference(retries = 0)
        public SharedAsyncService secondRef;
    }

    @Test
    public void multipleReferencesShareConcurrentLimitPerMethod() throws Exception {
        final AtomicReference<CompletableFuture<String>> nextReply =
                new AtomicReference<CompletableFuture<String>>();
        SharedAsyncService impl = new SharedAsyncService() {
            @Override
            public CompletableFuture<String> call(String msg) {
                CompletableFuture<String> reply = nextReply.get();
                return reply != null ? reply : CompletableFuture.completedFuture("ok:" + msg);
            }
        };
        InMemoryTransport transport = new InMemoryTransport();
        transport.register("127.0.0.1:7080", new ReflectiveInvoker(SharedAsyncService.class, impl));

        DualRefBean bean = new DualRefBean();
        ReferenceBeanPostProcessor processor = new ReferenceBeanPostProcessor(
                transport, stubRegistry(), "", 2000, 0, null, null, 1, null);
        processor.injectReferences(bean);

        CompletableFuture<String> held = new CompletableFuture<String>();
        nextReply.set(held);
        CompletableFuture<String> first = bean.firstRef.call("one");
        assertFalse("第一个请求应处于在途等待状态", first.isDone());

        // 同一服务方法通过第二个 @RpcReference 字段发起调用：共享同一并发信号量，应立即被拒绝
        CompletableFuture<String> second = bean.secondRef.call("two");
        assertTrue("共享并发信号量超限应立即拒绝", second.isDone());
        try {
            second.get(1, TimeUnit.SECONDS);
            fail("expected concurrent limit RpcException");
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof RpcException);
            assertTrue("消息应指向并发限流: " + e.getCause().getMessage(),
                    e.getCause().getMessage().contains("concurrent limit"));
        }

        held.complete("ok:one");
        assertEquals("ok:one", first.get(2, TimeUnit.SECONDS));

        nextReply.set(null);
        assertEquals("ok:three", bean.secondRef.call("three").get(2, TimeUnit.SECONDS));
    }

    private static Registry stubRegistry() {
        final List<ServiceInstance> instances = new ArrayList<ServiceInstance>();
        instances.add(new ServiceInstance("127.0.0.1:7080"));
        return new Registry() {
            @Override public void init(Map<String, String> param) { }
            @Override public void destroy() { }
            @Override public void register(String service, ServiceInstance instance) { }
            @Override public void unregister(String service, ServiceInstance instance) { }
            @Override public void subscribe(String service, ServiceListener listener) {
                listener.onChange(new ArrayList<ServiceInstance>(instances));
            }
            @Override public void unsubscribe(String service, ServiceListener listener) { }
        };
    }
}
