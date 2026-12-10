package com.soulbot.app.workflow.square

import com.soulbot.app.logging.RuntimeLog
import com.soulbot.app.accessibility.*
import com.soulbot.app.automation.*
import com.soulbot.app.conversation.*
import com.soulbot.app.data.*
import com.soulbot.app.model.*
import com.soulbot.app.policy.*

import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect

/**
 * 广场评论引流（移植自商业版 platform.agent 的 SquareComment 能力）。
 *
 * 与 SoulSquareWorkflow（点头像进私聊）不同——这个走「公开评论」路线：
 * 刷广场 → 找有正文的动态 → 写一条简短评论 → 对方看到后可能点进你主页/私聊。
 *
 * 价值：不需要进入对方主页就能触达，一张动态就能留一个钩子，
 * 评论是公开的所以曝光量比私聊大，且不消耗私聊打招呼次数。
 */
internal class SquareCommentWorkflow(private val host: SoulSquareHost) {

    data class CommentCandidate(
        val postKey: String,          // 动态唯一键（作者+正文摘要）
        val authorName: String,
        val postText: String,         // 动态正文（已过滤话题标签）
        val card: AccessibilityNodeInfo,
        val commentEntry: AccessibilityNodeInfo?, // 评论按钮/输入框节点
    )

    /** 一轮评论浏览：最多评论 maxPerRound 条动态 */
    fun runCommentRound(maxPerRound: Int = 3): Int {
        if (!host.isOnSquare()) return 0
        val channel = host.ensureLocalSquareChannel() ?: return 0
        var commented = 0
        var viewport = 0
        val seenPosts = mutableSetOf<String>()

        while (commented < maxPerRound && viewport < 4 && host.isRunning) {
            if (host.currentScreen() == SoulScreen.QIYU_POPUP || host.hasUnreadRedDot()) break
            val posts = readCommentablePosts(channel)
            val next = posts.firstOrNull { it.postKey !in seenPosts }

            if (next == null) {
                // 本屏没有可评论的新动态，下滑一屏
                host.swipeVertically(SoulAccessibilityIds.ID_SQUARE_PAGER, 0.76f, 0.50f, 650)
                host.sleep(SoulSquareTiming.SQUARE_SCROLL_SETTLE_MS)
                viewport++
                continue
            }

            seenPosts += next.postKey
            host.setNextStep("给「${next.authorName}」的动态写评论")
            if (commentOnPost(next)) commented++
            else {
                // 评论失败（可能进错页面/没找到评论入口），恢复继续
                if (!host.backToSquare()) return commented
            }
        }
        RuntimeLog.record(host.context,
            "square comment round finished; commented=$commented; viewports=$viewport")
        return commented
    }

    private fun readCommentablePosts(channel: String): List<CommentCandidate> {
        if (!host.isOnSquare() || host.selectedSquareChannel() != channel) return emptyList()
        val cards = host.findByIds(SoulAccessibilityIds.ID_SQUARE_CARD)
            .filter(host::isVisibleOnScreen)
            .sortedBy { host.rect(it).top }

        return cards.mapNotNull { card ->
            val text = host.descendantsById(card, SoulAccessibilityIds.ID_SQUARE_TEXT)
                .asSequence()
                .filter(host::isVisibleOnScreen)
                .map(host::textOf)
                .firstOrNull(String::isNotBlank)
                .orEmpty()
            if (text.isBlank()) return@mapNotNull null

            // 提取作者名（卡片内通常有昵称节点；拿不到就用正文哈希做 key）
            val author = host.descendantsById(card, "cn.soulapp.android:id/name")
                .asSequence().map(host::textOf).firstOrNull(String::isNotBlank)
                .orElse("")

            // 评论入口：评论图标/评论区（不同版本 id 可能不同，兜底找 text 为「评论」的节点）
            val commentEntry = findCommentEntry(card)

            // 正文清理：去掉末尾 #话题标签（破解版也这么干）
            val cleanText = text.replace(Regex("""#[^#\s]{1,20}"""), "").trim()
            if (cleanText.isBlank()) return@mapNotNull null

            CommentCandidate(
                postKey = "${author.take(20)}:${cleanText.take(40)}",
                authorName = author,
                postText = cleanText,
                card = card,
                commentEntry = commentEntry,
            )
        }
    }

    private fun findCommentEntry(card: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // 尝试几种可能的评论入口
        val candidates = listOf(
            "cn.soulapp.android:id/tv_comment_content",
            "cn.soulapp.android:id/tvComment",
            "cn.soulapp.android:id/comment",
            "cn.soulapp.android:id/tv_comment",
        )
        for (id in candidates) {
            host.descendantsById(card, id)
                .firstOrNull(host::isVisibleOnScreen)
                ?.let { return it }
        }
        // 兜底：卡片内找 text/desc 含「评论」的可点击节点
        return host.descendants(card).firstOrNull { node ->
            runCatching {
                node.isVisibleToUser && (host.textOf(node).contains("评论") ||
                    host.contentDescriptionOf(node).contains("评论")) &&
                    (node.isClickable || node.parent?.isClickable == true)
            }.getOrDefault(false)
        }
    }

    private fun commentOnPost(candidate: CommentCandidate): Boolean {
        val entry = candidate.commentEntry ?: return false
        if (!host.tapNode(entry)) return false
        host.sleep(1500)

        // 期望进入评论输入界面——找输入框
        val input = host.findById(SoulAccessibilityIds.ID_INPUT_BOX)
            ?: host.findById("cn.soulapp.android:id/editText")
            ?: host.findById("cn.soulapp.android:id/etInput")
            ?: host.findById("cn.soulapp.android:id/input")
        if (input == null) {
            RuntimeLog.record(host.context, "square comment input missing")
            host.pressBack(); host.sleep(800)
            return false
        }

        // 生成评论：围绕动态正文写一句自然回应
        val comment = generateComment(candidate) ?: run {
            host.pressBack(); host.sleep(800)
            return false
        }

        // 输入并发送（复用私聊的 setText 通道——host 需扩展）
        host.tapNode(input); host.sleep(300)
        if (!host.setTextInNode(input, comment)) {
            host.pressBack(); host.sleep(800)
            return false
        }
        host.sleep(400)
        val sendBtn = host.findById(SoulAccessibilityIds.ID_SEND_BUTTON)
            ?: host.findById("cn.soulapp.android:id/btn_send")
        if (sendBtn == null) { host.pressBack(); host.sleep(800); return false }
        host.tapNode(sendBtn); host.sleep(1500)

        RuntimeLog.record(host.context,
            "square comment sent; postKey=${candidate.postKey.hashCode().toUInt().toString(16)}; len=${comment.length}")
        // 评论完返回广场继续
        if (!host.backToSquare()) { host.pressBack(); host.sleep(800) }
        return true
    }

    private fun generateComment(c: CommentCandidate): String? {
        // 复用现有模型管线；prompt 按破解版的写法（围绕正文、忽略标签、一句自然回应）
        val prompt = """你在刷社交软件广场，看到这条动态。以普通网友的身份写一句自然、简短的评论（15-40字）。
只围绕正文回应，不要自我介绍，不要查户口，不要夸得太用力，不要输出解释，只输出一条评论。
像随手留言那种轻松随意的口吻。

动态正文：${c.postText.take(120)}"""
        // 走 SoulBot 的模型调用通道
        val client = com.soulbot.app.model.ModelClient
        val ep = com.soulbot.app.data.ModelEndpointPrefs.getEndpoints(host.context)
            .firstOrNull { com.soulbot.app.model.ModelEndpointRules.isRunnable(it) }?.normalized()
            ?: return null
        return client.chat(ep.apiKey, ep.baseUrl, ep.model,
            "你是写评论的助手，只输出可直接发的评论正文。",
            listOf("user" to prompt))
    }

}
