package com.soulbot.app.workflow

import android.content.Context
import com.soulbot.app.data.PhotoExchangePool
import com.soulbot.app.automation.PhotoShareSender
import com.soulbot.app.logging.RuntimeLog

/**
 * 照片交换工作流（移植自商业版 platform.agent 的 SoulPhotoExchange 策略）。
 *
 * 在聊天中决定什么时候该发照片，以及怎么发：
 *   - 对方刚发了照片（对方先发起交换）→ 回发一张（最基本的礼貌）
 *   - 关系热度够(>=40)且从没发过照片 → 主动破冰发一张
 *   - 对方明确要照片（"看看你""有照片吗""发张图"）→ 回应
 *
 * 发送方式：Android 系统分享（PhotoShareSender），Soul 自己接管发送。
 */
object PhotoExchangeWorkflow {

    private val ASK_PHOTO = Regex(
        "看看你|有照片吗|发张图|发个照片|看看你长什么样|照片呢|看下照片|自拍|爆照|有图吗|看看照片"
    )
    private val INCOMING_IMAGE = Regex(
        "\\[图片\\]|\\[照片\\]|\\[图片消息\\]|\\[对方发来一张图片\\]|\\[对方有一条未读消息.*图片\\]"
    )

    /**
     * 在每轮读到来信后调用：判断是否需要发照片。
     * 返回建议：SEND_NOW（现在就发）/ ASK_FIRST（先问）/ SKIP（不发）。
     */
    fun decide(ctx: Context, contactName: String, incomingTexts: List<String>,
               relationshipScore: Int): Action {
        val pool = PhotoExchangePool.get(ctx)
        val state = pool.contactState(contactName)

        // 对方发了照片而我们还没回过 → 最优先：回发一张
        val theySentPhoto = incomingTexts.any { INCOMING_IMAGE.containsMatchIn(it) }
        if (theySentPhoto && state.sentPhotoIds.isEmpty() && !pool.poolEmpty()) return Action.SEND_NOW

        // 对方明确要照片
        val theyAsked = incomingTexts.any { ASK_PHOTO.containsMatchIn(it) }
        if (theyAsked && state.sentPhotoIds.isEmpty() && !pool.poolEmpty())
            return Action.SEND_NOW

        // 关系热度够 + 从没发过 → 主动破冰
        if (pool.shouldSendPhoto(contactName, relationshipScore) &&
            state.sentPhotoIds.isEmpty()) return Action.SEND_NOW

        return Action.SKIP
    }

    /** 执行发送 */
    fun send(ctx: Context, contactName: String): Boolean =
        PhotoShareSender.sendFromPool(ctx, contactName)

    enum class Action { SEND_NOW, ASK_FIRST, SKIP }
}
