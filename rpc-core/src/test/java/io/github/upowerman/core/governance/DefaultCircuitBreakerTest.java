package io.github.upowerman.core.governance;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 假时钟驱动的三态状态机：跳闸/打开/半开探测/恢复/名额不超发 */
public class DefaultCircuitBreakerTest {

    private final AtomicLong now = new AtomicLong(0);

    private DefaultCircuitBreaker breaker() {
        return new DefaultCircuitBreaker(new LongSupplier() {
            @Override public long getAsLong() { return now.get(); }
        });
    }

    /** 错误率 50%、3 个样本起判：3 连败跳闸 */
    private static CircuitBreakerRule rule() {
        return new CircuitBreakerRule(0.5, 0, 0, 3, 10_000, 1000, 1);
    }

    @Test
    public void tripsOnErrorRateAfterMinCalls() {
        DefaultCircuitBreaker cb = breaker();
        cb.onComplete("r", rule(), false, 10, 1000);
        cb.onComplete("r", rule(), false, 10, 1000);
        assertTrue("min-calls 未达不应跳闸", cb.tryPass("r", rule()));
        cb.onComplete("r", rule(), false, 10, 1000);
        assertFalse("3/3 失败应打开", cb.tryPass("r", rule()));
    }

    @Test
    public void coldStartBelowMinCallsDoesNotTrip() {
        DefaultCircuitBreaker cb = breaker();
        cb.onComplete("r", rule(), false, 10, 1000);
        cb.onComplete("r", rule(), false, 10, 1000);
        assertTrue(cb.tryPass("r", rule()));
    }

    @Test
    public void slowCallTripsViaBudgetDerivation() {
        CircuitBreakerRule slowRule = new CircuitBreakerRule(0, 0.5, 0, 2, 10_000, 1000, 1);
        DefaultCircuitBreaker cb = breaker();
        cb.onComplete("r", slowRule, true, 900, 1000);  // 预算1000×0.8=800，900 慢
        cb.onComplete("r", slowRule, true, 900, 1000);
        assertFalse("慢调用率 100% 应跳闸", cb.tryPass("r", slowRule));
    }

    @Test
    public void slowConditionDisabledWhenNoBudgetAndNoExplicitRt() {
        CircuitBreakerRule slowRule = new CircuitBreakerRule(0, 0.5, 0, 2, 10_000, 1000, 1);
        DefaultCircuitBreaker cb = breaker();
        cb.onComplete("r", slowRule, true, 999_999, 0);  // 无预算：慢条件停用
        cb.onComplete("r", slowRule, true, 999_999, 0);
        assertTrue(cb.tryPass("r", slowRule));
    }

    @Test
    public void openThenHalfOpenProbeThenClose() {
        DefaultCircuitBreaker cb = breaker();
        for (int i = 0; i < 3; i++) {
            cb.onComplete("r", rule(), false, 10, 1000);
        }
        assertFalse(cb.tryPass("r", rule()));
        now.set(1000);                                  // open-ms 到期
        assertTrue("到期后放行探测", cb.tryPass("r", rule()));
        cb.onComplete("r", rule(), true, 10, 1000);     // 探测成功
        assertTrue("探测成功应恢复 CLOSED", cb.tryPass("r", rule()));
        cb.onComplete("r", rule(), false, 10, 1000);    // 窗口已重置，1 个样本不跳闸
        assertTrue(cb.tryPass("r", rule()));
    }

    @Test
    public void halfOpenProbeFailureReopens() {
        DefaultCircuitBreaker cb = breaker();
        for (int i = 0; i < 3; i++) {
            cb.onComplete("r", rule(), false, 10, 1000);
        }
        now.set(1000);
        assertTrue(cb.tryPass("r", rule()));
        cb.onComplete("r", rule(), false, 10, 1000);    // 探测失败
        assertFalse("探测失败应回 OPEN 重新计时", cb.tryPass("r", rule()));
        now.set(2000);
        assertTrue(cb.tryPass("r", rule()));
    }

    @Test
    public void halfOpenGrantsAtMostProbes() {
        CircuitBreakerRule twoProbes = new CircuitBreakerRule(0.5, 0, 0, 3, 10_000, 1000, 2);
        DefaultCircuitBreaker cb = breaker();
        for (int i = 0; i < 3; i++) {
            cb.onComplete("r", twoProbes, false, 10, 1000);
        }
        now.set(1000);
        assertTrue(cb.tryPass("r", twoProbes));
        assertTrue(cb.tryPass("r", twoProbes));
        assertFalse("名额占满其余按 OPEN 拒绝", cb.tryPass("r", twoProbes));
    }

    @Test
    public void concurrentHammerKeepsInvariants() throws Exception {
        DefaultCircuitBreaker cb = breaker();
        final CircuitBreakerRule r = rule();
        final int threads = 8, loops = 500;
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger violations = new AtomicInteger();
        for (int t = 0; t < threads; t++) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        for (int i = 0; i < loops; i++) {
                            boolean pass = cb.tryPass("r", r);
                            cb.onComplete("r", r, pass && (i % 2 == 0), 10, 1000);
                            // 不变量：tryPass 与 onComplete 混跑后状态机不抛异常、不卡死
                        }
                    } catch (Throwable t) {
                        violations.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                }
            }).start();
        }
        done.await();
        assertEquals(0, violations.get());
    }

    @Test
    public void halfOpenSlowProbeReopensWhenSlowRuleEnabled() {
        CircuitBreakerRule slowRule = new CircuitBreakerRule(0, 0.5, 100, 2, 10_000, 1000, 1);
        DefaultCircuitBreaker cb = breaker();
        cb.onComplete("r", slowRule, true, 200, 1000);
        cb.onComplete("r", slowRule, true, 200, 1000);
        assertFalse("慢调用率达阈值应跳闸 OPEN", cb.tryPass("r", slowRule));

        now.set(1000);
        assertTrue("到期应放行半开探测", cb.tryPass("r", slowRule));
        // 探测虽然业务成功，但 RT > slowRtMillis，开启慢调用条件时仍属探测失败
        cb.onComplete("r", slowRule, true, 200, 1000);
        assertFalse("慢探测失败应重回 OPEN", cb.tryPass("r", slowRule));

        now.set(2000);
        assertTrue("再次到期放行探测", cb.tryPass("r", slowRule));
        cb.onComplete("r", slowRule, true, 20, 1000);
        assertTrue("快成功探测应恢复 CLOSED", cb.tryPass("r", slowRule));
    }

    @Test
    public void halfOpenRequiresAllConfiguredProbesBeforeClosing() {
        CircuitBreakerRule threeProbes = new CircuitBreakerRule(0.5, 0, 0, 2, 10_000, 1000, 3);
        DefaultCircuitBreaker cb = breaker();
        cb.onComplete("r", threeProbes, false, 10, 1000);
        cb.onComplete("r", threeProbes, false, 10, 1000);
        assertFalse(cb.tryPass("r", threeProbes));

        now.set(1000);
        // 串行第 1 次探测通过后，仍须停在 HALF_OPEN，不能 1 次就恢复 CLOSED
        assertTrue("probe 1", cb.tryPass("r", threeProbes));
        cb.onComplete("r", threeProbes, true, 10, 1000);

        // 放行第 2、3 个探测；第 4 个超出总名额应被拒绝
        assertTrue("probe 2", cb.tryPass("r", threeProbes));
        assertTrue("probe 3", cb.tryPass("r", threeProbes));
        assertFalse("总探测名额已耗尽，未关闭前第 4 个应被拒", cb.tryPass("r", threeProbes));

        cb.onComplete("r", threeProbes, true, 10, 1000);
        assertFalse("2/3 成功尚未达标，仍应拒绝额外流量", cb.tryPass("r", threeProbes));

        cb.onComplete("r", threeProbes, true, 10, 1000);
        assertTrue("3/3 探测全过，应恢复 CLOSED 放行", cb.tryPass("r", threeProbes));
        assertTrue(cb.tryPass("r", threeProbes));
    }

    @Test
    public void lateCallbackWithoutInFlightProbeDoesNotCorruptHalfOpen() {
        CircuitBreakerRule twoProbes = new CircuitBreakerRule(0.5, 0, 0, 3, 10_000, 1000, 2);
        DefaultCircuitBreaker cb = breaker();
        for (int i = 0; i < 3; i++) {
            cb.onComplete("r", twoProbes, false, 10, 1000);
        }
        assertFalse(cb.tryPass("r", twoProbes));

        // 1. 到期但尚未放行探测（仍 OPEN）时迟到失败不破坏状态
        now.set(1000);
        cb.onComplete("r", twoProbes, false, 10, 1000);

        // 2. 放行第 1 个探测并正常完成：此时处于 HALF_OPEN，但 halfOpenInFlight == 0
        assertTrue("OPEN 期间迟到回调不得打回半开探测", cb.tryPass("r", twoProbes));
        cb.onComplete("r", twoProbes, true, 10, 1000);

        // 3. 此时无在途探测，旧请求迟到失败不得把 HALF_OPEN 打回 OPEN
        cb.onComplete("r", twoProbes, false, 10, 1000);
        assertTrue("无在途探测时迟到失败不得污染 HALF_OPEN", cb.tryPass("r", twoProbes));
        cb.onComplete("r", twoProbes, true, 10, 1000);
        assertTrue("第 2 个探测成功应恢复 CLOSED", cb.tryPass("r", twoProbes));
    }

    @Test
    public void tryPassReChecksClosedAfterAcquiringLock() throws Exception {
        DefaultCircuitBreaker cb = breaker();
        final CircuitBreakerRule r = rule();
        final int workers = 6;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(workers);
        try {
            for (int round = 0; round < 50; round++) {
                // 1. 跳闸至 OPEN
                for (int i = 0; i < 3; i++) {
                    cb.onComplete("r", r, false, 10, 1000);
                }
                assertFalse(cb.tryPass("r", r));

                // 2. 到期后主线程领走唯一半开探测名额
                now.addAndGet(1000);
                assertTrue(cb.tryPass("r", r));

                // 3. 并发线程在 HALF_OPEN -> CLOSED 切换窗口期持续调用 tryPass
                final java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(workers + 1);
                final CountDownLatch done = new CountDownLatch(workers);
                final AtomicInteger errors = new AtomicInteger();
                for (int w = 0; w < workers; w++) {
                    pool.submit(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                start.await();
                                for (int k = 0; k < 200; k++) {
                                    cb.tryPass("r", r);
                                }
                            } catch (Throwable t) {
                                errors.incrementAndGet();
                            } finally {
                                done.countDown();
                            }
                        }
                    });
                }
                start.await();
                cb.onComplete("r", r, true, 10, 1000); // 探测完成切回 CLOSED
                done.await();
                assertEquals(0, errors.get());

                // 4. 恢复 CLOSED 后绝不能误拒任何请求
                for (int k = 0; k < 20; k++) {
                    assertTrue("恢复 CLOSED 后 tryPass 必须放行 (round=" + round + ")", cb.tryPass("r", r));
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
