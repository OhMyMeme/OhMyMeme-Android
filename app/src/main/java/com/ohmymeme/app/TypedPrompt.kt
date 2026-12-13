package com.ohmymeme.app

/**
 * 悬浮联想的纯逻辑：从输入框全文取尾部关键词、判定目标应用的能力。
 * 不持有 Context，便于单元测试。
 */
object TypedPrompt {
    const val QQ = "com.tencent.mobileqq"
    const val WECHAT = "com.tencent.mm"
    const val TELEGRAM = "org.telegram.messenger"

    const val KEYWORD_MAX = 12

    /** 目标聊天应用；[canDrag] 为真表示该应用聊天窗口能接收全局拖拽的图片 */
    data class Target(val pkg: String, val label: String, val canDrag: Boolean)

    fun targetOf(pkg: String): Target? = when (pkg) {
        QQ -> Target(QQ, "QQ", true)
        WECHAT -> Target(WECHAT, "微信", false)
        TELEGRAM -> Target(TELEGRAM, "Telegram", false)
        else -> null
    }

    private const val BREAKS = "，。！？、；：,.!?;:~～()（）[]【】{}<>《》\"'“”‘’…%_"

    /**
     * 取输入框全文的尾部关键词：从末尾向前截到空白或标点为止，超长只保留末尾。
     * 末尾就是标点（如「哈哈，」）或全空白时返回空串，调用方据此收缩浮窗。
     */
    fun tailKeyword(text: String): String {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return ""
        var start = trimmed.length
        while (start > 0 && !isBreak(trimmed[start - 1])) start--
        if (start >= trimmed.length) return ""
        var tail = trimmed.substring(start)
        if (tail.length > KEYWORD_MAX) {
            var from = tail.length - KEYWORD_MAX
            // 不把代理对切一半，否则会留下孤立的高位代理
            if (Character.isLowSurrogate(tail[from])) from--
            tail = tail.substring(from)
        }
        return tail
    }

    private fun isBreak(c: Char): Boolean = c.isWhitespace() || BREAKS.indexOf(c) >= 0
}
