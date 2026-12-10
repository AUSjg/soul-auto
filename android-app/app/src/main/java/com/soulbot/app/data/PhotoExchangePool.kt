package com.soulbot.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 照片池 + 交换状态管理（移植自商业版 platform.agent 的 SoulPhotoExchange）。
 *
 * 商业版做法：维护一个本地照片池（几张生活照），聊天中按需自动轮换发送，
 * 记录每个联系人已发过哪些照片，避免重复。
 *
 * 用法：
 *   1. 用户在设置页选几张自己的照片/生活照放进池子
 *   2. 聊天中 AI 建议发照片时调用 nextPhotoFor(contact)
 *   3. 发送成功后 markSent(contact, photoId)
 *   4. 对方发了照片 → markReceived(contact)
 */
class PhotoExchangePool private constructor(private val ctx: Context) {

    companion object {
        @Volatile private var instance: PhotoExchangePool? = null
        fun get(ctx: Context): PhotoExchangePool =
            instance ?: synchronized(this) { instance ?: PhotoExchangePool(ctx.applicationContext).also { instance = it } }
        private const val PREFS = "photo_exchange"
        private const val POOL_DIR = "photo_pool"
    }

    data class PoolPhoto(
        val id: String,          // 唯一 ID
        val file: File,          // 本地文件
        val caption: String,     // 备注（给谁看/什么场景）
        val addedAt: Long,
    )

    data class ContactPhotoState(
        val contactName: String,
        val sentPhotoIds: List<String> = emptyList(),   // 已发过的照片 id
        val receivedCount: Int = 0,                      // 收到的照片数
        val lastSentAt: Long = 0L,
        val lastReceivedAt: Long = 0L,
        val exchangeStatus: String = "none",             // none/asked/sent/received/exchanged
    )

    private val prefs get() = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val poolDir get() = File(ctx.filesDir, POOL_DIR).apply { mkdirs() }

    // ===== 照片池管理 =====

    fun poolPhotos(): List<PoolPhoto> {
        val json = prefs.getString("pool", "[]") ?: "[]"
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val f = File(poolDir, o.getString("file"))
                if (f.exists()) PoolPhoto(
                    id = o.getString("id"), file = f,
                    caption = o.optString("caption", ""),
                    addedAt = o.optLong("addedAt", 0),
                ) else null
            }
        } catch (_: Exception) { emptyList() }
    }

    /** 从相册 URI 导入一张照片进池子 */
    fun importPhoto(uri: Uri, caption: String = ""): PoolPhoto? {
        return runCatching {
            val id = "photo_${System.currentTimeMillis()}"
            val file = File(poolDir, "$id.jpg")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val bmp = BitmapFactory.decodeStream(input)
                    ?: return null
                FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
            } ?: return null
            val photo = PoolPhoto(id, file, caption, System.currentTimeMillis())
            val photos = poolPhotos().toMutableList().apply { add(photo) }
            savePool(photos)
            photo
        }.getOrNull()
    }

    fun removePhoto(id: String) {
        val photos = poolPhotos().filterNot { it.id == id }
        File(poolDir, "$id.jpg").delete()
        savePool(photos)
    }

    private fun savePool(photos: List<PoolPhoto>) {
        val arr = JSONArray()
        for (p in photos) {
            arr.put(JSONObject().apply {
                put("id", p.id); put("file", p.file.name)
                put("caption", p.caption); put("addedAt", p.addedAt)
            })
        }
        prefs.edit().putString("pool", arr.toString()).apply()
    }

    // ===== 联系人交换状态 =====

    fun contactState(name: String): ContactPhotoState {
        val key = "contact_$name"
        val json = prefs.getString(key, "") ?: ""
        return try {
            val o = JSONObject(json)
            ContactPhotoState(
                contactName = name,
                sentPhotoIds = o.optJSONArray("sentPhotoIds")?.let { a ->
                    (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                receivedCount = o.optInt("receivedCount", 0),
                lastSentAt = o.optLong("lastSentAt", 0),
                lastReceivedAt = o.optLong("lastReceivedAt", 0),
                exchangeStatus = o.optString("exchangeStatus", "none"),
            )
        } catch (_: Exception) { ContactPhotoState(contactName = name) }
    }

    private fun saveContactState(s: ContactPhotoState) {
        val o = JSONObject().apply {
            put("sentPhotoIds", JSONArray(s.sentPhotoIds))
            put("receivedCount", s.receivedCount)
            put("lastSentAt", s.lastSentAt)
            put("lastReceivedAt", s.lastReceivedAt)
            put("exchangeStatus", s.exchangeStatus)
        }
        prefs.edit().putString("contact_${s.contactName}", o.toString()).apply()
    }

    /** 给这个联系人挑一张没发过的照片 */
    fun nextPhotoFor(contactName: String): PoolPhoto? {
        val state = contactState(contactName)
        return poolPhotos().firstOrNull { it.id !in state.sentPhotoIds }
    }

    /** 记录发出照片 */
    fun markSent(contactName: String, photoId: String) {
        val s = contactState(contactName)
        saveContactState(s.copy(
            sentPhotoIds = s.sentPhotoIds + photoId,
            lastSentAt = System.currentTimeMillis(),
            exchangeStatus = "sent",
        ))
    }

    /** 记录收到对方照片 */
    fun markReceived(contactName: String) {
        val s = contactState(contactName)
        saveContactState(s.copy(
            receivedCount = s.receivedCount + 1,
            lastReceivedAt = System.currentTimeMillis(),
            exchangeStatus = if (s.sentPhotoIds.isNotEmpty()) "exchanged" else "received",
        ))
    }

    /** 是否该主动发照片（对方已发而我们还没回，或关系热度够且没发过） */
    fun shouldSendPhoto(contactName: String, relationshipScore: Int): Boolean {
        val s = contactState(contactName)
        if (s.exchangeStatus == "exchanged") return false
        if (s.receivedCount > 0 && s.sentPhotoIds.isEmpty()) return true  // 对方先发了，回一张
        if (relationshipScore >= 40 && s.sentPhotoIds.isEmpty()) return true // 热度够，主动破冰
        return false
    }

    /** 池子是否空了 */
    fun poolEmpty(): Boolean = poolPhotos().isEmpty()
    fun poolSize(): Int = poolPhotos().size
}
