package com.voiceagent.phone

import android.content.Context
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.voiceagent.core.AgentUi
import com.voiceagent.core.ClaudeAgent
import com.voiceagent.core.GeminiAgent
import com.voiceagent.core.PhoneAgent
import com.voiceagent.core.PhoneController

/** 설정 저장. API 키는 이 앱만 읽을 수 있는 앱 전용 저장소에 저장된다. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun str(key: String, def: String) = sp.getString(key, def) ?: def
    private fun put(key: String, v: String) = sp.edit().putString(key, v.trim()).apply()

    /** "claude" 또는 "gemini" */
    var provider: String
        get() = str("provider", "gemini")
        set(v) = put("provider", v)

    var apiKey: String                 // Claude API 키
        get() = str("api_key", "")
        set(v) = put("api_key", v)

    var model: String                  // Claude 모델
        get() = str("model", ClaudeAgent.DEFAULT_MODEL)
        set(v) = put("model", v)

    var geminiKey: String
        get() = str("gemini_key", "")
        set(v) = put("gemini_key", v)

    var geminiModel: String
        get() = str("gemini_model", GeminiAgent.DEFAULT_MODEL)
        set(v) = put("gemini_model", v)

    /** Claude 전용. true: 빠름(effort low), false: 꼼꼼(effort medium) */
    var fast: Boolean
        get() = sp.getBoolean("fast", true)
        set(v) = sp.edit().putBoolean("fast", v).apply()

    /** Claude Opus 5.5 고속 모드 (요금 2배) */
    var turbo: Boolean
        get() = sp.getBoolean("turbo", false)
        set(v) = sp.edit().putBoolean("turbo", v).apply()

    private val effort: BetaOutputConfig.Effort
        get() = if (fast) BetaOutputConfig.Effort.LOW else BetaOutputConfig.Effort.MEDIUM

    /** 선택된 AI로 에이전트를 만든다. 키가 없으면 null과 안내 문장. */
    fun createAgent(controller: PhoneController, ui: AgentUi, isCancelled: () -> Boolean): Pair<PhoneAgent?, String> =
        if (provider == "claude") {
            if (apiKey.isBlank()) null to "폰비서 앱에서 Claude API 키를 먼저 저장해 주세요."
            else ClaudeAgent(apiKey, model, effort, controller, ui, isCancelled, turbo) to ""
        } else {
            if (geminiKey.isBlank()) null to "폰비서 앱에서 Gemini API 키를 먼저 저장해 주세요."
            else GeminiAgent(geminiKey, geminiModel, controller, ui, isCancelled) to ""
        }
}
