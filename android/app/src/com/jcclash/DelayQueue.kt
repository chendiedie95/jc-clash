package com.jcclash

/**
 * 测速任务队列（v2.3.7，第 5 项；照 FlClash 的
 * PendingDelayTests + DelayTestPhase + cancelDelayTests 思路）。
 *
 * 之前的问题（v2.3.2 修过一次卡死）：测速是“一把梭”——点一次
 * 全量测速就把所有节点一个接一个测完，中途点取消没用、界面
 * 卡住等、哪个测到哪了看不出来。FlClash 的做法是任务队列：
 * 待测列表（PendingDelayTests）+ 每个任务的阶段
 * （DelayTestPhase）+ 随时可取消（cancelDelayTests）。
 *
 * 本版：队列本身是纯状态机（可单测），执行由调用方在后台线程
 * 跑：takeNext() 拿下一个 → 测完 markDone() / markFailed() →
 * 全部跑完或 cancel() 后 isFinished()。取消是协作式的：
 * cancel() 后正在测的那一个测完就停，不再取下一个——
 * 绝不从别的线程强杀测速线程（会留半截连接）。
 * 阶段显示：界面按 phase 画“排队中 / 测速中 / 已完成 / 已取消 /
 * 失败”，不再只有一个转圈。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class DelayQueue private constructor() {

    /** 一个测速任务的阶段（界面按这个显示）。 */
    enum class Phase {
        /** 排队等着，还没轮到。 */
        QUEUED,
        /** 正在测这个节点。 */
        RUNNING,
        /** 测完了（结果在 DelayTester.DelayResult 里，不在这里存）。 */
        DONE,
        /** 失败（超时/不通，结果同样在 DelayResult 里）。 */
        FAILED,
        /** 取消时还没轮到的任务。 */
        CANCELLED
    }

    /** 队列里的一个任务。 */
    class Task(
        /** 节点名。 */
        @JvmField val name: String,
        /** 当前阶段。 */
        @JvmField var phase: Phase = Phase.QUEUED
    )

    /** 队列快照（界面刷新用，不直接暴露可变列表）。 */
    class Snapshot(
        @JvmField val total: Int,
        @JvmField val done: Int,
        @JvmField val failed: Int,
        @JvmField val cancelled: Int,
        @JvmField val running: String?,
        @JvmField val queued: List<String>
    ) {
        fun finished(): Boolean = done + failed + cancelled >= total
        fun progressText(): String = "$done/$total"
    }

    private val tasks = ArrayList<Task>()
    @Volatile
    private var cancelRequested = false

    companion object {
        /** 建一个队列（节点名去重、保序；空串跳过）。 */
        @JvmStatic
        fun of(names: List<String>?): DelayQueue {
            val q = DelayQueue()
            if (names == null) return q
            val seen = LinkedHashSet<String>()
            for (n in names) {
                val t = n.trim()
                if (t.isEmpty() || !seen.add(t)) continue
                q.tasks.add(Task(t))
            }
            return q
        }
    }

    /** 队列里一共有多少个任务。 */
    @Synchronized
    fun size(): Int = tasks.size

    /** 还没取消（调用方执行循环的条件之一）。 */
    fun isCancelRequested(): Boolean = cancelRequested

    /**
     * 取下一个待测任务（把它标成 RUNNING 并返回；没有了或已取消
     * 返回 null）。调用方测完后调 markDone/markFailed。
     */
    @Synchronized
    fun takeNext(): Task? {
        if (cancelRequested) return null
        for (t in tasks) {
            if (t.phase == Phase.QUEUED) {
                t.phase = Phase.RUNNING
                return t
            }
        }
        return null
    }

    /** 这个任务测完了（成功）。 */
    @Synchronized
    fun markDone(task: Task?) {
        if (task != null && task.phase == Phase.RUNNING) task.phase = Phase.DONE
    }

    /** 这个任务失败了（超时/不通）。 */
    @Synchronized
    fun markFailed(task: Task?) {
        if (task != null && task.phase == Phase.RUNNING) task.phase = Phase.FAILED
    }

    /**
     * 取消全部待测（FlClash 的 cancelDelayTests）：
     * 正在测的那一个不受影响（测完由调用方 markDone/markFailed），
     * 还在排队的全部标 CANCELLED，takeNext() 之后返回 null。
     */
    @Synchronized
    fun cancel() {
        cancelRequested = true
        for (t in tasks) {
            if (t.phase == Phase.QUEUED) t.phase = Phase.CANCELLED
        }
    }

    /** 全部任务都到了终态（DONE / FAILED / CANCELLED）。 */
    @Synchronized
    fun isFinished(): Boolean {
        for (t in tasks) {
            if (t.phase == Phase.QUEUED || t.phase == Phase.RUNNING) return false
        }
        return true
    }

    /** 当前快照（界面刷新用）。 */
    @Synchronized
    fun snapshot(): Snapshot {
        var done = 0
        var failed = 0
        var cancelled = 0
        var running: String? = null
        val queued = ArrayList<String>()
        for (t in tasks) {
            when (t.phase) {
                Phase.DONE -> done++
                Phase.FAILED -> failed++
                Phase.CANCELLED -> cancelled++
                Phase.RUNNING -> running = t.name
                Phase.QUEUED -> queued.add(t.name)
            }
        }
        return Snapshot(tasks.size, done, failed, cancelled, running, queued)
    }

    /** 某个节点的当前阶段（节点行显示用）。 */
    @Synchronized
    fun phaseOf(name: String): Phase? {
        for (t in tasks) {
            if (t.name == name) return t.phase
        }
        return null
    }
}
