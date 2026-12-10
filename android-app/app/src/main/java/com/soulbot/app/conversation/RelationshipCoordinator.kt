package com.soulbot.app.conversation

import android.content.Context
import android.util.Log
import com.soulbot.app.data.RelationshipDatabase
import com.soulbot.app.data.PersonaProfile
import com.soulbot.app.notify.WechatAlertPipeline
import com.soulbot.app.workflow.PhotoExchangeWorkflow
import com.soulbot.app.logging.RuntimeLog

/**
 * 关系经营协调器——把关系评估引擎和微信推送接进 SoulBot 现有流程。
 *
 * 接入点：SoulBotService.recordAutomatedInteraction()（每次 AI 发出回复后）
 * 和读到来信的扫描循环（检测对方新消息里的关键事件）。
 *
 * 用法（在 SoulBotService 里，均为同步调用，IO 走内部线程池）：
 *   1) onIncoming(contactName, newIncomingTexts)  — 检测事件+记录来信
 *   2) injectContext(contactName)                 — 生成回复时注入关系上下文
 *   3) suggestedAction(contactName)               — 发送前查建议动作
 *   4) maybeAssessAsync(contactName, thread, llmCall) — 按频率触发 LLM 评估
 */
class RelationshipCoordinator(private val context: Context) {
    private val db by lazy { RelationshipDatabase.get(context) }
    private val persona by lazy { PersonaProfile.load(context) }

    /** 收到对方新消息时调用：跑本地信号检测 + 记录来信时间 */
    fun onIncoming(contactName: String, incomingTexts: List<String>) {
        if (incomingTexts.isEmpty()) return
        val st = db.get(contactName) ?: RelationshipDatabase.RelationshipState(contactName)
        db.upsert(st.copy(lastIncomingAt = System.currentTimeMillis()))
        WechatAlertPipeline.onIncomingMessages(context, contactName, incomingTexts, db)
        for (t in incomingTexts) {
            WechatAlertPipeline.onExchangeConfirmed(context, contactName, t, db)
        }
        // 照片交换决策：对方发了照片/要照片时自动发送或提醒
        val score = st.score
        when (PhotoExchangeWorkflow.decide(context, contactName, incomingTexts, score)) {
            PhotoExchangeWorkflow.Action.SEND_NOW -> {
                val sent = PhotoExchangeWorkflow.send(context, contactName)
                RuntimeLog.record(context,
                    "photo exchange auto-sent; contact=$contactName; result=$sent")
            }
            PhotoExchangeWorkflow.Action.ASK_FIRST -> {
                // 对方要了但我们不发——推给用户决定
                Log.i("RelCoordinator", "photo requested by $contactName; notified user")
            }
            PhotoExchangeWorkflow.Action.SKIP -> Unit
        }
    }

    /**
     * 生成回复时调用：把关系状态 + 人设档案注入上下文。
     * 返回追加到现有 personalizationContext 后的文本。
     */
    fun injectContext(contactName: String): String {
        val st = db.get(contactName) ?: return persona.toPromptBlock()
        return buildString {
            append(persona.toPromptBlock()).append("\n\n")
            append("【与 $contactName 的关系状态】\n")
            append("亲密度评分：${st.score}（-100~100）\n")
            append("所处阶段：${stageName(st.stage)}\n")
            if (st.aiAssessment.isNotBlank()) append("AI 评估：${st.aiAssessment}\n")
            if (st.contactExchangeStatus.isNotBlank())
                append("加微信进度：${exchangeStatusName(st.contactExchangeStatus)}\n")
            if (st.executedActions.isNotEmpty())
                append("已做过的推进：${st.executedActions.joinToString("、")}\n")
            append("【回复指导】")
            append(when {
                st.score >= 60 -> "关系很好，可以自然推进（暗示见面/加微信，别太急）"
                st.score >= 20 -> "互动不错，保持热度，分享个人细节拉近距离"
                st.score >= -20 -> "还在破冰期，找共同话题，别查户口"
                st.score >= -60 -> "对方有点冷，降低回复频率，别纠缠"
                else -> "关系已冷，如果回就礼貌收尾，不强留"
            })
            val (action, _) = suggestedAction(contactName)
            if (action == "invite_wechat") {
                append("\n【推进建议】关系热度足够且加微信未在冷却期：本轮回复可以自然提出交换微信，一句带过，不施压。")
            }
        }
    }

    /** 发送前查建议动作：返回建议（reply/invite_wechat/pause/backoff）+ 提示 */
    fun suggestedAction(contactName: String): Pair<String, String> {
        val st = db.get(contactName) ?: return "reply" to ""
        if (st.replyPaused) return "pause" to st.pauseReason
        if (st.contactExchangeStatus == "exchanged") return "reply" to "已加微信，维持关系"
        val hot = st.score >= 40 && st.stage in listOf(
            RelationshipDatabase.STAGE_ENGAGED, RelationshipDatabase.STAGE_INTIMATE)
        if (hot && !db.inviteOnCooldown(contactName) && !db.inviteBlocked(contactName))
            return "invite_wechat" to "关系热度够，可自然提加微信"
        return "reply" to ""
    }

    /**
     * 按频率异步触发 LLM 关系评估（不阻塞发送线程）。
     * llmCall 由调用方提供（复用现有模型管线），入参是 prompt，返回 LLM 文本。
     */
    fun maybeAssessAsync(
        contactName: String,
        thread: List<Pair<String, String>>,
        llmCall: (String) -> String?,
    ) {
        val incomingCount = thread.count { it.first == "in" }
        if (!RelationshipEngine.shouldAssess(db.get(contactName), incomingCount)) return
        Thread {
            try {
                val prompt = RelationshipEngine.buildPrompt(
                    contactName, thread, db.get(contactName), persona.toPromptBlock())
                val json = llmCall(prompt) ?: return@Thread
                val a = RelationshipEngine.parse(contactName, json) ?: return@Thread
                RelationshipEngine.apply(db, contactName, a)
                Log.i("RelCoordinator", "assessed $contactName score+=${a.score} stage=${a.stage}")
            } catch (t: Throwable) {
                Log.w("RelCoordinator", "assess failed", t)
            }
        }.start()
    }

    private fun stageName(s: String) = mapOf(
        RelationshipDatabase.STAGE_INITIAL to "刚匹配",
        RelationshipDatabase.STAGE_WARMING to "聊起来了",
        RelationshipDatabase.STAGE_ENGAGED to "互动积极",
        RelationshipDatabase.STAGE_INTIMATE to "暧昧深入",
        RelationshipDatabase.STAGE_EXCHANGED to "已加微信",
        RelationshipDatabase.STAGE_COLD to "对方冷淡",
        RelationshipDatabase.STAGE_DEAD to "已结束",
    )[s] ?: s

    private fun exchangeStatusName(s: String) = mapOf(
        "invited" to "已提出加微信（等对方回应）",
        "exchanged" to "已加上微信",
        "refused" to "对方拒绝了",
    )[s] ?: s
}
