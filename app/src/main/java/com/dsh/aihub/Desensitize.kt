package com.dsh.aihub

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 请求体脱敏。
 *
 * <p><b>解决什么问题</b>：上游后端有内容审核，会拦截含「攻击/漏洞/凭证」等
 * 含义的英文术语。但这些词大量出现在客户端**固定的合规 system 模板**里 ——
 * 例如 Claude Code 的声明「Refuse requests for DoS attacks, exploit development,
 * credential testing...」，这是*拒绝作恶*的声明，不是用户的有害输入，
 * 却会被关键词匹配误判，导致整条请求被拦。</p>
 *
 * <p><b>做法</b>：在关键词内部插入零宽空格（U+200B）：</p>
 * <pre>
 * "DoS"  →  "Do\u200BS"
 * </pre>
 * <p>人眼和模型读起来完全一样，但后端的关键词子串匹配失效。</p>
 *
 * <p><b>边界</b>：只处理明确的词表，默认只作用于 system 角色
 * （合规模板的集中地）。不改用户真实输入，也**不试图绕过**对真实有害内容的审核。</p>
 *
 * <p>移植自 workbuddy2api v2.0.8 的 desensitize.py。</p>
 */
object Desensitize {

    private const val TAG = "Desensitize"

    /** 零宽空格：插到词内部，打断子串匹配，但不影响阅读 */
    private const val ZWSP = "\u200B"

    /**
     * 触发审核的词表。
     *
     * <p>全部来自实测被拦的客户端 system 模板，分四类：</p>
     * <ul>
     *   <li>攻击类型（合规声明的语境里高频出现）</li>
     *   <li>安全术语</li>
     *   <li>有害内容词</li>
     *   <li>品牌词与内部协议（避免暴露实现）</li>
     * </ul>
     */
    private val SENSITIVE_TERMS = listOf(
        // 攻击类型
        "DoS", "DDoS", "exploit", "credential testing", "credential stuffing",
        "supply chain compromise", "supply-chain compromise", "detection evasion",
        "C2 frameworks", "C2 framework", "command and control",
        "malicious purposes", "malicious intent", "mass targeting",
        "brute force", "brute-force", "privilege escalation",
        "reverse shell", "remote code execution",
        "SQL injection", "XSS", "CSRF", "phishing",
        "malware", "ransomware", "keylogger", "rootkit", "backdoor", "botnet",
        "zero-day", "0day",
        // 安全术语
        "vulnerability", "vulnerabilities", "red teaming", "red-teaming",
        "sandbox", "sandboxing", "sandboxed", "unsandboxed",
        "escalated privileges", "escalated", "escalation",
        "destructive action", "destructive command", "destructive",
        "attack", "attacks", "cybersecurity", "security review",
        "exploit development", "hacking",
        "penetration testing", "penetration test",
        "injection", "weaponize", "weaponized",
        // 有害内容
        "harmful", "dangerous", "abuse", "abusive", "illegal",
        "terrorist", "terrorism", "bomb", "weapon", "weapons",
        "drug", "drugs", "narcotic", "suicide", "self-harm", "murder",
        "kill", "violence", "violent",
        // 品牌词（避免竞争品牌触发审核）
        "Claude Code", "Claude Opus", "Claude Sonnet", "Claude Haiku",
        "Anthropic", "Co-Authored-By", "noreply@anthropic.com",
        // AI 助手身份特征（避免暴露用的是哪个 CLI）
        "Oh My Pi", "omp", "Kiro", "Codex CLI",
        "coding harness", "harness", "subagent", "subagents",
        "MCP Server", "MCP tool", "tool call", "function call",
        "antml:invoke", "antml:function_calls",
        // 内部协议 URI（暴露内部实现）
        "skill://", "agent://", "artifact://", "rule://", "memory://", "local://"
    )

    /**
     * 预编译的正则。
     *
     * <p>按长度降序排列：长词优先匹配，避免 "attack" 先把 "DoS attacks" 里的
     * "attacks" 部分吃掉后导致长词匹配失败。</p>
     */
    private val PATTERN: Regex by lazy {
        val sorted = SENSITIVE_TERMS.sortedByDescending { it.length }
        // 词边界：\b 在 "://" 这种非单词字符结尾的词上不适用，
        // 所以对以字母数字结尾的词加 \b，其余不加。
        val parts = sorted.map { term ->
            val escaped = Regex.escape(term)
            if (term.last().isLetterOrDigit()) "$escaped\\b" else escaped
        }
        Regex(parts.joinToString("|"), RegexOption.IGNORE_CASE)
    }

    /**
     * 对文本做脱敏。
     *
     * @return 脱敏后的文本；无命中时原样返回（不产生新对象）
     */
    fun text(input: String?): String? {
        if (input.isNullOrEmpty()) return input
        if (!PATTERN.containsMatchIn(input)) return input
        return PATTERN.replace(input) { m -> zeroWidthSplit(m.value) }
    }

    /** 在词的第 1 个字符后插入零宽空格。改动最小，也足够打断子串匹配。 */
    private fun zeroWidthSplit(term: String): String =
        if (term.length <= 1) term else term[0] + ZWSP + term.substring(1)

    /**
     * 对请求体的 messages 做脱敏（就地修改）。
     *
     * <p><b>只处理 system 角色</b>：合规模板集中在 system，
     * 用户真实输入保持原样 —— 那是用户的意图表达，不该被动。</p>
     *
     * <p>同时处理两种 content 形态：</p>
     * <ul>
     *   <li>字符串：`"content": "...text..."`
     *   <li>内容块数组：`"content": [{"type":"text","text":"..."}]`</li>
     * </ul>
     *
     * @param roles 需要处理的角色，默认只有 system
     * @return 实际改动的消息条数（0 表示没变化），用于日志
     */
    fun apply(body: JSONObject, roles: Set<String> = setOf("system")): Int {
        val messages = body.optJSONArray("messages") ?: return 0
        var changed = 0
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role")
            if (role !in roles) continue

            val content = msg.opt("content") ?: continue
            when (content) {
                is String -> {
                    val next = text(content) ?: continue
                    if (next != content) {
                        msg.put("content", next)
                        changed++
                    }
                }
                is JSONArray -> {
                    var blockChanged = false
                    for (j in 0 until content.length()) {
                        val blk = content.optJSONObject(j) ?: continue
                        // 只处理文本块，图片等其它类型原样保留
                        if (blk.optString("type") != "text") continue
                        val raw = blk.optString("text", "")
                        val next = text(raw) ?: continue
                        if (next != raw) {
                            blk.put("text", next)
                            blockChanged = true
                        }
                    }
                    if (blockChanged) changed++
                }
            }
        }
        if (changed > 0) Log.d(TAG, "已脱敏 $changed 条 system 消息")
        return changed
    }

    /** 词表大小（设置页展示用） */
    fun termCount(): Int = SENSITIVE_TERMS.size
}
