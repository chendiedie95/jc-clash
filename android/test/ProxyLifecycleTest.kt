package com.jcclash

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * JVM 单测：代理开/关状态机（修 v2.2.1“能开不能关”）。
 * 覆盖：开→关→开连续切、启动中途点关、restart 后马上点关、
 * 启动中途再点开不另起线程、延迟重起被用户点关取消、真线程交错回归。
 *
 * 测的是 MiniVpnService 实际用的 ProxyLifecycle，doStart 线程在服务里
 * 按同样顺序调 requestStart/isCurrent/finishStart/requestStop。
 */
object ProxyLifecycleTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testBasicStartStop()
        testDoubleStartRejected()
        testOnOffOn()
        testStopMidStart()
        testStopAfterRestart()
        testUserStopCancelsRestart()
        testStopWhenIdle()
        testThreadedMidStartStop()
        println("TOTAL PASSED: $passed")
    }

    /** 基本：申请启动 → 跑完 → 在跑；点关 → 停 → 回到空闲。 */
    private fun testBasicStartStop() {
        val lc = ProxyLifecycle()
        check(lc.state == ProxyLifecycle.State.IDLE, "开/关：初始空闲")
        val t = lc.requestStart()
        check(t != null, "开/关：空闲时能申请启动")
        check(lc.state == ProxyLifecycle.State.STARTING, "开/关：申请后在启动")
        check(lc.isAlive(), "开/关：启动中算在跑（点开关应是关）")
        check(lc.finishStart(t), "开/关：当前凭证能跑完")
        check(lc.state == ProxyLifecycle.State.RUNNING, "开/关：跑完后在跑")
        lc.requestStop()
        check(lc.state == ProxyLifecycle.State.STOPPING, "开/关：点关后在停止")
        check(!lc.isAlive(), "开/关：点关后不再算在跑")
        lc.finishStop()
        check(lc.state == ProxyLifecycle.State.IDLE, "开/关：停完回到空闲")
    }

    /** 启动中途再点“开”不另起线程（旧 bug：onStartCommand 只认 running）。 */
    private fun testDoubleStartRejected() {
        val lc = ProxyLifecycle()
        val t1 = lc.requestStart()
        check(t1 != null, "重复启动：第一次能申请")
        check(lc.requestStart() == null, "重复启动：启动中第二次申请被拒")
        lc.finishStart(t1)
        check(lc.requestStart() == null, "重复启动：在跑时申请也被拒")
        check(!lc.finishStart(t1), "重复启动：跑完的凭证不能再用（防重复翻状态）")
    }

    /** 回归 1：开→关→开连续切，每次都能开起来、关得掉。 */
    private fun testOnOffOn() {
        val lc = ProxyLifecycle()
        var running = false
        // 开
        val t1 = lc.requestStart()!!
        if (lc.finishStart(t1)) running = true
        check(running, "开→关→开：第一次开起来了")
        // 关
        lc.noteUserStop()
        lc.requestStop()
        lc.finishStop()
        running = false
        check(!running && lc.state == ProxyLifecycle.State.IDLE, "开→关→开：关掉了")
        // 再开
        val t2 = lc.requestStart()
        check(t2 != null, "开→关→开：关完能再申请启动")
        if (lc.finishStart(t2)) running = true
        check(running, "开→关→开：第二次也开起来了")
        // 再关
        lc.noteUserStop()
        lc.requestStop()
        lc.finishStop()
        running = false
        check(!running, "开→关→开：第二次也关掉了")
    }

    /** 回归 2：启动中途点关——doStart 跑完也不许写 running=true。 */
    private fun testStopMidStart() {
        val lc = ProxyLifecycle()
        var running = false
        val t = lc.requestStart()!!
        // doStart 还在跑（quickSetup / 建 TUN），用户点了关
        lc.noteUserStop()
        lc.requestStop()
        check(!lc.isCurrent(t), "启动中途点关：旧凭证已过期")
        // doStart 跑到最后一步：finishStart 必须拒绝
        if (lc.finishStart(t)) running = true
        check(!running, "启动中途点关：过期线程写不回 running=true")
        check(lc.state != ProxyLifecycle.State.RUNNING, "启动中途点关：状态没被写回在跑")
        lc.finishStop()
        check(lc.state == ProxyLifecycle.State.IDLE, "启动中途点关：停完回到空闲")
        // 之后还能正常开
        check(lc.requestStart() != null, "启动中途点关：之后还能再开")
    }

    /** 回归 3：restart 后马上点关——延迟重起的线程也不许把代理拉回来。 */
    private fun testStopAfterRestart() {
        val lc = ProxyLifecycle()
        var running = false
        val t1 = lc.requestStart()!!
        if (lc.finishStart(t1)) running = true
        check(running, "restart 后点关：先开起来了")
        // restart：停掉再起（800ms 延迟重起排队中）
        val genBeforeRestart = lc.currentUserStopGeneration()
        lc.requestStop()
        lc.finishStop()
        running = false
        val t2 = lc.requestStart()!!
        check(lc.isCurrent(t2), "restart 后点关：重起线程拿到了凭证")
        // 重起线程还没跑完，用户点了关
        lc.noteUserStop()
        lc.requestStop()
        check(
            !lc.isUserStopGenerationCurrent(genBeforeRestart),
            "restart 后点关：用户点关后重起代数已失效"
        )
        if (lc.finishStart(t2)) running = true
        check(!running, "restart 后点关：重起线程写不回 running=true")
        lc.finishStop()
        check(lc.state == ProxyLifecycle.State.IDLE, "restart 后点关：最后是关着的")
    }

    /** 延迟重起：用户在 800ms 窗口内点了关，重起就不执行。 */
    private fun testUserStopCancelsRestart() {
        val lc = ProxyLifecycle()
        val gen = lc.currentUserStopGeneration()
        check(lc.isUserStopGenerationCurrent(gen), "延迟重起：排队时代数有效")
        // 用户点了关（哪怕代理本来就没在跑）
        lc.noteUserStop()
        check(!lc.isUserStopGenerationCurrent(gen), "延迟重起：点关后旧代数失效")
        // 没点过关时新排队的重起代数有效
        val gen2 = lc.currentUserStopGeneration()
        check(lc.isUserStopGenerationCurrent(gen2), "延迟重起：新排队的代数有效")
    }

    /** 空闲时点关是安全的空操作，之后照常能开。 */
    private fun testStopWhenIdle() {
        val lc = ProxyLifecycle()
        lc.noteUserStop()
        lc.requestStop()
        check(lc.state == ProxyLifecycle.State.IDLE, "空闲点关：状态还是空闲")
        check(lc.requestStart() != null, "空闲点关：之后能正常开")
    }

    /**
     * 真线程交错回归：模拟 doStart 线程（在 latch 处停住，等 core 加载），
     * 主线程点关、放行，工作线程最后一步必须被拒绝。
     * 这就是真机上“启动中途点关又写回 running=true”的原样复现。
     */
    private fun testThreadedMidStartStop() {
        val lc = ProxyLifecycle()
        val t = lc.requestStart()!!
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var workerAccepted = false
        val worker = Thread {
            // 模拟 doStart：做到一半（等 core 初始化回调）
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            // 跑完最后一步：只有当前凭证能翻成 RUNNING
            workerAccepted = lc.finishStart(t)
        }
        worker.start()
        check(entered.await(5, TimeUnit.SECONDS), "线程交错：工作线程已进入启动")
        // 主线程（用户点关）
        lc.noteUserStop()
        lc.requestStop()
        release.countDown()
        worker.join(5000)
        check(!worker.isAlive, "线程交错：工作线程已退出")
        check(!workerAccepted, "线程交错：点关后工作线程的 finishStart 被拒绝")
        check(lc.state != ProxyLifecycle.State.RUNNING, "线程交错：状态不是在跑")
        lc.finishStop()
        check(lc.state == ProxyLifecycle.State.IDLE, "线程交错：停完回到空闲")
    }
}
