package com.soulbot.app.data

import android.content.Context
import org.json.JSONObject

/**
 * 结构化人设档案（移植自商业版 SoulReplyProfile + SoulFacts）。
 *
 * 替代 SoulBot 原来的纯文本个人资料——把「我是谁」拆成字段化数据，
 * 让 LLM 能精确引用具体细节（比如对方问工作时只答 occupation 字段），
 * 也支持「回复风格性别」等商业版特有的画像维度。
 */
data class PersonaProfile(
    // 基础身份
    val nickname: String = "",
    val gender: String = "",           // male / female
    val age: String = "",
    val city: String = "",
    val hometown: String = "",
    val zodiac: String = "",           // 星座

    // 社会属性
    val occupation: String = "",       // 职业（模糊描述，如"做互联网的"）
    val industry: String = "",
    val education: String = "",
    val height: String = "",

    // 生活与性格
    val hobbies: List<String> = emptyList(),     // 爱好标签
    val lifestyle: String = "",                   // 生活方式描述
    val personality: String = "",                 // 性格关键词

    // 表达风格
    val imageStyle: String = "",                  // 给人什么感觉/形象风格
    val replyStyleGender: String = "",            // 回复语气偏男/偏女/中性
    val styleHint: String = "",                   // 补充风格描述（口头禅/习惯）
    val avoidPhrases: List<String> = emptyList(), // 绝对不说的词/句

    // 约会目标
    val purpose: String = "",                     // 交友目的（认真谈/随缘/聊天）
    val targetProfile: String = "",               // 想找什么样的人
) {
    /** 压缩成注入 LLM 的人设 prompt 段（比整段自然语言描述更省 token 且更精准） */
    fun toPromptBlock(): String = buildString {
        append("【我的人设档案】\n")
        if (nickname.isNotBlank()) append("昵称：$nickname\n")
        if (gender.isNotBlank()) append("性别：${if(gender=="male")"男" else if(gender=="female")"女" else gender}\n")
        if (age.isNotBlank()) append("年龄：$age\n")
        if (city.isNotBlank()) append("城市：$city\n")
        if (hometown.isNotBlank() && hometown != city) append("老家：$hometown\n")
        if (zodiac.isNotBlank()) append("星座：$zodiac\n")
        if (occupation.isNotBlank()) append("职业：$occupation")
        if (industry.isNotBlank()) append("（$industry）")
        if (occupation.isNotBlank() || industry.isNotBlank()) append("\n")
        if (education.isNotBlank()) append("学历：$education\n")
        if (height.isNotBlank()) append("身高：$height\n")
        if (hobbies.isNotEmpty()) append("爱好：${hobbies.joinToString("、")}\n")
        if (lifestyle.isNotBlank()) append("生活方式：$lifestyle\n")
        if (personality.isNotBlank()) append("性格：$personality\n")
        if (imageStyle.isNotBlank()) append("给人的感觉：$imageStyle\n")
        if (styleHint.isNotBlank()) append("说话风格：$styleHint\n")
        if (avoidPhrases.isNotEmpty()) append("绝对不说：${avoidPhrases.joinToString("、")}\n")
        if (purpose.isNotBlank()) append("交友目的：$purpose\n")
        if (targetProfile.isNotBlank()) append("想找的人：$targetProfile\n")
        append("【规则】只用档案里有的信息回答对方，没有的不要编造；\n")
        append("敏感信息（具体公司/住址/收入）模糊化回答；保持人设一致，前后不矛盾。")
    }

    /** 对方问特定问题时，只提取相关字段（减少 token、防编错） */
    fun fieldFor(question: String): String {
        val q = question.lowercase()
        return when {
            Regex("工作|职业|干嘛的|做什么|上班|公司").containsMatchIn(q) ->
                listOfNotNull(occupation.ifBlank{null}, industry.ifBlank{null}.let{"做$it"}).joinToString("，")
            Regex("多大|年龄|几岁|年[纪纪]").containsMatchIn(q) -> age
            Regex("哪里|城市|住哪|在哪|地方").containsMatchIn(q) -> city.ifBlank { hometown }
            Regex("老家|家乡|哪里人").containsMatchIn(q) -> hometown.ifBlank { city }
            Regex("多高|身高").containsMatchIn(q) -> height
            Regex("星座").containsMatchIn(q) -> zodiac
            Regex("爱好|喜欢|平时|兴趣").containsMatchIn(q) -> hobbies.joinToString("、")
            Regex("学历|学校|专业|毕业").containsMatchIn(q) -> education
            else -> ""
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("nickname", nickname); put("gender", gender); put("age", age)
        put("city", city); put("hometown", hometown); put("zodiac", zodiac)
        put("occupation", occupation); put("industry", industry)
        put("education", education); put("height", height)
        put("hobbies", hobbies.joinToString(",")); put("lifestyle", lifestyle)
        put("personality", personality); put("imageStyle", imageStyle)
        put("replyStyleGender", replyStyleGender); put("styleHint", styleHint)
        put("avoidPhrases", avoidPhrases.joinToString(","))
        put("purpose", purpose); put("targetProfile", targetProfile)
    }

    companion object {
        fun fromJson(j: JSONObject): PersonaProfile = PersonaProfile(
            nickname = j.optString("nickname"), gender = j.optString("gender"),
            age = j.optString("age"), city = j.optString("city"),
            hometown = j.optString("hometown"), zodiac = j.optString("zodiac"),
            occupation = j.optString("occupation"), industry = j.optString("industry"),
            education = j.optString("education"), height = j.optString("height"),
            hobbies = j.optString("hobbies").split(",").filter{it.isNotBlank()},
            lifestyle = j.optString("lifestyle"), personality = j.optString("personality"),
            imageStyle = j.optString("imageStyle"), replyStyleGender = j.optString("replyStyleGender"),
            styleHint = j.optString("styleHint"),
            avoidPhrases = j.optString("avoidPhrases").split(",").filter{it.isNotBlank()},
            purpose = j.optString("purpose"), targetProfile = j.optString("targetProfile"),
        )

        fun load(ctx: Context): PersonaProfile {
            val raw = ctx.getSharedPreferences("persona_profile", Context.MODE_PRIVATE)
                .getString("json", "") ?: ""
            return try { if (raw.isBlank()) PersonaProfile() else fromJson(JSONObject(raw)) }
            catch (_: Exception) { PersonaProfile() }
        }

        fun save(ctx: Context, p: PersonaProfile) {
            ctx.getSharedPreferences("persona_profile", Context.MODE_PRIVATE)
                .edit().putString("json", p.toJson().toString()).apply()
        }
    }
}
