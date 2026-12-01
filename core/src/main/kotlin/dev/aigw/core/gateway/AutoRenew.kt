package dev.aigw.core.gateway

import dev.aigw.core.store.KeyValueStore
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
    val targetCount: Int = 0,
    /** 本轮真的刷新并落盘的账号数。 */
    val renewed: Int = 0,
    /** 未到续期窗口、原样未动的账号数。 */
    val skipped: Int = 0,
    /** 续期失败的账号数。 */
    val failed: Int = 0,
    val messages: List<String> = emptyList(),
) {
    /** 一句话总结，供顶部提示与日志核对。 */
    fun summary(): String = when (outcome) {
        AutoRenewOutcome.EXECUTED ->
            "自动续期：巡检 $targetCount 个账号，续期 $renewed，跳过 $skipped，失败 $failed"
        AutoRenewOutcome.DISABLED -> "自动续期：已关闭"
        AutoRenewOutcome.SKIPPED_NOT_DUE -> "自动续期：未到巡检时间，跳过"
        AutoRenewOutcome.SKIPPED_BACKOFF -> "自动续期：上次未全成功，退避中"
        AutoRenewOutcome.SKIPPED_IN_FLIGHT -> "自动续期：已有一次正在执行"
        AutoRenewOutcome.NO_TARGETS -> "自动续期：没有可续期的账号"
        AutoRenewOutcome.FAILED -> "自动续期：执行异常（详见日志页）"
    }
}

enum class AutoRenewOutcome {
    EXECUTED,
    DISABLED,
    SKIPPED_NOT_DUE,
    SKIPPED_BACKOFF,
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
 * 本类按固定间隔把「所有账号」交给执行器跑一遍续期，让凭证在闲置期也持续轮换。
 *
 * 语义约定：
 * - 按 [intervalMs] 间隔巡检，**全部**账号成功才记下一次成功时刻；
 *   部分失败不记成功，留待 [retryIntervalMs] 退避后重试，避免个别账号的网络抖动
 *   让整批账号在下一个完整间隔内都不再巡检。
 * - [intervalMs] 由调用方以函数注入（读设置），返回 <= 0 表示用户关闭了本功能。
 * - 没有可选账号时不占退避窗口：用户刚加完账号，下一拍就该能跑。
 * - 并发（服务启动 / 看门狗 / 冷启动恢复可能同时发生）用 CAS 保证只有一个真正在执行。
 *
 * 刻意不做：不自建 WorkManager / 闹钟（蹭前台服务已有节拍，无需新权限）。
 *
 * [T] 是目标账号的载体类型，本类只关心它是否为空、有几个，因此不依赖网关引擎的具体类型。
 */
class AutoRenew<T>(
    private val store: KeyValueStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val selectTargets: () -> List<T> = { emptyList() },
    private val execute: (List<T>) -> List<AutoRenewResult> = { emptyList() },
    private val log: (String) -> Unit = {},
    private val intervalMs: () -> Long = { DEFAULT_INTERVAL_MS },
    private val retryIntervalMs: Long = DEFAULT_RETRY_INTERVAL_MS,
) {
    companion object {
        /** 台账键：上次**全部成功**的时刻（epoch millis）。 */
        const val KEY_LAST_SUCCESS_AT = "renew/auto/last_success_at"

        /** 台账键：上次真正发起执行的时刻（epoch millis），用于失败退避。 */
        const val KEY_LAST_ATTEMPT_AT = "renew/auto/last_attempt_at"

        /** 默认巡检间隔：6 小时。 */
        const val DEFAULT_INTERVAL_MS = 6 * 60 * 60 * 1000L

        /** 失败后的退避窗口：15 分钟（比签到短——续期是内部动作，失败多半是瞬时网络）。 */
        const val DEFAULT_RETRY_INTERVAL_MS = 15 * 60 * 1000L
    }

    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var lastSuccessAt: Long = readLong(KEY_LAST_SUCCESS_AT)

    @Volatile
    private var lastAttemptAt: Long = readLong(KEY_LAST_ATTEMPT_AT)

    private fun readLong(key: String): Long = store.read(key)?.toLongOrNull() ?: -1L

    /**
     * 纯内存快路径：给 30 秒一拍的巡检用。绝大多数轮次在这里就返回 false，连线程都不必起。
     * [tick] 内部仍会重新判定一次，避免这里与执行之间的竞态。
     */
    fun shouldRun(force: Boolean = false): Boolean {
        val interval = intervalMs()
        if (interval <= 0L) return false
        if (inFlight.get()) return false
        if (force) return true
        val now = nowMillis()
        if (now - lastSuccessAt < interval) return false
        return now - lastAttemptAt >= retryIntervalMs
    }

    /** 上次全部成功的时刻（epoch millis），从未成功过返回 -1。 */
    fun lastSuccessAt(): Long = lastSuccessAt

    /** 下次计划巡检的时刻（epoch millis）；关闭时返回 -1。 */
    fun nextDueAt(): Long {
        val interval = intervalMs()
        if (interval <= 0L) return -1L
        return if (lastSuccessAt < 0L) 0L else lastSuccessAt + interval
    }

    /** 清台账。只给「试跑 / 排障」用，正常运行不调用。 */
    fun reset() {
        lastSuccessAt = -1L
        lastAttemptAt = -1L
        store.delete(KEY_LAST_SUCCESS_AT)
        store.delete(KEY_LAST_ATTEMPT_AT)
    }

    /**
     * 巡检一次。
     *
     * [force] = true 绕过间隔与退避，用于手动试跑验证整条链路；它**不**绕过
     * [AutoRenewOutcome.SKIPPED_IN_FLIGHT]（真有并发时仍只跑一次）。
     */
    fun tick(force: Boolean = false): AutoRenewReport {
        val interval = intervalMs()
        if (interval <= 0L) {
            return AutoRenewReport(AutoRenewOutcome.DISABLED)
        }
        if (!inFlight.compareAndSet(false, true)) {
            return AutoRenewReport(AutoRenewOutcome.SKIPPED_IN_FLIGHT)
        }
        try {
            val now = nowMillis()
            if (!force && now - lastSuccessAt < interval) {
                return AutoRenewReport(AutoRenewOutcome.SKIPPED_NOT_DUE)
            }
            if (!force && now - lastAttemptAt < retryIntervalMs) {
                return AutoRenewReport(AutoRenewOutcome.SKIPPED_BACKOFF)
            }

            // 先记尝试时刻再发请求：即使进程被杀，也不会在退避窗口内重复打上游。
            lastAttemptAt = now
            store.write(KEY_LAST_ATTEMPT_AT, now.toString())

            val targets = runCatching { selectTargets() }.getOrElse { error ->
                log("自动续期：选目标失败：${error.message}")
                return AutoRenewReport(
                    AutoRenewOutcome.FAILED,
                    messages = listOf(error.message ?: "选目标失败"),
                )
            }
            if (targets.isEmpty()) {
                // 没账号不该占用退避窗口，否则用户加完账号还要等一个周期。
                lastAttemptAt = -1L
                store.delete(KEY_LAST_ATTEMPT_AT)
                log("自动续期：没有可续期的账号，跳过")
                return AutoRenewReport(AutoRenewOutcome.NO_TARGETS)
            }

            log("自动续期：本轮巡检 ${targets.size} 个账号（force=$force）")
            val results = runCatching { execute(targets) }.getOrElse { error ->
                log("自动续期：执行异常：${error.message}")
                return AutoRenewReport(
                    AutoRenewOutcome.FAILED,
                    targetCount = targets.size,
                    failed = targets.size,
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

            if (failed == 0) {
                lastSuccessAt = now
                store.write(KEY_LAST_SUCCESS_AT, now.toString())
                log("自动续期：全部处理完成（续期 $renewed / 跳过 $skipped），${interval / 60_000} 分钟后再巡检")
            } else {
                log("自动续期：续期 $renewed、跳过 $skipped、失败 $failed，${retryIntervalMs / 60_000} 分钟后重试")
            }
            return AutoRenewReport(
                outcome = AutoRenewOutcome.EXECUTED,
                targetCount = results.size,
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
