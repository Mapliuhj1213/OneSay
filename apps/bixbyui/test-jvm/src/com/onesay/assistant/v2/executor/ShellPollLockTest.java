package com.onesay.assistant.v2.executor;

import static org.junit.Assert.*;

import com.onesay.assistant.v2.s1.FullscreenPolicy;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.Test;

/** 审计 B-2（[mika-route D] 改写）：守护 IPC 锁已随守护删除，轮询不再排队、不再返回 BUSY；没后端直接拒绝。
 * FullscreenPolicy.interpret(busy()) 纯函数仍保留，岛上的 BUSY 分支随之成为死分支。 */
public class ShellPollLockTest {

    private static ShellExecutor bare() throws Exception {
        // 不经构造函数（JVM 里没有真 Context）：executePoll 在拿不到锁时不会碰 Context
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe u = (sun.misc.Unsafe) f.get(null);
        return (ShellExecutor) u.allocateInstance(ShellExecutor.class);
    }

    @Test public void pollDeniesWithoutBackendInsteadOfBusy() throws Exception {
        // [mika-route D] IPC_LOCK 已删：轮询不再等锁、不返回 BUSY；JVM 里没后端 → 直接拒绝（rc 77）
        ShellExecutor.ShellResponse r = bare().executePoll("dumpsys window policy");
        assertFalse(r.isBusy);
        assertFalse(r.isSuccess());
        assertTrue(r.isDenied);
        assertEquals(ShellExecutor.RC_DENIED, r.rc);
    }

    @Test public void emptyCommandShortCircuits() throws Exception {
        ShellExecutor.ShellResponse r = bare().executePoll("  ");
        assertTrue(r.isSuccess());
        assertFalse(r.isBusy);
    }

    @Test public void pollTimeoutIsShort() {
        assertTrue(ShellExecutor.POLL_TIMEOUT_MS <= 1500);
    }

    @Test public void interpretDistinguishesBusyFromUnavailable() {
        assertEquals(FullscreenPolicy.Read.UNAVAILABLE, FullscreenPolicy.interpret(null));
        assertEquals(FullscreenPolicy.Read.UNAVAILABLE,
                FullscreenPolicy.interpret(new ShellExecutor.ShellResponse(-1, "守护未就绪", false, true)));
        assertEquals(FullscreenPolicy.Read.UNAVAILABLE,
                FullscreenPolicy.interpret(new ShellExecutor.ShellResponse(0, "no fields", false, false)));
        assertEquals(FullscreenPolicy.Read.FULLSCREEN,
                FullscreenPolicy.interpret(new ShellExecutor.ShellResponse(0, "mTopIsFullscreen=true", false, false)));
        assertEquals(FullscreenPolicy.Read.NOT_FULLSCREEN,
                FullscreenPolicy.interpret(new ShellExecutor.ShellResponse(0, "mTopIsFullscreen=false", false, false)));
        assertEquals(FullscreenPolicy.Read.BUSY, FullscreenPolicy.interpret(ShellExecutor.ShellResponse.busy()));
    }

    @Test public void islandSkipsRoundOnBusyAndUsesPollChannel() {
        String ic = com.onesay.assistant.v2.kernel.KernelWiring.src("app/src/com/onesay/assistant/v2/s1/IslandController.java");
        assertTrue(ic.contains("fs == FullscreenPolicy.Read.BUSY"));
        String fp = com.onesay.assistant.v2.kernel.KernelWiring.src("app/src/com/onesay/assistant/v2/s1/FullscreenPolicy.java");
        assertTrue(fp.contains(".executePoll(CMD)"));
        String se = com.onesay.assistant.v2.kernel.KernelWiring.src("app/src/com/onesay/assistant/v2/executor/ShellExecutor.java");
        assertFalse("IPC 锁已随守护删除", se.contains("IPC_LOCK"));
    }
}
