package io.github.upowerman.core.context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RpcContextTest {

    @Before
    @After
    public void cleanUp() {
        RpcContext.clear();
    }

    @Test
    public void traceIdAndAttachmentsLifecycle() {
        assertNull(RpcContext.peek());

        RpcContext ctx = RpcContext.getContext();
        ctx.setTraceId("trace-100")
                .setAttachment("tenant", "acme")
                .setAttachment("region", "cn-hz");

        assertEquals("trace-100", ctx.getTraceId());
        assertEquals("acme", ctx.getAttachment("tenant"));
        assertEquals("cn-hz", ctx.getAttachment("region"));

        Map<String, Object> view = ctx.getAttachments();
        assertEquals(2, view.size());
        try {
            view.put("mut", "bad");
            fail("getAttachments() must return an unmodifiable view");
        } catch (UnsupportedOperationException expected) {
            // ok
        }

        // setting null removes key
        ctx.setAttachment("region", null);
        assertNull(ctx.getAttachment("region"));
        assertEquals(1, ctx.getAttachments().size());

        // clearAttachments preserves traceId and deadline
        ctx.setDeadlineNanos(System.nanoTime() + 5_000_000_000L);
        ctx.clearAttachments();
        assertTrue(ctx.getAttachments().isEmpty());
        assertEquals("trace-100", ctx.getTraceId());
        assertTrue(ctx.getRemainingTimeoutMillis() > 0L);

        // clear removes ThreadLocal completely
        RpcContext.clear();
        assertNull(RpcContext.peek());
        assertNull(RpcContext.snapshot());
    }

    @Test
    public void deadlineRemainingTimeoutSemantics() {
        RpcContext ctx = RpcContext.getContext();
        assertEquals(-1L, ctx.getRemainingTimeoutMillis());
        assertEquals(0L, ctx.getDeadlineNanos());

        long futureDeadline = System.nanoTime() + 500_000_000L;
        ctx.setDeadlineNanos(futureDeadline);
        assertEquals(futureDeadline, ctx.getDeadlineNanos());
        long remaining = ctx.getRemainingTimeoutMillis();
        assertTrue("remaining should be > 0 and <= 500ms, got " + remaining,
                remaining > 0L && remaining <= 500L);

        long expiredDeadline = System.nanoTime() - 10_000_000L;
        ctx.setDeadlineNanos(expiredDeadline);
        assertEquals(0L, ctx.getRemainingTimeoutMillis());
    }

    @Test
    public void snapshotAndRestoreIsolateMutationsAndRemoveOnNull() {
        assertNull("unbound thread snapshot should be null", RpcContext.snapshot());

        long deadline = System.nanoTime() + 2_000_000_000L;
        RpcContext.getContext()
                .setTraceId("t-outer")
                .setAttachment("user", "alice")
                .setDeadlineNanos(deadline);

        RpcContext.Snapshot snap = RpcContext.snapshot();
        assertNotNull(snap);

        // Mutate current thread context heavily
        RpcContext.getContext()
                .setTraceId("t-inner")
                .setAttachment("user", "bob")
                .setAttachment("extra", "123")
                .setDeadlineNanos(System.nanoTime() - 1_000_000L);

        // Restore restores deep copy of original state
        RpcContext.restore(snap);
        RpcContext restored = RpcContext.peek();
        assertNotNull(restored);
        assertEquals("t-outer", restored.getTraceId());
        assertEquals("alice", restored.getAttachment("user"));
        assertNull(restored.getAttachment("extra"));
        assertEquals(deadline, restored.getDeadlineNanos());
        assertTrue(restored.getRemainingTimeoutMillis() > 0L);

        // restore(null) executes ThreadLocal.remove()
        RpcContext.restore(null);
        assertNull(RpcContext.peek());
        assertNull(RpcContext.snapshot());
    }

    @Test
    public void threadIsolationAndCrossThreadPropagationViaSnapshot() throws Exception {
        RpcContext.getContext().setTraceId("main-trace").setAttachment("k", "v");
        final RpcContext.Snapshot snap = RpcContext.snapshot();
        final AtomicReference<String> childBefore = new AtomicReference<String>();
        final AtomicReference<String> childAfterRestore = new AtomicReference<String>();
        final AtomicReference<Object> childAttach = new AtomicReference<Object>();

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                childBefore.set(RpcContext.peek() == null ? "EMPTY" : RpcContext.peek().getTraceId());
                RpcContext.restore(snap);
                try {
                    childAfterRestore.set(RpcContext.getContext().getTraceId());
                    childAttach.set(RpcContext.getContext().getAttachment("k"));
                } finally {
                    RpcContext.restore(null);
                }
            }
        });
        worker.start();
        worker.join();

        assertEquals("EMPTY", childBefore.get());
        assertEquals("main-trace", childAfterRestore.get());
        assertEquals("v", childAttach.get());
        assertEquals("main-trace", RpcContext.getContext().getTraceId());
    }
}
