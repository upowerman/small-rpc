package io.github.upowerman.core.server;

import io.github.upowerman.core.RpcConstants;
import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.provider.ReflectiveInvoker;
import io.github.upowerman.core.serialize.HessianSerializer;
import io.github.upowerman.core.serialize.SerializerRegistry;
import io.github.upowerman.core.transport.NettyTransport;
import io.github.upowerman.core.invoker.RemoteInvoker;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * B5：优雅停机排空——请求在途时发起 shutdown，已受理请求仍应完成并回包。
 */
public class RpcServerGracefulShutdownTest {

    public interface SlowService {
        String slow(String msg);
    }

    public static class SlowServiceImpl implements SlowService {
        @Override
        public String slow(String msg) {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "done:" + msg;
        }
    }

    public interface AsyncSlowService {
        CompletableFuture<String> slowAsync(String msg);
    }

    public static class AsyncSlowServiceImpl implements AsyncSlowService {
        private final CountDownLatch entered;

        public AsyncSlowServiceImpl(CountDownLatch entered) {
            this.entered = entered;
        }

        @Override
        public CompletableFuture<String> slowAsync(final String msg) {
            final CompletableFuture<String> future = new CompletableFuture<String>();
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    future.complete("async-done:" + msg);
                }
            }, "async-slow-test");
            t.setDaemon(true);
            t.start();
            entered.countDown();
            return future;
        }
    }

    private static int freePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
    }

    @Test
    public void inFlightRequestSurvivesShutdownDrain() throws Exception {
        int port = freePort();
        SerializerRegistry serializers = new SerializerRegistry().register(new HessianSerializer());
        RpcServer server = new RpcServer(port, serializers, 2, 0, 5000L);
        server.register(SlowService.class.getName(),
                new ReflectiveInvoker(SlowService.class, new SlowServiceImpl()));
        server.start();
        NettyTransport transport = new NettyTransport(new HessianSerializer());
        try {
            Map<String, Object> attachments = new HashMap<String, Object>();
            attachments.put(RpcConstants.ATTACH_ADDRESS, "127.0.0.1:" + port);
            attachments.put(RpcConstants.ATTACH_TIMEOUT, 5000L);
            CompletableFuture<io.github.upowerman.core.result.Result> future =
                    new RemoteInvoker(transport, SlowService.class).invoke(
                            new GenericInvocation(SlowService.class.getName(), "slow",
                                    new Class<?>[]{String.class}, new Object[]{"drain"},
                                    attachments));

            // 等请求确实到达服务端并进入业务线程（远小于 slow 的 600ms）
            Thread.sleep(200);
            server.shutdown();

            io.github.upowerman.core.result.Result result = future.get(5, TimeUnit.SECONDS);
            assertTrue("排空后已受理请求应成功，实际状态 " + result.status()
                    + (result.exception() != null ? " / " + result.exception() : ""),
                    result.status() == io.github.upowerman.core.result.Status.SUCCESS);
            assertEquals("done:drain", result.value());
        } finally {
            transport.shutdown();
            server.shutdown();
        }
    }

    /** 3.1.0：异步 CompletableFuture 服务在途期间（业务线程已返回，future 尚未完成）发起 shutdown 须排空并成功回包 */
    @Test
    public void inFlightAsyncCompletableFutureSurvivesShutdownDrain() throws Exception {
        int port = freePort();
        SerializerRegistry serializers = new SerializerRegistry().register(new HessianSerializer());
        CountDownLatch entered = new CountDownLatch(1);
        RpcServer server = new RpcServer(port, serializers, 1, 0, 5000L);
        server.register(AsyncSlowService.class.getName(),
                new ReflectiveInvoker(AsyncSlowService.class, new AsyncSlowServiceImpl(entered)));
        server.start();
        NettyTransport transport = new NettyTransport(new HessianSerializer());
        try {
            Map<String, Object> attachments = new HashMap<String, Object>();
            attachments.put(RpcConstants.ATTACH_ADDRESS, "127.0.0.1:" + port);
            attachments.put(RpcConstants.ATTACH_TIMEOUT, 5000L);
            CompletableFuture<io.github.upowerman.core.result.Result> future =
                    new RemoteInvoker(transport, AsyncSlowService.class).invoke(
                            new GenericInvocation(AsyncSlowService.class.getName(), "slowAsync",
                                    new Class<?>[]{String.class}, new Object[]{"drain"},
                                    attachments));

            // 确认服务端业务线程已执行完 invoke 并返回未完成的 CompletableFuture
            assertTrue("服务端应在超时前受理异步请求", entered.await(3, TimeUnit.SECONDS));
            // 给业务线程极短时间彻底退出 run()，验证 inFlight 仍由 ServerHandler 异步回调持有而非线程池 Runnable
            Thread.sleep(50);
            server.shutdown();

            io.github.upowerman.core.result.Result result = future.get(5, TimeUnit.SECONDS);
            assertTrue("异步服务排空后应成功回包，实际状态 " + result.status()
                    + (result.exception() != null ? " / " + result.exception() : ""),
                    result.status() == io.github.upowerman.core.result.Status.SUCCESS);
            assertEquals("async-done:drain", result.value());
        } finally {
            transport.shutdown();
            server.shutdown();
        }
    }
}
