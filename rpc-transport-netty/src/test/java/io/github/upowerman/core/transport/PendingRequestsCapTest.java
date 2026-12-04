package io.github.upowerman.core.transport;

import io.github.upowerman.core.invocation.GenericInvocation;
import io.github.upowerman.core.invocation.Invocation;
import io.github.upowerman.core.result.DefaultResult;
import io.github.upowerman.core.result.Result;
import io.github.upowerman.core.result.Status;
import io.github.upowerman.core.serialize.Serializer;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 客户端在途上限：超限 CLIENT_BUSY 快速结算、不占表项、完成后恢复放行 */
public class PendingRequestsCapTest {

    @Test
    public void overCapFailsFastWithClientBusy() throws Exception {
        PendingRequests pending = new PendingRequests(2);
        CompletableFuture<Result> f1 = pending.register(1L, 5000);
        CompletableFuture<Result> f2 = pending.register(2L, 5000);
        assertEquals(2, pending.size());

        CompletableFuture<Result> rejected = pending.register(3L, 5000);
        Result r = rejected.get(1, TimeUnit.SECONDS);          // Review Focus #1：立即完成
        assertEquals(Status.CLIENT_BUSY, r.status());
        assertEquals("被拒请求不入表", 2, pending.size());
        assertFalse("在途不受影响", f1.isDone());
    }

    @Test
    public void completingReleasesCapacity() throws Exception {
        PendingRequests pending = new PendingRequests(1);
        CompletableFuture<Result> f1 = pending.register(1L, 5000);
        pending.complete(1L, DefaultResult.success("v"));
        CompletableFuture<Result> f2 = pending.register(2L, 5000);
        assertFalse("空出名额后放行", f2.isDone());
        assertEquals(1, pending.size());
    }

    @Test
    public void zeroMeansUnbounded() {
        PendingRequests pending = new PendingRequests();
        for (long i = 1; i <= 100; i++) {
            pending.register(i, 600_000);
        }
        assertEquals(100, pending.size());                      // 兼容旧行为
    }

    @Test
    public void overCapNettyConnectionDoesNotSerializeOrWriteFrame() throws Exception {
        PendingRequests pending = new PendingRequests(1);
        long firstId = pending.nextRequestId();
        pending.register(firstId, 5000);

        EmbeddedChannel channel = new EmbeddedChannel();
        final AtomicInteger serializeCalls = new AtomicInteger();
        Serializer countingSerializer = new Serializer() {
            @Override
            public byte typeId() {
                return 1;
            }

            @Override
            public byte[] serialize(Object obj) {
                serializeCalls.incrementAndGet();
                return new byte[0];
            }

            @Override
            public Object deserialize(byte[] bytes, Class<?> clazz) {
                return null;
            }
        };
        NettyConnection conn = new NettyConnection(channel, pending, countingSerializer, 5000L, "127.0.0.1:7081");
        Invocation invocation = new GenericInvocation("com.test.EchoService", "echo",
                new Class<?>[]{String.class}, new Object[]{"hi"}, new HashMap<String, Object>());

        try {
            CompletableFuture<Result> rejected = conn.request(invocation);
            assertTrue(rejected.isDone());
            assertEquals(Status.CLIENT_BUSY, rejected.get(1, TimeUnit.SECONDS).status());
            assertEquals("超限拒绝不得触发序列化", 0, serializeCalls.get());
            assertTrue("超限拒绝不得写出任何字节/帧", channel.outboundMessages().isEmpty());
            assertEquals(1, pending.size());
        } finally {
            pending.complete(firstId, DefaultResult.success("ok"));
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void negativeMaxInFlightFailsLoudly() {
        try {
            new PendingRequests(-1);
            fail("maxInFlight=-1 应大声失败");
        } catch (IllegalArgumentException expected) {
            // 预期
        }
    }

    @Test
    public void concurrentRegisterEnforcesStrictHardCap() throws Exception {
        final int cap = 5;
        final int threads = 16;
        final PendingRequests pending = new PendingRequests(cap);
        final CyclicBarrier start = new CyclicBarrier(threads);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();
        final List<Long> acceptedIds = new CopyOnWriteArrayList<Long>();

        for (int i = 0; i < threads; i++) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        long id = pending.nextRequestId();
                        start.await();
                        CompletableFuture<Result> f = pending.register(id, 60_000);
                        if (f.isDone()) {
                            assertEquals(Status.CLIENT_BUSY, f.get(1, TimeUnit.SECONDS).status());
                            rejected.incrementAndGet();
                        } else {
                            acceptedIds.add(id);
                            accepted.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        throw new AssertionError(t);
                    } finally {
                        done.countDown();
                    }
                }
            }).start();
        }

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("CAS 硬上限必须严格放行 cap 个", cap, accepted.get());
        assertEquals(threads - cap, rejected.get());
        assertEquals(cap, pending.size());

        for (Long id : acceptedIds) {
            pending.complete(id, DefaultResult.success("ok"));
        }
        assertEquals(0, pending.size());

        long nextId = pending.nextRequestId();
        CompletableFuture<Result> next = pending.register(nextId, 5000);
        assertFalse("释放后应恢复放行", next.isDone());
        assertEquals(1, pending.size());
        pending.complete(nextId, DefaultResult.success("ok"));
    }

    @Test
    public void failChannelFailsFastAndReleasesInFlightCapacityWithoutDoubleDecrement() throws Exception {
        PendingRequests pending = new PendingRequests(2);
        EmbeddedChannel channelA = new EmbeddedChannel();
        EmbeddedChannel channelB = new EmbeddedChannel();
        try {
            long id1 = pending.nextRequestId();
            long id2 = pending.nextRequestId();
            CompletableFuture<Result> f1 = pending.register(id1, 30_000, channelA);
            CompletableFuture<Result> f2 = pending.register(id2, 30_000, channelA);
            assertEquals(2, pending.size());

            // 满容时第 3 个请求应触发 CLIENT_BUSY
            CompletableFuture<Result> busy = pending.register(pending.nextRequestId(), 30_000, channelB);
            assertEquals(Status.CLIENT_BUSY, busy.get(1, TimeUnit.SECONDS).status());

            // 连接 A 断开：在途 2 个请求立刻 NETWORK_ERROR，且释放 2 个 inFlight 名额
            RuntimeException cause = new RuntimeException("peer reset");
            int settled = pending.failChannel(channelA, cause);
            assertEquals(2, settled);
            assertEquals(0, pending.size());
            Result r1 = f1.get(1, TimeUnit.SECONDS);
            Result r2 = f2.get(1, TimeUnit.SECONDS);
            assertEquals(Status.NETWORK_ERROR, r1.status());
            assertEquals(Status.NETWORK_ERROR, r2.status());
            assertEquals(cause, r1.exception().getCause());
            assertEquals(cause, r2.exception().getCause());

            // 重复 failChannel 不得重复扣减 inFlight
            assertEquals(0, pending.failChannel(channelA, null));

            // 释放后应可再精确放行 2 个请求，第 3 个再次触发 CLIENT_BUSY（验证无多扣减）
            long id3 = pending.nextRequestId();
            long id4 = pending.nextRequestId();
            CompletableFuture<Result> f3 = pending.register(id3, 30_000, channelB);
            CompletableFuture<Result> f4 = pending.register(id4, 30_000, channelB);
            assertFalse(f3.isDone());
            assertFalse(f4.isDone());
            CompletableFuture<Result> busyAgain = pending.register(pending.nextRequestId(), 30_000, channelB);
            assertEquals(Status.CLIENT_BUSY, busyAgain.get(1, TimeUnit.SECONDS).status());

            pending.complete(id3, DefaultResult.success("ok3"));
            pending.complete(id4, DefaultResult.success("ok4"));
            assertEquals(0, pending.size());
        } finally {
            channelA.finishAndReleaseAll();
            channelB.finishAndReleaseAll();
        }
    }

    @Test
    public void failChannelADoesNotAffectChannelB() throws Exception {
        PendingRequests pending = new PendingRequests(4);
        EmbeddedChannel channelA = new EmbeddedChannel();
        EmbeddedChannel channelB = new EmbeddedChannel();
        try {
            long idA1 = pending.nextRequestId();
            long idA2 = pending.nextRequestId();
            long idB1 = pending.nextRequestId();
            CompletableFuture<Result> fA1 = pending.register(idA1, 30_000, channelA);
            CompletableFuture<Result> fA2 = pending.register(idA2, 30_000, channelA);
            CompletableFuture<Result> fB1 = pending.register(idB1, 30_000, channelB);

            assertEquals(2, pending.failChannel(channelA, null));
            assertEquals(Status.NETWORK_ERROR, fA1.get(1, TimeUnit.SECONDS).status());
            assertEquals(Status.NETWORK_ERROR, fA2.get(1, TimeUnit.SECONDS).status());
            assertFalse("连接 A 断开不得影响连接 B 的在途请求", fB1.isDone());
            assertEquals(1, pending.size());

            pending.complete(idB1, DefaultResult.success("b-ok"));
            assertEquals("b-ok", fB1.get(1, TimeUnit.SECONDS).value());
            assertEquals(0, pending.size());
        } finally {
            channelA.finishAndReleaseAll();
            channelB.finishAndReleaseAll();
        }
    }

    @Test
    public void registerOnInactiveChannelFailsFastAndReleasesCapacity() throws Exception {
        PendingRequests pending = new PendingRequests(1);
        EmbeddedChannel closedChannel = new EmbeddedChannel();
        closedChannel.close();
        EmbeddedChannel activeChannel = new EmbeddedChannel();
        try {
            CompletableFuture<Result> f = pending.register(pending.nextRequestId(), 30_000, closedChannel);
            assertTrue("失活连接注册应立即结算", f.isDone());
            Result r = f.get(1, TimeUnit.SECONDS);
            assertEquals(Status.NETWORK_ERROR, r.status());
            assertTrue(r.exception().getMessage().contains("connection inactive"));
            assertEquals(0, pending.size());

            // 名额已归还，活跃连接仍可注册
            long id2 = pending.nextRequestId();
            CompletableFuture<Result> f2 = pending.register(id2, 30_000, activeChannel);
            assertFalse(f2.isDone());
            assertEquals(1, pending.size());
            pending.complete(id2, DefaultResult.success("ok"));
        } finally {
            activeChannel.finishAndReleaseAll();
        }
    }

    /** 并发压测 register(channel) 与 exceptionCaught(failChannel -> close -> failChannel) 交替：绝不遗漏孤儿条目且 inFlight 精确归零 */
    @Test
    public void concurrentRegisterAndFailChannelLeavesNoOrphans() throws Exception {
        final int rounds = 20;
        final int threads = 8;
        final PendingRequests pending = new PendingRequests(threads);
        for (int r = 0; r < rounds; r++) {
            final EmbeddedChannel channel = new EmbeddedChannel();
            final CyclicBarrier start = new CyclicBarrier(threads + 1);
            final CountDownLatch done = new CountDownLatch(threads + 1);
            final List<CompletableFuture<Result>> futures = new CopyOnWriteArrayList<CompletableFuture<Result>>();

            for (int i = 0; i < threads; i++) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            long id = pending.nextRequestId();
                            start.await();
                            futures.add(pending.register(id, 30_000, channel));
                        } catch (Throwable t) {
                            throw new AssertionError(t);
                        } finally {
                            done.countDown();
                        }
                    }
                }).start();
            }

            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        // 模拟 ResponseHandler.exceptionCaught -> close -> channelInactive 路径
                        pending.failChannel(channel, new RuntimeException("boom"));
                        channel.close();
                        pending.failChannel(channel, null);
                    } catch (Throwable t) {
                        throw new AssertionError(t);
                    } finally {
                        done.countDown();
                    }
                }
            }).start();

            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(threads, futures.size());
            for (CompletableFuture<Result> f : futures) {
                Result res = f.get(1, TimeUnit.SECONDS);
                assertEquals(Status.NETWORK_ERROR, res.status());
            }
            assertEquals("第 " + r + " 轮后不得残留孤儿条目", 0, pending.size());
            channel.finishAndReleaseAll();
        }

        // 验证 inFlight 计数完全守恒：可再精准注册满 threads 个，第 threads+1 个触发 CLIENT_BUSY
        EmbeddedChannel check = new EmbeddedChannel();
        try {
            List<Long> ids = new CopyOnWriteArrayList<Long>();
            for (int i = 0; i < threads; i++) {
                long id = pending.nextRequestId();
                ids.add(id);
                assertFalse(pending.register(id, 30_000, check).isDone());
            }
            assertEquals(Status.CLIENT_BUSY,
                    pending.register(pending.nextRequestId(), 30_000, check).get(1, TimeUnit.SECONDS).status());
            for (Long id : ids) {
                pending.complete(id, DefaultResult.success("ok"));
            }
            assertEquals(0, pending.size());
        } finally {
            check.finishAndReleaseAll();
        }
    }
}
