package com.dsh.aihub

import android.util.Log
import org.json.JSONObject

/**
 * 按模型的账号故障转移状态。
 *
 * <p><b>解决什么问题</b>：原来遇到失败就冷却账号，但「额度耗尽」和「临时错误」
 * 是两种完全不同的情况 —— 额度耗尽的账号冷却到期后仍会被选中，白白浪费一次请求。
 * 原版 workbuddy2api v2.0.8 用 `error_outcome()` 做这个区分，实测有效。</p>
 *
 * <p><b>两档处理</b>：</p>
 * <ul>
 *   <li><b>QUOTA</b>（额度/积分耗尽）：立即标记该账号不可用，本请求内不再尝试</li>
 *   <li><b>ERROR</b>（网络抖动、5xx）：累计到 [ERROR_THRESHOLD] 次才标记，
 *       避免一次偶发失败就放弃一个健康账号</li>
 * </ul>
 *
 * <p><b>状态为什么放内存</b>：这是「本次请求链」的临时决策，
 * 不同请求各自独立才不会互相污染。持久化的账号冷却由
 * [NativeStore.markAccountFailure] 负责，两者互补。</p>
 */
object FailoverState {

    private const val TAG = "FailoverState"

    /** 连续失败多少次才判定账号不可用（与原版 `counts[pair] < 5` 一致） */
    const val ERROR_THRESHOLD = 5

    /** 失败类型 */
    enum class FailKind {
        /** 额度/积分耗尽：无重试价值，立即换号 */
        QUOTA,

        /** 其它错误：累计到阈值才换号 */
        ERROR,

        /** 成功：清零计数 */
        SUCCESS
    }

    /**
     * 单个 (模型, 账号) 组合的状态。
     *
     * <p>key 用 `model` 而不是全局：同一个账号在 A 模型上额度耗尽，
     * 不代表 B 模型也不可用（不同模型走不同配额池）。</p>
     */
    private class ModelState {
        /** 已被判定不可用的账号 key */
        val failed = mutableSetOf<String>()

        /** 连续失败计数：accountKey -> count */
        val counts = mutableMapOf<String, Int>()

        /** 当前选中的账号；null 表示还没选过 */
        var current: String? = null
    }

    private val states = mutableMapOf<String, ModelState>()
    private val lock = Any()

    /**
     * 选一个可用账号。
     *
     * <p>优先返回上次选中的（保持粘性，避免每次请求都换号导致会话上下文丢失），
     * 它已被标记失败时才从 [candidates] 里挑第一个未失败的。</p>
     *
     * @param model      模型名
     * @param candidates 候选账号 key 列表（按优先级排好序）
     * @return 选中的账号 key；全部失败时返回 null
     */
    fun choose(model: String, candidates: List<String>): String? = synchronized(lock) {
        if (candidates.isEmpty()) return null
        val st = states.getOrPut(model) { ModelState() }

        // ① 优先沿用上次的选择，但必须是仍然可用且在候选里的
        st.current?.let { cur ->
            if (cur in candidates && cur !in st.failed) return cur
        }

        // ② 挑第一个未失败的
        val picked = candidates.firstOrNull { it !in st.failed }
        if (picked == null) {
            Log.w(TAG, "模型 $model 的所有候选账号均不可用（${candidates.size} 个）")
            return null
        }
        st.current = picked
        return picked
    }

    /**
     * 记录一次请求结果。
     *
     * @param model    模型名
     * @param account  实际使用的账号 key
     * @param outcome  结果类型
     */
    fun record(model: String, account: String, outcome: FailKind) {
        synchronized(lock) {
            val st = states[model] ?: return@synchronized
            // 只接受「当前选中账号」的记录，避免并发请求互相干扰
            if (st.current != account) return@synchronized

        when (outcome) {
            FailKind.SUCCESS -> {
                st.counts[account] = 0
            }
            FailKind.QUOTA -> {
                // 额度耗尽：立即判死，不浪费后续请求
                st.failed += account
                st.current = null
                Log.i(TAG, "模型 $model 账号 $account 额度耗尽，标记为不可用")
            }
            FailKind.ERROR -> {
                val n = (st.counts[account] ?: 0) + 1
                st.counts[account] = n
                if (n >= ERROR_THRESHOLD) {
                    st.failed += account
                    st.current = null
                    Log.i(TAG, "模型 $model 账号 $account 连续失败 $n 次，标记为不可用")
                }
            }
            }
        }
    }

    /** 清掉某个模型的状态（配置变更 / 手动重试时用） */
    fun reset(model: String? = null) = synchronized(lock) {
        if (model == null) states.clear() else states.remove(model)
    }

    /**
     * 判断错误响应是否属于「额度耗尽」。
     *
     * <p>判定口径刻意放宽：上游措辞不稳定（中英混杂、字段名各异），
     * 逐字精确匹配必然漏判。宁可把个别临时错误误判为额度耗尽
     * （代价是本次请求少试一个号），也不要漏判导致反复撞同一个耗尽的账号。</p>
     *
     * @param httpCode HTTP 状态码
     * @param body     响应体（非流式）或首个错误事件（流式）
     */
    fun classify(httpCode: Int, body: String?): FailKind {
        if (httpCode in 200..299) return FailKind.SUCCESS

        // 401/403 通常是凭证问题，与额度无关，按普通错误处理
        if (httpCode == 401 || httpCode == 403) return FailKind.ERROR

        val text = body.orEmpty().lowercase()
        if (text.isEmpty()) return FailKind.ERROR

        // 额度耗尽的关键词。前四个是英文接口常见措辞，
        // 后三个是中文上游的（实测 workbuddy 会返回「额度耗尽」）。
        val quotaWords = listOf(
            "insufficient_quota",
            "quota exceeded",
            "quota_exceeded",
            "credits exhausted",
            "credit exhausted",
            "余额不足",
            "额度耗尽",
            "积分不足",
            "额度不足",
            // 少数上游用 402 表示需要付费
        )
        if (quotaWords.any { text.contains(it) }) return FailKind.QUOTA
        if (httpCode == 402) return FailKind.QUOTA

        return FailKind.ERROR
    }

    /**
     * 从 SSE 流的一个 data 事件里检测错误。
     *
     * <p>为什么需要：HTTP 200 不代表成功 —— 上游可能在流里吐一条
     * `{"error": {...}}` 然后结束。只看状态码会误判为成功，
     * 于是额度耗尽的账号不被标记，下次还被选中。</p>
     *
     * @return 检测到的失败类型；无错误返回 null
     */
    fun detectStreamError(data: String): FailKind? {
        if (data.isBlank() || data == "[DONE]") return null
        return runCatching {
            val obj = JSONObject(data)
            // 两种形态：{"error": {...}} 或 {"type":"response.failed","response":{"error":{...}}}
            val error = obj.optJSONObject("error")
                ?: obj.optJSONObject("response")?.optJSONObject("error")
                ?: return null
            val text = error.toString().lowercase()
            val code = error.optInt("code", 0)

            // 上游约定的额度耗尽码（参考 workbuddy2api 的 4008/1005）
            if (code == 4008 || code == 1005) return FailKind.QUOTA

            val quotaWords = listOf(
                "insufficient_quota", "quota exceeded", "credits exhausted",
                "余额不足", "额度耗尽", "积分不足"
            )
            if (quotaWords.any { text.contains(it) }) FailKind.QUOTA else FailKind.ERROR
        }.getOrNull()
    }
}
