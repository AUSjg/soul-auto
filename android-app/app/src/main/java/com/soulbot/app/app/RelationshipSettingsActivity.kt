package com.soulbot.app.app

import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.snackbar.Snackbar
import com.soulbot.app.R
import com.soulbot.app.data.PersonaProfile
import com.soulbot.app.data.RelationshipDatabase

/**
 * 关系经营设置页（融合模块 UI）：
 *  - 我的人设档案编辑（19 个字段）
 *  - 推送通道配置（Server酱 / PushPlus / 企业微信 Webhook）
 *  - 联系人关系状态总览（评分/阶段/微信进度）
 */
class RelationshipSettingsActivity : BaseSettingsActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_relationship_settings)
        setupToolbar("关系经营")

        loadPersona()
        loadNotifyChannels()
        renderContacts()
        renderPhotoPool()

        findViewById<View>(R.id.btnSavePersona).setOnClickListener { savePersona() }
        findViewById<View>(R.id.btnSaveNotify).setOnClickListener { saveNotify() }
        findViewById<View>(R.id.btnAddPhoto)?.setOnClickListener { pickPhoto() }
    }

    // ===== 照片池 =====

    private val pickPhotoLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            val photo = com.soulbot.app.data.PhotoExchangePool.get(this).importPhoto(it)
            if (photo != null) { snack("已加入照片池"); renderPhotoPool() }
            else snack("导入失败")
        }
    }

    private fun pickPhoto() = pickPhotoLauncher.launch("image/*")

    private fun renderPhotoPool() {
        val container = findViewById<LinearLayout>(R.id.photoPoolContainer) ?: return
        container.removeAllViews()
        val pool = com.soulbot.app.data.PhotoExchangePool.get(this)
        val photos = pool.poolPhotos()
        if (photos.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "照片池为空。加 2~4 张你的生活照（猫/户外/做饭场景最好），聊天中会自动轮换发送。"
                textSize = 12f
            })
            return
        }
        for (p in photos) {
            container.addView(TextView(this).apply {
                text = "📷 ${p.caption.ifBlank{p.id}}  ·  已加入"
                textSize = 13f
                setPadding(0, 10, 0, 10)
            })
        }
        container.addView(TextView(this).apply {
            text = "共 ${photos.size} 张。自动发送功能下次更新开放。"
            textSize = 11f
            setPadding(0, 6, 0, 0)
        })
    }

    // ===== 人设档案 =====

    private fun personaFields() = mapOf(
        "nickname" to R.id.etNickname, "age" to R.id.etAge, "city" to R.id.etCity,
        "hometown" to R.id.etHometown, "zodiac" to R.id.etZodiac,
        "occupation" to R.id.etOccupation, "industry" to R.id.etIndustry,
        "height" to R.id.etHeight, "education" to R.id.etEducation,
        "hobbies" to R.id.etHobbies, "lifestyle" to R.id.etLifestyle,
        "personality" to R.id.etPersonality, "styleHint" to R.id.etStyleHint,
        "avoid" to R.id.etAvoid, "purpose" to R.id.etPurpose, "target" to R.id.etTarget,
    )

    private fun loadPersona() {
        val p = PersonaProfile.load(this)
        fun set(id: Int, v: String) = findViewById<EditText>(id)?.setText(v)
        set(R.id.etNickname, p.nickname); set(R.id.etAge, p.age)
        set(R.id.etCity, p.city); set(R.id.etHometown, p.hometown)
        set(R.id.etZodiac, p.zodiac); set(R.id.etOccupation, p.occupation)
        set(R.id.etIndustry, p.industry); set(R.id.etHeight, p.height)
        set(R.id.etEducation, p.education); set(R.id.etHobbies, p.hobbies.joinToString(","))
        set(R.id.etLifestyle, p.lifestyle); set(R.id.etPersonality, p.personality)
        set(R.id.etStyleHint, p.styleHint); set(R.id.etAvoid, p.avoidPhrases.joinToString(","))
        set(R.id.etPurpose, p.purpose); set(R.id.etTarget, p.targetProfile)
    }

    private fun savePersona() {
        fun get(id: Int) = findViewById<EditText>(id)?.text?.toString()?.trim() ?: ""
        val p = PersonaProfile(
            nickname = get(R.id.etNickname), age = get(R.id.etAge),
            city = get(R.id.etCity), hometown = get(R.id.etHometown),
            zodiac = get(R.id.etZodiac), occupation = get(R.id.etOccupation),
            industry = get(R.id.etIndustry), height = get(R.id.etHeight),
            education = get(R.id.etEducation),
            hobbies = get(R.id.etHobbies).split(",").map{it.trim()}.filter{it.isNotBlank()},
            lifestyle = get(R.id.etLifestyle), personality = get(R.id.etPersonality),
            styleHint = get(R.id.etStyleHint),
            avoidPhrases = get(R.id.etAvoid).split(",").map{it.trim()}.filter{it.isNotBlank()},
            purpose = get(R.id.etPurpose), targetProfile = get(R.id.etTarget),
        )
        PersonaProfile.save(this, p)
        snack("人设档案已保存")
    }

    // ===== 推送通道 =====

    private fun notifyPrefs() = getSharedPreferences("notify_channels", MODE_PRIVATE)

    private fun loadNotifyChannels() {
        findViewById<EditText>(R.id.etServerChan)?.setText(notifyPrefs().getString("serverchan_key",""))
        findViewById<EditText>(R.id.etPushPlus)?.setText(notifyPrefs().getString("pushplus_token",""))
        findViewById<EditText>(R.id.etWecom)?.setText(notifyPrefs().getString("wecom_webhook",""))
    }

    private fun saveNotify() {
        notifyPrefs().edit()
            .putString("serverchan_key", findViewById<EditText>(R.id.etServerChan)?.text?.toString()?.trim() ?: "")
            .putString("pushplus_token", findViewById<EditText>(R.id.etPushPlus)?.text?.toString()?.trim() ?: "")
            .putString("wecom_webhook", findViewById<EditText>(R.id.etWecom)?.text?.toString()?.trim() ?: "")
            .apply()
        snack("推送通道已保存")
    }

    // ===== 联系人关系总览 =====

    private fun renderContacts() {
        val container = findViewById<LinearLayout>(R.id.contactsContainer) ?: return
        container.removeAllViews()
        val db = RelationshipDatabase.get(this)
        val rows = db.readableDatabase.rawQuery(
            "SELECT contact_name, score, stage, contact_exchange_status FROM relationship_state ORDER BY score DESC LIMIT 30", null)
        var count = 0
        while (rows.moveToNext()) {
            count++
            val name = rows.getString(0); val score = rows.getInt(1)
            val stage = rows.getString(2); val ex = rows.getString(3)
            val tv = TextView(this).apply {
                text = "$name    评分 $score    $stage    ${ex.ifBlank{"—"}}"
                textSize = 13f
                setPadding(0, 12, 0, 12)
            }
            container.addView(tv)
        }
        rows.close()
        if (count == 0) {
            container.addView(TextView(this).apply {
                text = "还没有联系人关系记录。聊几轮之后这里会显示评分和阶段。"
                textSize = 13f
            })
        }
    }

    private fun snack(msg: String) {
        Snackbar.make(findViewById(android.R.id.content), msg, Snackbar.LENGTH_SHORT).show()
    }
}
