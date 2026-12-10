# SoulBot 关系经营模块集成说明

本补丁在开源 SoulBot（zmsmao/soul-pilot）基础上，移植了商业版
platform.agent 的四大核心能力：关系评分、结构化人设、微信导流推送、AI 评估。

## 新增文件（已创建，直接可用）

| 文件 | 作用 | 对应破解版 |
|---|---|---|
| `data/RelationshipDatabase.kt` | 关系状态库（score/stage/actions/exchange） | relationship_state 表 |
| `conversation/RelationshipEngine.kt` | LLM 关系评估引擎 + 本地信号检测 | SoulRelationshipAssessment |
| `data/PersonaProfile.kt` | 结构化人设档案（19个字段） | SoulReplyProfile + SoulFacts |
| `notify/WechatAlertPipeline.kt` | 微信事件推送（Server酱/PushPlus/企业微信） | WechatNotificationClient |
| `conversation/RelationshipCoordinator.kt` | 协调器——把上面四个接进现有流程 | RuntimeAuthorization 调度层 |

## 接入点（需在 SoulBotService.kt 加 3 行调用）

### 1. 字段注入 —— 在 `personalizationContext()` 结果后追加

```kotlin
// 在 personalizationContext() 返回值的末尾拼上：
internal fun personalizationContext(contactName: String, latestMessage: String, ...): String {
    val base = conversationContextManager.personalizationContext(...)
    // ↓ 新增：注入人设档案 + 关系状态
    val relCtx = relationshipCoordinator.injectContext(contactName)
    return if (base.isBlank()) relCtx else "$base\n\n$relCtx"
}
```

### 2. 事件检测 —— 在 `learnFromManualReplies()` 旁，对方消息进来时

```kotlin
// 在每次读取到新 incoming 消息后调用：
relationshipCoordinator.onIncoming(contactName, newIncomingTexts)
// 它会：记录来信时间 + 检测微信号/拒绝/约会信号 + 触发推送
```

### 3. 评估触发 —— 在 `recordAutomatedInteraction()` 之后

```kotlin
// 在 recordAutomatedInteraction(...) 调用之后加：
if (relationshipCoordinator.needAssessment(contactName, incomingCount)) {
    scope.launch(Dispatchers.IO) {
        val prompt = relationshipCoordinator.assessmentPrompt(contactName, thread)
        val json = modelClient.call(prompt)   // 复用现有模型调用
        relationshipCoordinator.applyAssessment(contactName, json)
    }
}
```

### 4. 初始化 —— 在 SoulBotService.onCreate 里

```kotlin
private val relationshipCoordinator by lazy {
    RelationshipCoordinator(applicationContext, serviceScope)
}
```

### 5. 发送前拦截 —— 在 send() 之前查建议动作

```kotlin
val (action, hint) = relationshipCoordinator.suggestedAction(contactName)
when (action) {
    "pause" -> { /* 跳过本轮回复，标记原因 */ }
    "invite_wechat" -> { /* 在回复里自然带一句加微信 */ }
}
```

## 设置项（需在设置页加）

- Server酱 SendKey / PushPlus Token / 企业微信 Webhook —— 存 `notify_channels` SharedPreferences
- 人设档案 19 个字段的编辑页 —— 存 `persona_profile` SharedPreferences

## 数据流

```
对方新消息 → onIncoming() → 本地信号检测（微信号/拒绝/约会）
                              ↓                        ↓
                         更新 lastIncomingAt      命中事件 → 推送微信
                              ↓
                    每3轮触发 LLM 评估 → assessmentPrompt()
                              ↓
                    LLM 输出 {score_delta, stage, signals, action}
                              ↓
                    applyAssessment() → relationship_state 表
                              ↓
                    下次生成回复时 → injectContext() 注入人设+关系
```

## 与破解版的差异（有意做的改进）

1. **本地化**：破解版靠云端 `/v1/chat/history` 和 `/v1/model/proxy`，我们全本地
2. **多通道推送**：破解版只推自家微信机器人，我们支持 Server酱/PushPlus/企业微信任意组合
3. **评分历史**：多了 `score_history` 表追踪关系曲线，方便复盘哪句话加分/扣分
4. **字段化人设**：破解版的 personality 是一大段文本，我们拆成 19 个字段，LLM 引用更准
5. **冷却与拦截**：`inviteOnCooldown()` + `inviteBlocked()` 防止反复提加微信惹人烦
