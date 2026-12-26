package com.jcclash

/**
 * 代理开/关的状态机（纯 Kotlin，不依赖 Android API，可在 JVM 上单测）。
 *
 * 修 v2.2.1“能开不能关”（用户真机：点关开关一直显示“已开启”，完全没反应）：
 * 启动跑在后台线程 doStart 里，`running = true` 是线程跑完才写；点关时
 * 线程还没跑完，onDestroy 走完之后它又把 running 写回 true，开关卡死，
 * 再点 stopService 也没用（服务已经没了），只能杀 App 重开。
 * 同类竞态还有两处：启动中途再点“开”会另起一个线程；restartProxy 的
 * 800ms 延迟重起会在用户点关之后又把代理拉起来。
 *
 * 做法：启动凭证（Token）+ 代数（generation）。
 * - onStartCommand：requestStart() 拿到 Token 才起线程；拿不到（已在
 *   启动/运行中）直接返回，不另起线程。
 * - doStart：每过一个关键步骤（core 加载、quickSetup、TUN 建立）都查
 *   isCurrent(token)；过期就收尾（已建 TUN 的先停 TUN）再返回，绝不写
 *   running = true；最后一步用 finishStart(token)，只有当前凭证能把
 *   状态翻成 RUNNING。失败分支的 stopSelf/lastError 也只对当前凭证做，
 *   过期线程不许碰新一代服务。
 * - 点关（主界面/通知栏/小部件）：noteUserStop() + requestStop() 先把
 *   在跑的启动线程作废，再显式停 TUN、写 running = false、停服务。
 * - 延迟重起（restartProxy/自动更新/规则切换）：先记下
 *   currentUserStopGeneration()，800ms 后只当 generation 没变才重起——
 *   用户中途点了关就不重开。
 *
 * 状态：IDLE → STARTING → RUNNING → STOPPING → IDLE。
 * requestStop() 只在 STARTING/RUNNING 时进 STOPPING，IDLE 时只作废凭证；
 * finishStop() 由 onDestroy 调，回到 IDLE。
 */
class ProxyLifecycle {

    enum class State {
        IDLE, STARTING, RUNNING, STOPPING
    }

    /** 启动凭证：doStart 线程持有；点关后 generation 变化，凭证过期。 */
    class Token internal constructor(val generation: Int)

    @Volatile
    var state: State = State.IDLE
        private set

    /** 启动凭证的代数：每次 requestStop 都 +1，旧凭证作废。 */
    @Volatile
    private var generation: Int = 0

    /** 用户点关的代数：延迟重起用它判断“用户有没有在窗口内点关”。 */
    @Volatile
    private var userStopGeneration: Int = 0

    /** 申请启动：只有 IDLE 能进 STARTING；其余状态返回 null（不另起线程）。 */
    @Synchronized
    fun requestStart(): Token? {
        if (state != State.IDLE) return null
        state = State.STARTING
        generation += 1
        return Token(generation)
    }

    /** 该凭证现在还是当前启动（没被点关作废、状态仍是 STARTING）。 */
    @Synchronized
    fun isCurrent(token: Token?): Boolean {
        return token != null &&
            token.generation == generation &&
            state == State.STARTING
    }

    /** doStart 跑完：只有当前凭证能翻成 RUNNING；过期返回 false，调用方收尾。 */
    @Synchronized
    fun finishStart(token: Token?): Boolean {
        if (!isCurrent(token)) return false
        state = State.RUNNING
        return true
    }

    /** 点关/服务销毁：作废当前启动凭证；在跑/在启动都进 STOPPING。 */
    @Synchronized
    fun requestStop() {
        generation += 1
        if (state == State.STARTING || state == State.RUNNING) {
            state = State.STOPPING
        }
    }

    /** onDestroy 走完：回到 IDLE。 */
    @Synchronized
    fun finishStop() {
        state = State.IDLE
    }

    /** 用户明确点了关：记一笔，让已排队的延迟重起失效。 */
    @Synchronized
    fun noteUserStop() {
        userStopGeneration += 1
    }

    @Synchronized
    fun currentUserStopGeneration(): Int = userStopGeneration

    /** 延迟重起排队时记下的代数现在还有效（用户没点过关）。 */
    @Synchronized
    fun isUserStopGenerationCurrent(gen: Int): Boolean {
        return gen == userStopGeneration
    }

    /** 在跑或在启动（主界面/通知栏判断“该点关还是点开”）。 */
    @Synchronized
    fun isAlive(): Boolean {
        return state == State.STARTING || state == State.RUNNING
    }
}
