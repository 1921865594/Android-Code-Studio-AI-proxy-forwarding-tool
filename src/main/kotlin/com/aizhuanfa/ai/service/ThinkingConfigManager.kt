package com.aizhuanfa.ai.service

import android.content.Context
import android.content.SharedPreferences

/**
 * 思考引导配置管理器。
 *
 * 三种模式与 1 项目保持一致：
 * - OFF：不注入思考引导
 * - LIGHT：只要求先思考再回答
 * - DEEP：使用结构化思考模板
 *
 * 配置保存在 2 项目现有的 proxy_config 中。
 */
object ThinkingConfigManager {
    private const val PREFS = "proxy_config"
    private const val KEY_THINKING_DEPTH = "thinking_depth"
    private const val KEY_THINKING_ENABLED = "thinking_enabled"

    enum class ThinkingDepth(val value: String) {
        OFF("off"),
        LIGHT("light"),
        DEEP("deep");

        fun localizedLabel(): String = when (this) {
            OFF -> "关闭"
            LIGHT -> "轻度"
            DEEP -> "深度"
        }

        companion object {
            fun fromString(value: String?): ThinkingDepth =
                entries.find { it.value == value } ?: OFF
        }
    }

    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(): SharedPreferences {
        check(::appContext.isInitialized) { "ThinkingConfigManager.init(context) must be called first" }
        return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun isEnabled(): Boolean = prefs().getBoolean(KEY_THINKING_ENABLED, getDepth() != ThinkingDepth.OFF)

    fun setEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_THINKING_ENABLED, enabled).apply()
        if (!enabled) {
            prefs().edit().putString(KEY_THINKING_DEPTH, ThinkingDepth.OFF.value).apply()
        }
    }

    fun getDepth(): ThinkingDepth = ThinkingDepth.fromString(
        prefs().getString(KEY_THINKING_DEPTH, ThinkingDepth.OFF.value)
    )

    fun setDepth(depth: ThinkingDepth) {
        prefs().edit()
            .putString(KEY_THINKING_DEPTH, depth.value)
            .putBoolean(KEY_THINKING_ENABLED, depth != ThinkingDepth.OFF)
            .apply()
    }

    fun buildThinkingPrompt(): String {
        if (!isEnabled()) return ""

        return when (getDepth()) {
            ThinkingDepth.OFF -> ""
            ThinkingDepth.LIGHT -> "\n\n【思考要求】请先思考再回答。"
            ThinkingDepth.DEEP -> """

【思考要求】
在回答之前，请先在你的思考过程中分析以下要点：
1) 用户的核心需求是什么
2) 有哪些可能的解法
3) 每种解法的优缺点
4) 最终推荐及理由

请将你的思考过程放在 `thinking` 标签中，然后在标签外给出最终回答。
""".trimIndent()
        }
    }
}

