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
    /** 有情绪表达作用的标点：问号、感叹号、省略号、波浪号（含常见全半角写法） */
    private const val EMOTIVE = "?？!！…~～"
    private const val ELLIPSIS = ".。．"
    /** 省略号常见写法；查询时互通，不含单个句点，避免命中图片扩展名 */
    private val ELLIPSIS_VARIANTS = listOf("…", "..", "...", "。。", "。。。", "．．", "．．．")

    /**
     * 取输入框全文的尾部关键词：从末尾向前截到空白或标点为止，超长只保留末尾。
     * 末尾是空白或标点（如「哈哈，」）或全空白时返回空串，调用方据此收缩浮窗。
     * 纯情绪标点输入由 [tailSymbol] 处理。
     */
    fun tailKeyword(text: String): String {
        val trimmed = text.trimEnd()
        // 末尾是空白也视为词已结束，避免输入空格后仍推荐上一个词
        if (trimmed.isEmpty() || trimmed.length != text.length) return ""
        var start = trimmed.length
        while (start > 0 && !isBreak(trimmed[start - 1])) start--
        if (start >= trimmed.length) return ""
        return capTail(trimmed.substring(start))
    }

    /** 悬浮联想的查询词：优先取词，末尾是纯情绪标点时回退到标点本身 */
    fun tailQuery(text: String): String {
        val word = tailKeyword(text)
        return if (word.isNotEmpty()) word else tailSymbol(text)
    }

    /**
     * 取末尾的情绪标点（如「？」「！！」「……」），仅当最后一段全是这类标点时返回。
     * 问号/感叹号/波浪号任意长度；句点类至少两个才算省略号；超长只保留末尾 12 个码点。
     */
    fun tailSymbol(text: String): String {
        if (text.isEmpty()) return ""
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty() || trimmed.length != text.length) return ""
        var start = trimmed.length
        while (start > 0 && isEmotiveChar(trimmed[start - 1])) start--
        if (start == trimmed.length) return ""
        // 前面还有非分隔字符说明是「词 + 标点」，仍按原有语义收缩浮窗
        if (start > 0 && !isBreak(trimmed[start - 1])) return ""
        val run = trimmed.substring(start)
        val dots = run.count { it in ELLIPSIS }
        val hasEmotive = run.any { it in EMOTIVE }
        if (!hasEmotive && dots < 2) return ""
        return capTail(run)
    }

    /**
     * 情绪标点的等价匹配词：原样之外补常见全半角与省略号写法，
     * 例如「？？？」也能匹配只打了「？」的表情，省略号各写法互通。
     */
    fun matchVariants(keyword: String): List<String> {
        if (keyword.isEmpty() || !keyword.all(::isEmotiveChar)) return listOf(keyword)
        val terms = LinkedHashSet<String>()
        terms.add(keyword)
        if (keyword.any { it == '?' || it == '？' }) {
            terms.add("？")
            terms.add("?")
        }
        if (keyword.any { it == '!' || it == '！' }) {
            terms.add("！")
            terms.add("!")
        }
        if (keyword.any { it == '~' || it == '～' }) {
            terms.add("～")
            terms.add("~")
        }
        if (keyword.any { it == '…' || it in ELLIPSIS }) {
            terms.addAll(ELLIPSIS_VARIANTS)
        }
        return terms.toList()
    }

    /** 按 Unicode 码点截断，保留末尾 12 个字符，不切断代理对 */
    private fun capTail(tail: String): String =
        if (tail.codePointCount(0, tail.length) > KEYWORD_MAX) {
            tail.substring(tail.offsetByCodePoints(tail.length, -KEYWORD_MAX))
        } else {
            tail
        }

    private fun isEmotiveChar(c: Char): Boolean = c in EMOTIVE || c in ELLIPSIS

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
