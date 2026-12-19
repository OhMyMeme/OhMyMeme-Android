package com.ohmymeme.app

/**
 * 悬浮联想的纯逻辑：从输入框全文取尾部关键词、判定目标应用的能力。
 * 不持有 Context，便于单元测试。
 */
object TypedPrompt {
    const val QQ = "com.tencent.mobileqq"
    const val TIM = "com.tencent.tim"
    const val WECHAT = "com.tencent.mm"
    const val TELEGRAM = "org.telegram.messenger"

    const val KEYWORD_MAX = 12

    /** 目标聊天应用；[canDrag] 为真表示该应用聊天窗口能接收全局拖拽的图片 */
    data class Target(val pkg: String, val label: String, val canDrag: Boolean)

    fun targetOf(pkg: String): Target? = when (pkg) {
        QQ -> Target(QQ, "QQ", true)
        TIM -> Target(TIM, "TIM", true)
        WECHAT -> Target(WECHAT, "微信", false)
        TELEGRAM -> Target(TELEGRAM, "Telegram", false)
        else -> null
    }

    private const val BREAKS = "，。！？、；：,.!?;:~～()（）[]【】{}<>《》\"'“”‘’…%_"

    /**
     * 取输入框全文的尾部关键词：从末尾向前截到空白或标点为止，超长只保留末尾。
     * 末尾是空白或标点（如「哈哈，」）或全空白时返回空串，调用方据此收缩浮窗。
     */
    fun tailKeyword(text: String): String {
        val trimmed = text.trimEnd()
        // 末尾是空白也视为词已结束，避免输入空格后仍推荐上一个词
        if (trimmed.isEmpty() || trimmed.length != text.length) return ""
        var start = trimmed.length
        while (start > 0 && !isBreak(trimmed[start - 1])) start--
        if (start >= trimmed.length) return ""
        var tail = trimmed.substring(start)
        // 按 Unicode 码点截断，12 个 emoji 或 12 个汉字都保留完整的 12 个字符
        if (tail.codePointCount(0, tail.length) > KEYWORD_MAX) {
            tail = tail.substring(tail.offsetByCodePoints(tail.length, -KEYWORD_MAX))
        }
        return tail
    }

    private fun isBreak(c: Char): Boolean =
        c.isWhitespace() || BREAKS.indexOf(c) >= 0 || isPunctuation(c)

    /** Unicode 标点都算分隔符，覆盖破折号、省略号、书名号等未逐个列举的符号 */
    private fun isPunctuation(c: Char): Boolean = when (Character.getType(c)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt() -> true
        else -> false
    }
}
