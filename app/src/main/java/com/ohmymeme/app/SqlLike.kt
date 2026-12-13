package com.ohmymeme.app

/**
 * SQLite `LIKE` 转义：关键词按字面匹配，`%`、`_`、`\` 不再当通配符。
 * 与 `LIKE ? ESCAPE '\'` 配合使用。
 */
object SqlLike {
    fun escape(text: String): String {
        val sb = StringBuilder(text.length + 8)
        for (c in text) {
            if (c == '\\' || c == '%' || c == '_') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    fun contains(text: String): String = "%${escape(text)}%"
}
