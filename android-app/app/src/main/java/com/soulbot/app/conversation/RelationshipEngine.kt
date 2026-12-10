package com.soulbot.app.conversation

import com.soulbot.app.data.RelationshipDatabase
import com.soulbot.app.data.RelationshipDatabase.RelationshipState
import com.soulbot.app.data.RelationshipDatabase.Assessment
import org.json.JSONObject

/**
 * 关系评估引擎（移植自商业版 platform.agent 的 AI assessment 机制）。
 *
 * 每轮对话后调用一次：把最近对话 + 当前关系状态喂给 LLM，
 * 让它输出结构化的关系评估（评分增量、阶段、建议动作），写回数据库。
 *
 * 与 ReplyPipeline（生成下一条回复）不同——这个引擎回答的是
 * 「这段关系到哪一步了、下一步该怎么推进、该不该暂停」。
 */
object RelationshipEngine {

    /** 评估触发条件：每 N 轮对方消息评估一次，避免每句都调模型 */
    fun shouldAssess(state: RelationshipState?, incomingCount: Int): Boolean {
        if (state == null) return incomingCount >= 3          // 新联系人聊满3轮才评
        if (state.replyPaused) return false
        // 已有评估且只多了1-2条消息，不重复评估
        return incomingCount > 0 && incomingCount % 3 == 0
    }

    /** 构造发给 LLM 的评估 prompt */
    fun buildPrompt(
        contactName: String,
        thread: List<Pair<String, String>>,
        state: RelationshipState?,
        selfPersona: String,
    ): String {
        val recent = thread.takeLast(20).joinToString("\n") { (role, text) ->
            (if (role == "in") "对方" else "我") + "：" + text
        }
        val cur = state?.let {
            "当前评分=${it.score}，阶段=${it.stage}，已执行动作=${it.executedActions}，" +
            "加微信状态=${it.contactExchangeStatus.ifBlank{"未提"}}"
        } ?: "新联系人，尚无评估记录"

        return """你是社交关系分析师。根据聊天记录，评估「我」和「$contactName」这段 Soul 匹配关系的当前状态。

我的人设：$selfPersona

当前关系状态：$cur

最近对话：
$recent

请严格输出 JSON（不要输出其他文字）：
{
  "score_delta": <-20到+20的整数，本段对话对亲密度的影响>,
  "stage": "<initial/warming/engaged/intimate/exchanged/cold/dead 之一>",
  "signals": ["<观察到的关键信号，最多3条>"],
  "guidance": "<给我的下一步建议，一句话>",
  "suggested_action": "<reply/invite_wechat/pause/backoff/wait 之一>",
  "reason": "<建议该动作的理由，一句话>"
}

评估规则：
- 对方回复积极、主动提问、用表情、分享个人信息 → score 正
- 对方回复敷衍(嗯/哦/哈哈)、间隔变长、回避话题 → score 负
- 对方明确表达不想继续 → stage=cold，suggested_action=pause
- 氛围到了(暧昧/互相欣赏/主动要微信) → 可 suggested_action=invite_wechat
- 对方发过微信号或同意加 → stage=exchanged
- 我连续3条以上回复对方都没回 → suggested_action=backoff
- 只输出 JSON，不要输出分析过程"""
    }

    /** 解析 LLM 返回的 JSON 为 Assessment */
    fun parse(contactName: String, llmOutput: String): Assessment? {
        return try {
            val clean = llmOutput.trim()
                .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val j = JSONObject(clean)
            Assessment(
                contactName = contactName,
                score = j.optInt("score_delta", 0).coerceIn(-20, 20),
                stage = j.optString("stage", ""),
                signals = j.optJSONArray("signals")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList(),
                guidance = j.optString("guidance", ""),
                suggestedAction = j.optString("suggested_action", ""),
                reason = j.optString("reason", ""),
            )
        } catch (_: Exception) { null }
    }

    /** 应用评估结果到数据库 */
    fun apply(db: RelationshipDatabase, contactName: String, a: Assessment) {
        db.applyAssessment(contactName, a)
        when (a.suggestedAction) {
            "invite_wechat" -> {
                if (!db.inviteOnCooldown(contactName) && !db.inviteBlocked(contactName)) {
                    // 不自动执行，只标记建议——由发送管线决定是否插入邀约话术
                }
            }
            "pause" -> db.setPaused(contactName, true, a.reason)
            "backoff" -> db.setPaused(contactName, false) // 不暂停但降低优先级
        }
    }

    /** 快速本地信号检测（不调模型，用于实时拦截加微信/拒绝信号） */
    object LocalSignals {
        private val wechatPattern = Regex(
            "(?:你)?\\s*(?:的)?\\s*(?:微信(?:号)?|薇信|v信|wechat|weixin|vx|wx|v(?=\\s|[:：=]))" +
            "|加\\s*(?:你|我)?\\s*(?:个)?\\s*v"
        , RegexOption.IGNORE_CASE)

        private val refusePattern = Regex(
            "不加微信|不加好友|不留微信|不加你|不交换联系方式|不用加|不想加|" +
            "别再联系|不要再联系|别联系我|别烦我|不想再聊|停止联系|拉黑我|" +
            "不见面|不想见|不方便见|不出来|不约|拒绝见面"
        )

        private val giveWechatPattern = Regex(
            "(?:我的?|加我|加这个)\\s*(?:微信|v|wx|vx)\\s*(?:是|号)?[:：]?\\s*[a-zA-Z][a-zA-Z0-9_-]{5,19}",
            RegexOption.IGNORE_CASE
        )

        fun detectsWechatMention(text: String) = wechatPattern.containsMatchIn(text)
        fun detectsRefusal(text: String) = refusePattern.containsMatchIn(text)
        fun detectsWechatGiven(text: String) = giveWechatPattern.containsMatchIn(text)

        /** 从对方消息中提取微信号 */
        fun extractWechatId(text: String): String? {
            val m = giveWechatPattern.find(text) ?: return null
            return Regex("[a-zA-Z][a-zA-Z0-9_-]{5,19}")
                .find(m.value)?.value
        }
    }
}
