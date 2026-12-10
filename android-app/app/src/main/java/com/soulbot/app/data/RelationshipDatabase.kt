package com.soulbot.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * 关系经营状态库（移植自商业版 platform.agent 的 relationship_state 模型）。
 *
 * 每个联系人一行：当前亲密度评分、所处阶段、AI 评估摘要、
 * 已执行/已拦截的推进动作、加微信进度、回复是否暂停。
 *
 * 与 ConversationMemoryDatabase（记消息）不同，这个库记「关系」。
 */
class RelationshipDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "relationship.db", null, 1) {

    companion object {
        @Volatile private var instance: RelationshipDatabase? = null
        fun get(context: Context): RelationshipDatabase =
            instance ?: synchronized(this) {
                instance ?: RelationshipDatabase(context).also { instance = it }
            }

        // 关系阶段枚举（对应破解版 stage 字段）
        const val STAGE_INITIAL = "initial"       // 刚匹配
        const val STAGE_WARMING = "warming"       // 聊起来了
        const val STAGE_ENGAGED = "engaged"       // 互动积极
        const val STAGE_INTIMATE = "intimate"     // 暧昧/深入
        const val STAGE_EXCHANGED = "exchanged"   // 已加微信
        const val STAGE_COLD = "cold"             // 对方冷淡
        const val STAGE_DEAD = "dead"             // 已死亡/放弃
    }

    data class RelationshipState(
        val contactName: String,
        val score: Int = 0,                          // -100~100 亲密度评分
        val stage: String = STAGE_INITIAL,
        val lastScoreChangeAt: Long = 0L,
        val lastInviteAt: Long? = null,              // 上次提加微信时间
        val executedActions: List<String> = emptyList(),   // 已执行推进动作
        val blockedActions: List<String> = emptyList(),    // 被拦截动作
        val replyPaused: Boolean = false,            // AI 建议暂停回复
        val pauseReason: String = "",
        val lastIncomingAt: Long = 0L,               // 对方最后来信时间
        val lastColdnessPenaltyAt: Long? = null,     // 上次冷淡扣分时间
        val aiAssessment: String = "",               // AI 评估摘要文本
        val contactExchangeStatus: String = "",      // none/invited/exchanged/refused
        val updatedAt: Long = 0L,
    )

    data class Assessment(
        val score: Int,
        val stage: String,
        val signals: List<String> = emptyList(),     // 观察到的信号
        val guidance: String = "",                   // 下一步建议
        val suggestedAction: String = "",            // 建议动作：reply/invite_wechat/pause/backoff
        val reason: String = "",
        val at: Long = System.currentTimeMillis(),
        val contactName: String = "",
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS relationship_state (
                contact_name TEXT PRIMARY KEY,
                score INTEGER NOT NULL DEFAULT 0,
                stage TEXT NOT NULL DEFAULT 'initial',
                last_score_change_at INTEGER NOT NULL DEFAULT 0,
                last_invite_at INTEGER,
                executed_actions TEXT NOT NULL DEFAULT '[]',
                blocked_actions TEXT NOT NULL DEFAULT '[]',
                reply_paused INTEGER NOT NULL DEFAULT 0,
                pause_reason TEXT NOT NULL DEFAULT '',
                last_incoming_at INTEGER NOT NULL DEFAULT 0,
                last_coldness_penalty_at INTEGER,
                ai_assessment TEXT NOT NULL DEFAULT '',
                contact_exchange_status TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_relationship_paused " +
            "ON relationship_state(reply_paused)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_relationship_invite " +
            "ON relationship_state(last_invite_at)"
        )
        // 评分历史（比破解版多加：追踪评分变化轨迹，用于复盘）
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS score_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                contact_name TEXT NOT NULL,
                old_score INTEGER NOT NULL,
                new_score INTEGER NOT NULL,
                delta INTEGER NOT NULL,
                reason TEXT NOT NULL DEFAULT '',
                at INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_score_history_contact " +
            "ON score_history(contact_name, at DESC)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun get(contactName: String): RelationshipState? {
        readableDatabase.query(
            "relationship_state", null, "contact_name=?",
            arrayOf(contactName), null, null, null
        ).use { c ->
            if (!c.moveToFirst()) return null
            return RelationshipState(
                contactName = c.getString(0),
                score = c.getInt(1),
                stage = c.getString(2),
                lastScoreChangeAt = c.getLong(3),
                lastInviteAt = if (c.isNull(4)) null else c.getLong(4),
                executedActions = jsonArrayToList(c.getString(5)),
                blockedActions = jsonArrayToList(c.getString(6)),
                replyPaused = c.getInt(7) != 0,
                pauseReason = c.getString(8),
                lastIncomingAt = c.getLong(9),
                lastColdnessPenaltyAt = if (c.isNull(10)) null else c.getLong(10),
                aiAssessment = c.getString(11),
                contactExchangeStatus = c.getString(12),
                updatedAt = c.getLong(13),
            )
        }
    }

    fun upsert(state: RelationshipState) {
        val old = get(state.contactName)
        val v = ContentValues().apply {
            put("contact_name", state.contactName)
            put("score", state.score)
            put("stage", state.stage)
            put("last_score_change_at", state.lastScoreChangeAt)
            put("last_invite_at", state.lastInviteAt)
            put("executed_actions", JSONArray(state.executedActions).toString())
            put("blocked_actions", JSONArray(state.blockedActions).toString())
            put("reply_paused", if (state.replyPaused) 1 else 0)
            put("pause_reason", state.pauseReason)
            put("last_incoming_at", state.lastIncomingAt)
            put("last_coldness_penalty_at", state.lastColdnessPenaltyAt)
            put("ai_assessment", state.aiAssessment)
            put("contact_exchange_status", state.contactExchangeStatus)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(
            "relationship_state", null, v, SQLiteDatabase.CONFLICT_REPLACE
        )
        // 记录评分变化历史
        if (old != null && old.score != state.score) {
            writableDatabase.insert("score_history", null, ContentValues().apply {
                put("contact_name", state.contactName)
                put("old_score", old.score)
                put("new_score", state.score)
                put("delta", state.score - old.score)
                put("reason", state.aiAssessment.take(200))
                put("at", System.currentTimeMillis())
            })
        }
    }

    fun applyAssessment(contactName: String, a: Assessment) {
        val cur = get(contactName) ?: RelationshipState(contactName = contactName)
        upsert(cur.copy(
            score = (cur.score + a.score).coerceIn(-100, 100),
            stage = a.stage.ifBlank { cur.stage },
            lastScoreChangeAt = System.currentTimeMillis(),
            aiAssessment = a.guidance,
        ))
    }

    fun markInvite(contactName: String) {
        val cur = get(contactName) ?: RelationshipState(contactName = contactName)
        upsert(cur.copy(
            lastInviteAt = System.currentTimeMillis(),
            contactExchangeStatus = "invited",
            executedActions = cur.executedActions + "invite_wechat",
        ))
    }

    fun markExchanged(contactName: String) {
        val cur = get(contactName) ?: RelationshipState(contactName = contactName)
        upsert(cur.copy(
            contactExchangeStatus = "exchanged",
            stage = STAGE_EXCHANGED,
            score = (cur.score + 20).coerceAtMost(100),
            executedActions = cur.executedActions + "exchange_wechat",
        ))
    }

    fun markRefused(contactName: String) {
        val cur = get(contactName) ?: RelationshipState(contactName = contactName)
        upsert(cur.copy(
            contactExchangeStatus = "refused",
            blockedActions = cur.blockedActions + "invite_wechat",
        ))
    }

    fun setPaused(contactName: String, paused: Boolean, reason: String = "") {
        val cur = get(contactName) ?: RelationshipState(contactName = contactName)
        upsert(cur.copy(replyPaused = paused, pauseReason = reason))
    }

    fun allPaused(): List<RelationshipState> {
        val out = mutableListOf<RelationshipState>()
        readableDatabase.rawQuery(
            "SELECT * FROM relationship_state WHERE reply_paused=1", null
        ).use { c ->
            while (c.moveToNext()) {
                out += RelationshipState(
                    contactName = c.getString(0), score = c.getInt(1),
                    stage = c.getString(2), lastScoreChangeAt = c.getLong(3),
                    lastInviteAt = if (c.isNull(4)) null else c.getLong(4),
                    executedActions = jsonArrayToList(c.getString(5)),
                    blockedActions = jsonArrayToList(c.getString(6)),
                    replyPaused = true, pauseReason = c.getString(8),
                    lastIncomingAt = c.getLong(9),
                    lastColdnessPenaltyAt = if (c.isNull(10)) null else c.getLong(10),
                    aiAssessment = c.getString(11),
                    contactExchangeStatus = c.getString(12),
                    updatedAt = c.getLong(13),
                )
            }
        }
        return out
    }

    /** 该联系人距离上次提加微信是否已过冷却期（默认 24h） */
    fun inviteOnCooldown(contactName: String, cooldownMs: Long = 86_400_000L): Boolean {
        val s = get(contactName) ?: return false
        val last = s.lastInviteAt ?: return false
        return System.currentTimeMillis() - last < cooldownMs
    }

    /** 该联系人是否已拦截加微信动作（被拒过一次就不再提） */
    fun inviteBlocked(contactName: String): Boolean {
        val s = get(contactName) ?: return false
        return "invite_wechat" in s.blockedActions ||
               s.contactExchangeStatus in listOf("exchanged", "refused")
    }

    private fun jsonArrayToList(json: String): List<String> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { arr.getString(it) }
    } catch (_: Exception) { emptyList() }
}
