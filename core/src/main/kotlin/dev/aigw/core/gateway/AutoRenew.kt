package dev.aigw.core.gateway

import dev.aigw.core.store.KeyValueStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 单个账号的续期回执。
 *
 * [changed] 区分「真的换到了新凭证」与「还不到续期窗口、原样未动」：
 * 两者都算成功（[ok] = true），但界面与日志需要知道这轮到底动了几个账号，
 * 否则「巡检成功」会被误读成「所有账号都续了一遍」。
 */
data class AutoRenewResult(
    /** 展示用名字：昵称，缺失时退回 uid。 */
    val label: String,
    val ok: Boolean,
    /** 上游/本地给出的说明，例如「凭证已续期」「未到续期窗口」。 */
    val message: String,
    /** 本次是否真的产生了新凭证（需要落盘）。 */
    val changed: Boolean = false,
)

/** 一次巡检的结果。 */
data class AutoRenewReport(
    val outcome: AutoRenewOutcome,
    /** 本轮真正送去执行的账号数（已排除未到各自时隙的）。 */
    val targetCount: Int = 0,
    /** 本轮未到各自时隙、没有执行的账号数。 */
    val notDue: Int = 0,
    /** 本轮真的刷新并落盘的账号数。 */
    val renewed: Int = 0,
    /** 到了时隙但上游回「未到续期窗口」、原样未动的账号数。 */
    val skipped: Int = 0,
    /** 续期失败的账号数。 */
    val failed: Int = 0,
    val messages: List<String> = emptyList(),
) {
    /** 一句话总结，供顶部提示与日志核对。 */
    fun summary(): String = when (outcome) {
        AutoRenewOutcome.EXECUTED ->
            "自动续期：处理 $targetCount 个账号（另 $notDue 个未到时隙），续期 $renewed，跳过 $skipped，失败 $failed"
        AutoRenewOutcome.DISABLED -> "自动续期：已关闭"
        AutoRenewOutcome.SKIPPED_NOT_DUE -> "自动续期：所有账号都未到各自的巡检时隙"
        AutoRenewOutcome.SKIPPED_IN_FLIGHT -> "自动续期：已有一次正在执行"
        AutoRenewOutcome.NO_TARGETS -> "自动续期：没有可续期的账号"
        AutoRenewOutcome.FAILED -> "自动续期：执行异常（详见日志页）"
    }
}

enum class AutoRenewOutcome {
    EXECUTED,
    DISABLED,
    SKIPPED_NOT_DUE,
    SKIPPED_IN_FLIGHT,
    NO_TARGETS,
    FAILED,
}

/**
 * 自动续期的闸门与台账：只决定「什么时候该跑」，选目标与执行都由调用方注入。
 *
 * 要解决的问题是「账号放着不动就废掉」：多数上游的 access token 只在**有请求**
 * 时才被网关保鲜（见 [Provider.refreshAccount] 的按请求调用点），一个长期没人调的
 * 账号，refresh_token 会随着闲置被上游判定过期/风控，等真要用时只能重新登录。
 *
 * ## 为什么不是「整批一起跑」
 *
 * 最早的做法是「每隔 [intervalMs] 把所有账号一次性轮一遍」。问题是十个同租户、
 * 同出口 IP 的账号会在同一秒去换 token——这是很明显的机器特征，而官方客户端的
 * 换 token 时刻随人走，天然分散。
 *
 * 现在改成**每个账号有自己的时隙**：把间隔切成 [JITTER_SLOTS] 格，账号按稳定哈希
 * 落进其中一格，之后永远只在自己的格点到期。巡检本身变得很勤（看门狗每 30 秒判一次
 * 「有没有账号到期」），但每次真正处理的通常只有一两个账号，请求被摊到整个间隔上。
 *
 * 相位用「绝对网格」而不是「距上次运行多久」来表达：
 *
 *     grid(n) = n * interval + slot * (interval / JITTER_SLOTS)
 *
 * 到期 = 该账号的下一个格点 <= now。这样即使进程被杀、手机停机几天，重启后也只会
 * 落回自己的格点，既不会补跑一大串，也不会让相位漂移。
 *
 * 语义约定：
 * - [intervalMs] 由调用方以函数注入（读设置），返回 <= 0 表示用户关闭了本功能。
 * - 间隔短于 [MIN_JITTER_INTERVAL_MS] 时不做抖动：用户主动把间隔调得很短，
 *   本来就是想要「尽快全跑一遍」，此时错峰只会帮倒忙。
 * - 失败按 [retryIntervalMs] 单独退避，只影响这个账号，不拖累同批其它账号。
 * - 没有可选账号时不写任何台账：用户刚加完账号，下一拍就该能跑。
 * - 并发（服务启动 / 看门狗 / 冷启动恢复可能同时发生）用 CAS 保证只有一个真正在执行。
 *
 * 刻意不做：不自建 WorkManager / 闹钟（蹭前台服务已有节拍，无需新权限）。
 *
 * [T] 是目标账号的载体类型，本类只关心它的稳定标识与有几个，因此不依赖网关引擎的具体类型。
 */
class AutoRenew<T>(
    private val store: KeyValueStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val selectTargets: () -> List<T> = { emptyList() },
    private val execute: (List<T>) -> List<AutoRenewResult> = { emptyList() },
    /** 账号的稳定标识：用它算时隙、做台账键，必须跨进程重启保持不变。 */
    private val keyOf: (T) -> String = { it.toString() },
    /** 时隙编号（0..[JITTER_SLOTS]-1）；默认按 [keyOf] 的稳定哈希取。 */
    private val slotOf: (T) -> Int = { slotOfKey(it.toString()) },
    private val log: (String) -> Unit = {},
    private val intervalMs: () -> Long = { DEFAULT_INTERVAL_MS },
    private val retryIntervalMs: Long = DEFAULT_RETRY_INTERVAL_MS,
) {
    companion object {
        /** 台账键前缀：该账号上次真正被处理（成功）的时刻（epoch millis）。 */
        const val KEY_PREFIX_LAST_DONE = "renew/auto/last_done/"

        /** 台账键前缀：该账号失败后的重试时刻（epoch millis）。 */
        const val KEY_PREFIX_RETRY_AFTER = "renew/auto/retry_after/"

        /** 默认巡检间隔：6 小时。 */
        const val DEFAULT_INTERVAL_MS = 6 * 60 * 60 * 1000L

        /** 失败后的退避窗口：15 分钟（比签到短——续期是内部动作，失败多半是瞬时网络）。 */
        const val DEFAULT_RETRY_INTERVAL_MS = 15 * 60 * 1000L

        /**
         * 抖动格数：把间隔切成这么多份，每个账号固定落在其中一格。
         *
         * 取 12 是因为「6 小时间隔 ÷ 12 = 30 分钟一格」：十个号摊开后相邻两个的
         * 换 token 时刻平均差半小时以上；格数再多，单次命中率变低，
         * 用户点了「立即巡检」会看到大部分账号「未到时隙」，反而像坏了。
         */
        const val JITTER_SLOTS = 12

        /** 间隔短于这个值就不做抖动（用户主动调短 = 想尽快全跑一遍）。 */
        const val MIN_JITTER_INTERVAL_MS = 30L * 60_000L

        /**
         * 稳定哈希取时隙：同一账号永远落在同一格。
         *
         * 不用 [String.hashCode]：它分布很差，相近的 uid 会撞进同一格。
         * FNV-1a 足够便宜且分散，且结果只依赖输入字符串，跨进程/跨版本一致。
         */
        fun slotOfKey(key: String, slots: Int = JITTER_SLOTS): Int {
            var hash = -0x340d631b7bdddcdbL // FNV-1a 64 位 offset basis
            for (ch in key) {
                hash = hash xor ch.code.toLong()
                hash *= 0x100000001b3L
            }
            return Math.floorMod(hash, slots.toLong()).toInt()
        }

        /**
         * 严格晚于 [now] 的下一个格点。
         *
         * 用绝对网格表达相位，所以「上次什么时候跑的」不影响「下次落在哪个格」：
         * 停机几天再开机，也只落回自己的格点，不会补跑。
         */
        fun nextGridAfter(now: Long, interval: Long, slot: Int, slots: Int = JITTER_SLOTS): Long {
            if (interval <= 0L) return Long.MAX_VALUE
            val offset = slot.toLong() * (interval / slots)
            if (now < offset) return offset
            val n = (now - offset) / interval
            val at = n * interval + offset
            return if (at > now) at else at + interval
        }
    }

    /** 单个账号的排程状态。 */
    private class Entry(
        /** 上次成功处理的时刻；0 表示从未处理过。 */
        var lastDone: Long = 0L,
        /** 失败后的重试时刻；0 表示不在退避中。 */
        var retryAfter: Long = 0L,
        var slot: Int = 0,
        /** 是否已从存储里读过（避免每拍重复解密）。 */
        var loaded: Boolean = false,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var lastSuccessAt: Long = -1L

    private fun interval(): Long = intervalMs()

    private fun entryFor(key: String, slot: Int): Entry {
        val entry = entries.computeIfAbsent(key) { Entry() }
        if (!entry.loaded) {
            entry.lastDone = store.read(KEY_PREFIX_LAST_DONE + key)?.toLongOrNull() ?: 0L
            entry.retryAfter = store.read(KEY_PREFIX_RETRY_AFTER + key)?.toLongOrNull() ?: 0L
            entry.slot = slot
            entry.loaded = true
        }
        return entry
    }

    /**
     * 该账号下次应该被处理的时刻。
     *
     * 从未处理过（[Entry.lastDone] == 0）时**立即到期**：新加进来的账号不该等半个周期
     * 才被续上。之后才落到绝对网格上，由各自的时隙决定后续节奏。
     */
    private fun dueAt(entry: Entry, interval: Long): Long {
        if (entry.lastDone <= 0L) return entry.retryAfter
        val slots = if (interval >= MIN_JITTER_INTERVAL_MS) JITTER_SLOTS else 1
        val slot = if (slots == 1) 0 else entry.slot
        val grid = nextGridAfter(entry.lastDone, interval, slot, slots)
        return maxOf(grid, entry.retryAfter)
    }

    /**
     * 纯内存快路径：给 30 秒一拍的巡检用。绝大多数轮次在这里就返回 false，连线程都不必起。
     * [tick] 内部仍会重新判定一次，避免这里与执行之间的竞态。
     */
    fun shouldRun(force: Boolean = false): Boolean {
        if (interval() <= 0L) return false
        if (inFlight.get()) return false
        if (force) return true
        // 还没排过程：先跑一拍把时隙排上（这一拍不会真的发请求，除非有账号刚好到点）。
        if (entries.isEmpty()) return true
        val now = nowMillis()
        val interval = interval()
        return entries.values.any { dueAt(it, interval) <= now }
    }

    /** 上次成功处理过账号的时刻（epoch millis），从未成功过返回 -1。 */
    fun lastSuccessAt(): Long = lastSuccessAt

    /** 下次有计划处理的时刻（epoch millis）；关闭或没有账号时返回 -1。 */
    fun nextDueAt(): Long {
        val interval = interval()
        if (interval <= 0L) return -1L
        if (entries.isEmpty()) return 0L
        return entries.values.minOf { dueAt(it, interval) }
    }

    /** 清台账。只给「试跑 / 排障」用，正常运行不调用。 */
    fun reset() {
        entries.keys.forEach { key ->
            store.delete(KEY_PREFIX_LAST_DONE + key)
            store.delete(KEY_PREFIX_RETRY_AFTER + key)
        }
        entries.clear()
        lastSuccessAt = -1L
    }

    /**
     * 巡检一次：只处理各自时隙已到的账号。
     *
     * [force] = true 绕过时隙与退避，用于手动试跑验证整条链路；它**不**绕过
     * [AutoRenewOutcome.SKIPPED_IN_FLIGHT]（真有并发时仍只跑一次）。
     * 强制跑完之后仍按网格排下一次，不会把相位打回同一拍。
     */
    fun tick(force: Boolean = false): AutoRenewReport {
        val interval = interval()
        if (interval <= 0L) {
            return AutoRenewReport(AutoRenewOutcome.DISABLED)
        }
        if (!inFlight.compareAndSet(false, true)) {
            return AutoRenewReport(AutoRenewOutcome.SKIPPED_IN_FLIGHT)
        }
        try {
            val now = nowMillis()

            val targets = runCatching { selectTargets() }.getOrElse { error ->
                log("自动续期：选目标失败：${error.message}")
                return AutoRenewReport(
                    AutoRenewOutcome.FAILED,
                    messages = listOf(error.message ?: "选目标失败"),
                )
            }
            if (targets.isEmpty()) {
                log("自动续期：没有可续期的账号，跳过")
                return AutoRenewReport(AutoRenewOutcome.NO_TARGETS)
            }

            // 排程 + 挑出这一拍真正到期的账号。
            val due = ArrayList<T>(targets.size)
            var notDue = 0
            targets.forEach { target ->
                val key = keyOf(target)
                val entry = entryFor(key, slotOf(target))
                if (force || dueAt(entry, interval) <= now) due.add(target) else notDue++
            }

            if (due.isEmpty()) {
                log("自动续期：$notDue 个账号均未到各自时隙，本轮不处理")
                return AutoRenewReport(AutoRenewOutcome.SKIPPED_NOT_DUE, notDue = notDue)
            }

            log("自动续期：本轮处理 ${due.size} 个账号（另 $notDue 个未到时隙，force=$force）")
            val results = runCatching { execute(due) }.getOrElse { error ->
                log("自动续期：执行异常：${error.message}")
                return AutoRenewReport(
                    AutoRenewOutcome.FAILED,
                    targetCount = due.size,
                    notDue = notDue,
                    failed = due.size,
                    messages = listOf(error.message ?: "执行异常"),
                )
            }

            val messages = results.map { result ->
                "${result.label}：${if (result.ok) result.message.ifEmpty { "成功" } else "失败 · ${result.message}"}"
            }
            val failed = results.count { !it.ok }
            val renewed = results.count { it.ok && it.changed }
            val skipped = results.count { it.ok && !it.changed }
            messages.forEach { log("自动续期 · $it") }

            // 回写排程：成功的把 lastDone 推到当前时刻（下一格 = 自己的下一个时隙），
            // 失败的只记一个短期退避，不动 lastDone，避免把整个周期一起拖后。
            val failedKeys = HashSet<String>(failed)
            due.forEachIndexed { index, target ->
                val key = keyOf(target)
                val entry = entryFor(key, slotOf(target))
                val ok = results.getOrNull(index)?.ok ?: false
                if (ok) {
                    entry.lastDone = now
                    entry.retryAfter = 0L
                    store.write(KEY_PREFIX_LAST_DONE + key, now.toString())
                    store.delete(KEY_PREFIX_RETRY_AFTER + key)
                } else {
                    failedKeys.add(key)
                    entry.retryAfter = now + retryIntervalMs
                    store.write(KEY_PREFIX_RETRY_AFTER + key, entry.retryAfter.toString())
                }
            }

            if (failed == 0) {
                lastSuccessAt = now
                log("自动续期：全部处理完成（续期 $renewed / 跳过 $skipped），按各自时隙继续")
            } else {
                log("自动续期：续期 $renewed、跳过 $skipped、失败 $failed，失败账号 ${retryIntervalMs / 60_000} 分钟后重试")
            }
            return AutoRenewReport(
                outcome = AutoRenewOutcome.EXECUTED,
                // 用 due.size 而不是 results.size：执行器理论上应一条目标对一条回执，
                // 但统计口径以「本轮真正送出去的账号数」为准，才不会因执行器少回而失真。
                targetCount = due.size,
                notDue = notDue,
                renewed = renewed,
                skipped = skipped,
                failed = failed,
                messages = messages,
            )
        } finally {
            inFlight.set(false)
        }
    }
}
