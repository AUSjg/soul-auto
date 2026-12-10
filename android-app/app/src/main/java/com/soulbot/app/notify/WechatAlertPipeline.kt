package com.soulbot.app.notify

import android.content.Context
import android.util.Log
import com.soulbot.app.data.RelationshipDatabase
import com.soulbot.app.conversation.RelationshipEngine
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * 微信导流事件推送（移植自商业版的 WechatNotification 管线）。
 *
 * 商业版做法：聊到加微信事件 → 云端 → 推送到你绑定的微信/邮箱。
 * 我们的做法：本地检测到事件 → 直接调 Server酱/PushPlus/企业微信 webhook 推送。
 *
 * 触发的事件类型：
 *  - 对方给了微信号（最重要！要立刻人工接管去加）
 *  - 对方同意加微信（等着我给号）
 *  - 对方拒绝加微信（标记 cooldown，短期内不再提）
 *  - 对方发出约会信号（见面/约饭）
 */
object WechatAlertPipeline {
    private const val TAG = "WechatAlert"
    private val io = Executors.newSingleThreadExecutor()

    enum class Event { WECHAT_GIVEN, WECHAT_AGREED, WECHAT_REFUSED, DATE_SIGNAL }

    private val dateSignalPattern = Regex(
        "见面|约饭|约出来|出来玩|喝咖啡|吃个饭|一起.*(?:玩|吃|喝)|什么时候见|面基"
    )

    /** 在每次读取到对方新消息后调用 */
    fun onIncomingMessages(
        context: Context,
        contactName: String,
        incomingTexts: List<String>,
        db: RelationshipDatabase,
    ) {
        for (text in incomingTexts) {
            val S = RelationshipEngine.LocalSignals
            when {
                S.detectsWechatGiven(text) -> {
                    val wxid = S.extractWechatId(text).orEmpty()
                    db.markExchanged(contactName)
                    push(context, Event.WECHAT_GIVEN, contactName,
                        "对方给了微信号：$wxid\n原文：${text.take(80)}\n👉 尽快手动去加")
                }
                S.detectsRefusal(text) && S.detectsWechatMention(text) -> {
                    db.markRefused(contactName)
                    push(context, Event.WECHAT_REFUSED, contactName,
                        "对方拒绝了加微信\n原文：${text.take(80)}")
                }
                S.detectsWechatMention(text) && Regex("可以|好呀|行啊|加吧|嗯加|好啊").containsMatchIn(text) -> {
                    db.markInvite(contactName) // 视为同意，标记已邀/待交换
                    push(context, Event.WECHAT_AGREED, contactName,
                        "对方似乎同意加微信\n原文：${text.take(80)}\n👉 可以发你的微信号了")
                }
                dateSignalPattern.containsMatchIn(text) -> {
                    push(context, Event.DATE_SIGNAL, contactName,
                        "对方有约会信号\n原文：${text.take(80)}\n👉 建议人工接管")
                }
            }
        }
    }

    /** 我发出微信号后对方回了「加了/已加」→ 闭环确认 */
    fun onExchangeConfirmed(context: Context, contactName: String, text: String,
                            db: RelationshipDatabase) {
        if (Regex("加了|已加|加你了|通过一下|申请啦|发送了").containsMatchIn(text)) {
            db.markExchanged(contactName)
            push(context, Event.WECHAT_GIVEN, contactName,
                "对方说已加你微信，记得去通过验证\n原文：${text.take(80)}")
        }
    }

    // ===== 推送通道 =====

    private fun push(context: Context,
                     event: Event, contact: String, body: String) {
        val title = when (event) {
            Event.WECHAT_GIVEN   -> "🟢 Soul导流成功：$contact"
            Event.WECHAT_AGREED  -> "🟡 Soul可以加微信：$contact"
            Event.WECHAT_REFUSED -> "🔴 Soul加微信被拒：$contact"
            Event.DATE_SIGNAL    -> "💜 Soul约会信号：$contact"
        }
        io.submit {
            val sent = mutableListOf<String>()
            if (pushServerChan(context, title, body)) sent += "serverchan"
            if (pushPushPlus(context, title, body)) sent += "pushplus"
            if (pushWecomWebhook(context, "$title\n$body")) sent += "wecom"
            Log.i(TAG, "push event=$event contact=$contact via=$sent")
        }
    }

    private fun cfg(ctx: Context) = ctx.getSharedPreferences("notify_channels", Context.MODE_PRIVATE)

    private fun pushServerChan(ctx: Context, title: String, body: String): Boolean {
        val key = cfg(ctx).getString("serverchan_key", "") ?: ""
        if (key.isBlank()) return false
        return runCatching {
            val url = "https://sctapi.ftqq.com/$key.send" +
                "?title=${URLEncoder.encode(title, "UTF-8")}" +
                "&desp=${URLEncoder.encode(body, "UTF-8")}"
            URL(url).openConnection().let { it as HttpURLConnection
                it.connectTimeout = 8000; it.readTimeout = 8000
                it.responseCode in 200..299
            }
        }.getOrDefault(false)
    }

    private fun pushPushPlus(ctx: Context, title: String, body: String): Boolean {
        val token = cfg(ctx).getString("pushplus_token", "") ?: ""
        if (token.isBlank()) return false
        return runCatching {
            val c = URL("https://www.pushplus.plus/send").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.outputStream.write(
                """{"token":"$token","title":"${title.jsonEsc()}","content":"${body.jsonEsc()}"}"""
                    .toByteArray())
            c.responseCode in 200..299
        }.getOrDefault(false)
    }

    private fun pushWecomWebhook(ctx: Context, text: String): Boolean {
        val hook = cfg(ctx).getString("wecom_webhook", "") ?: ""
        if (hook.isBlank()) return false
        return runCatching {
            val c = URL(hook).openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.outputStream.write(
                """{"msgtype":"text","text":{"content":"${text.jsonEsc()}"}}""".toByteArray())
            c.responseCode in 200..299
        }.getOrDefault(false)
    }

    private fun String.jsonEsc() = replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "")
}
