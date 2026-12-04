package io.github.upowerman.core.cluster;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.directory.ServiceDirectory;
import io.github.upowerman.core.directory.ServiceInstance;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.invoker.Invoker;
import io.github.upowerman.core.loadbalance.LoadBalancer;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class FailoverClusterInvokerTest {

    static ServiceDirectory dir(final ServiceInstance... instances) {
        return new ServiceDirectory() {
            @Override
            public List<ServiceInstance> list(String service) {
                return Arrays.asList(instances);
            }

            @Override
            public void subscribe(String service) {
            }
        };
    }

    /** 依次返回预设结果，并统计调用次数 */
    static Invoker scriptedInvoker(final Queue<Result> script, final AtomicInteger count,
                                   final List<String> receivedAddresses) {
        return new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                count.incrementAndGet();
                receivedAddresses.add((String) invocation.attachments().get(RpcConstants.ATTACH_ADDRESS));
                return CompletableFuture.completedFuture(script.poll());
            }
        };
    }

    static LoadBalancer firstLb() {
        return new LoadBalancer() {
            @Override
            public ServiceInstance select(List<ServiceInstance> instances, Invocation invocation) {
                return instances.get(0);
            }
        };
    }

    static Invocation invocation() {
        return new GenericInvocation("com.test.EchoService", "echo",
                new Class<?>[0], new Object[0], new HashMap<String, Object>());
    }

    @Test
    public void emptyDirectoryGivesServiceNotFound() throws Exception {
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(), firstLb(), scriptedInvoker(new ConcurrentLinkedQueue<Result>(),
                new AtomicInteger(), new ArrayList<String>()), 2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);
        assertSame(Status.SERVICE_NOT_FOUND, result.status());
    }

    @Test
    public void successPassesValueAndWritesAddress() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.success("ok"));
        List<String> addresses = new ArrayList<>();
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(),
                scriptedInvoker(script, new AtomicInteger(), addresses), 2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertEquals("ok", result.value());
        assertEquals(Arrays.asList("127.0.0.1:1"), addresses);
    }

    @Test
    public void retriesNetworkErrorThenSucceeds() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.success("ok"));
        AtomicInteger count = new AtomicInteger();
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(),
                scriptedInvoker(script, count, new ArrayList<String>()), 2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertEquals("ok", result.value());
        assertEquals(2, count.get());
    }

    @Test
    public void stopsRetryingOnNonRetryableStatus() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.METHOD_NOT_FOUND));
        AtomicInteger count = new AtomicInteger();
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(),
                scriptedInvoker(script, count, new ArrayList<String>()), 3, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertSame(Status.METHOD_NOT_FOUND, result.status());
        assertEquals(1, count.get());
    }

    @Test
    public void retriesExhaustedReturnsLastFailure() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        AtomicInteger count = new AtomicInteger();
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(),
                scriptedInvoker(script, count, new ArrayList<String>()), 2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertSame(Status.NETWORK_ERROR, result.status());
        assertEquals(3, count.get());
    }

    @Test
    public void silentUpstreamTimesOut() throws Exception {
        AtomicInteger count = new AtomicInteger();
        Invoker silent = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                count.incrementAndGet();
                return new CompletableFuture<Result>(); // 永不完成
            }
        };
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(), silent, 0, 50L);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertSame(Status.TIMEOUT, result.status());
        assertEquals(1, count.get()); // retries=0，不重试
    }

    @Test
    public void timeoutFromAttachmentsOverridesDefault() throws Exception {
        // attachments 指定 50ms，默认 10000ms —— 应在 attachments 超时生效
        HashMap<String, Object> attachments = new HashMap<>();
        attachments.put(RpcConstants.ATTACH_TIMEOUT, 50L);
        Invocation inv = new GenericInvocation("com.test.EchoService", "echo",
                new Class<?>[0], new Object[0], attachments);
        Invoker silent = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation i) {
                return new CompletableFuture<Result>();
            }
        };
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(), silent, 0, 10000L);

        Result result = cluster.invoke(inv).get(2, TimeUnit.SECONDS);

        assertSame(Status.TIMEOUT, result.status());
    }

    @Test
    public void deadlineBudgetPreventsRetryAfterTimeoutConsumedIt() throws Exception {
        AtomicInteger count = new AtomicInteger();
        Invoker silent = new Invoker() {
            @Override
            public Class<?> interfaceClass() {
                return Object.class;
            }

            @Override
            public CompletableFuture<Result> invoke(Invocation invocation) {
                count.incrementAndGet();
                return new CompletableFuture<Result>(); // 永不完成
            }
        };
        // retries=1 但总预算 100ms 被第一次超时耗尽 → 不应再发起第二次尝试
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(), silent, 1, 100L);

        long start = System.currentTimeMillis();
        Result result = cluster.invoke(invocation()).get(3, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - start;

        assertSame(Status.TIMEOUT, result.status());
        assertEquals(1, count.get());
        assertTrue("deadline 不应被重试突破，实际耗时 " + elapsed + "ms", elapsed < 1000);
    }

    @Test
    public void nonPositiveBudgetMeansExplicitNoTimeoutStillRetriesFastFailures() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.success("ok"));
        AtomicInteger count = new AtomicInteger();
        // budget<=0 = 显式"不设超时"：非 deadline 模式，但快速失败仍按 retries 重试
        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1")), firstLb(),
                scriptedInvoker(script, count, new ArrayList<String>()), 2, 0L);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertEquals("ok", result.value());
        assertEquals(2, count.get());
    }

    @Test
    public void retriesAvoidPreviouslyFailedNodesAcrossThreeInstances() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.failure(Status.SERVER_ERROR));
        script.add(DefaultResult.success("from-node-3"));
        AtomicInteger count = new AtomicInteger();
        List<String> addresses = java.util.Collections.synchronizedList(new ArrayList<String>());

        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1"),
                        new ServiceInstance("127.0.0.1:2"),
                        new ServiceInstance("127.0.0.1:3")),
                firstLb(),
                scriptedInvoker(script, count, addresses),
                2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertSame(Status.SUCCESS, result.status());
        assertEquals("from-node-3", result.value());
        assertEquals(3, count.get());
        assertEquals(Arrays.asList("127.0.0.1:1", "127.0.0.1:2", "127.0.0.1:3"), addresses);
    }

    @Test
    public void retriesWrapAroundAfterTwoInstancesExhausted() throws Exception {
        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.failure(Status.TIMEOUT));
        script.add(DefaultResult.success("recovered-on-node-1"));
        AtomicInteger count = new AtomicInteger();
        List<String> addresses = java.util.Collections.synchronizedList(new ArrayList<String>());

        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dir(new ServiceInstance("127.0.0.1:1"),
                        new ServiceInstance("127.0.0.1:2")),
                firstLb(),
                scriptedInvoker(script, count, addresses),
                2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertSame(Status.SUCCESS, result.status());
        assertEquals("recovered-on-node-1", result.value());
        assertEquals(3, count.get());
        assertEquals(Arrays.asList("127.0.0.1:1", "127.0.0.1:2", "127.0.0.1:1"), addresses);
    }

    @Test
    public void retriesRefreshDirectoryAndFallbackWhenEmpty() throws Exception {
        final AtomicInteger listCalls = new AtomicInteger();
        ServiceDirectory dynamicDir = new ServiceDirectory() {
            @Override
            public List<ServiceInstance> list(String service) {
                int call = listCalls.incrementAndGet();
                if (call == 1) {
                    return Arrays.asList(new ServiceInstance("127.0.0.1:1"), new ServiceInstance("127.0.0.1:2"));
                }
                if (call == 2) {
                    // 第二次（第 1 次重试前）目录刷新为空，应回退原实例列表并避开已失败的 :1
                    return new ArrayList<ServiceInstance>();
                }
                // 第三次（第 2 次重试前）目录刷新出新节点 :3，应避开已尝试的 :1 和 :2
                return Arrays.asList(new ServiceInstance("127.0.0.1:1"),
                        new ServiceInstance("127.0.0.1:2"),
                        new ServiceInstance("127.0.0.1:3"));
            }

            @Override
            public void subscribe(String service) {
            }
        };

        Queue<Result> script = new ConcurrentLinkedQueue<Result>();
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.failure(Status.NETWORK_ERROR));
        script.add(DefaultResult.success("ok-from-new-node"));
        AtomicInteger count = new AtomicInteger();
        List<String> addresses = java.util.Collections.synchronizedList(new ArrayList<String>());

        FailoverClusterInvoker cluster = new FailoverClusterInvoker(
                dynamicDir, firstLb(), scriptedInvoker(script, count, addresses), 2, 1000);

        Result result = cluster.invoke(invocation()).get(2, TimeUnit.SECONDS);

        assertSame(Status.SUCCESS, result.status());
        assertEquals("ok-from-new-node", result.value());
        assertEquals(Arrays.asList("127.0.0.1:1", "127.0.0.1:2", "127.0.0.1:3"), addresses);
        assertEquals(3, listCalls.get());
    }
}
