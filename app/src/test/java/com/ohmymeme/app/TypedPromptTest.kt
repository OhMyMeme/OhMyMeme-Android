package com.ohmymeme.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TypedPromptTest {

    @Test
    fun plainWordIsKeyword() {
        assertEquals("hello", TypedPrompt.tailKeyword("hello"))
    }

    @Test
    fun lastSegmentAfterSpaceWins() {
        assertEquals("world", TypedPrompt.tailKeyword("hello world"))
        assertEquals("世界", TypedPrompt.tailKeyword("你好 世界"))
    }

    @Test
    fun trailingPunctuationHidesKeyword() {
        assertEquals("", TypedPrompt.tailKeyword("笑死我了，"))
        assertEquals("", TypedPrompt.tailKeyword("hello!"))
        assertEquals("哈哈", TypedPrompt.tailKeyword("笑死我了，哈哈"))
    }

    @Test
    fun standaloneEmotivePunctuationIsKeyword() {
        assertEquals("？", TypedPrompt.tailQuery("？"))
        assertEquals("！", TypedPrompt.tailQuery("！"))
        assertEquals("?", TypedPrompt.tailQuery("?"))
        assertEquals("!", TypedPrompt.tailQuery("!"))
        assertEquals("…", TypedPrompt.tailQuery("…"))
        assertEquals("...", TypedPrompt.tailQuery("..."))
        assertEquals("..", TypedPrompt.tailQuery(".."))
        assertEquals("。。。", TypedPrompt.tailQuery("。。。"))
        assertEquals("．．", TypedPrompt.tailQuery("．．"))
        assertEquals("～", TypedPrompt.tailQuery("～"))
        assertEquals("？！", TypedPrompt.tailQuery("？！"))
    }

    @Test
    fun punctuationAfterWordStillHidesSuggestion() {
        assertEquals("", TypedPrompt.tailQuery("笑死我了！"))
        assertEquals("", TypedPrompt.tailQuery("hello?"))
        assertEquals("hello", TypedPrompt.tailQuery("hello"))
        assertEquals("？", TypedPrompt.tailQuery("笑死我了，？"))
        assertEquals("哈哈", TypedPrompt.tailQuery("笑死我了，哈哈"))
    }

    @Test
    fun nonEmotivePunctuationDoesNotFallback() {
        assertEquals("", TypedPrompt.tailQuery("笑死我了，"))
        assertEquals("", TypedPrompt.tailSymbol("，"))
        assertEquals("", TypedPrompt.tailSymbol("。"))
        assertEquals("", TypedPrompt.tailSymbol("."))
        assertEquals("", TypedPrompt.tailSymbol("、"))
        assertEquals("", TypedPrompt.tailSymbol("hello "))
        assertEquals("", TypedPrompt.tailSymbol("   "))
    }

    @Test
    fun ellipsisNeedsAtLeastTwoDots() {
        assertEquals("", TypedPrompt.tailSymbol("."))
        assertEquals("..", TypedPrompt.tailSymbol(".."))
        assertEquals("...", TypedPrompt.tailSymbol("..."))
        assertEquals("。。", TypedPrompt.tailSymbol("。。"))
        assertEquals("．．", TypedPrompt.tailSymbol("．．"))
        assertEquals("．．．", TypedPrompt.tailSymbol("．．．"))
        assertEquals("……", TypedPrompt.tailSymbol("……"))
    }

    @Test
    fun overlongPunctuationKeepsTailWithinLimit() {
        val run = "？".repeat(20)
        val keyword = TypedPrompt.tailSymbol(run)
        assertEquals(TypedPrompt.KEYWORD_MAX, keyword.length)
        assertEquals("？".repeat(TypedPrompt.KEYWORD_MAX), keyword)
        val mixed = "！？".repeat(20)
        assertEquals(TypedPrompt.KEYWORD_MAX, TypedPrompt.tailSymbol(mixed).length)
    }

    @Test
    fun emojiSymbolsAreAlreadyWordKeyword() {
        // 表情符号不是 Unicode 标点，原本就能作为关键词
        assertEquals("❓", TypedPrompt.tailQuery("❓"))
        assertEquals("❗", TypedPrompt.tailQuery("❗"))
    }

    @Test
    fun punctuationVariantsCoverFullAndHalfWidth() {
        assertEquals(listOf("？", "?"), TypedPrompt.matchVariants("？"))
        assertEquals(listOf("？？？", "？", "?"), TypedPrompt.matchVariants("？？？"))
        assertEquals(listOf("！", "!"), TypedPrompt.matchVariants("！"))
        assertEquals(listOf("～", "~"), TypedPrompt.matchVariants("～"))
        assertEquals(
            listOf("……", "…", "..", "...", "。。", "。。。", "．．", "．．．"),
            TypedPrompt.matchVariants("……")
        )
        assertTrue(
            TypedPrompt.matchVariants("…").containsAll(
                listOf("…", "..", "...", "。。", "。。。", "．．", "．．．")
            )
        )
        assertFalse(TypedPrompt.matchVariants("…").contains("."))
        assertFalse(TypedPrompt.matchVariants("…").contains("。"))
        assertEquals(listOf("hello"), TypedPrompt.matchVariants("hello"))
    }

    @Test
    fun trailingWhitespaceHidesKeyword() {
        assertEquals("", TypedPrompt.tailKeyword("hello "))
        assertEquals("", TypedPrompt.tailKeyword("你好　"))
        assertEquals("", TypedPrompt.tailKeyword("hello world "))
    }

    @Test
    fun newlineStartsNewSegment() {
        assertEquals("def", TypedPrompt.tailKeyword("abc\ndef"))
    }

    @Test
    fun blankTextHasNoKeyword() {
        assertEquals("", TypedPrompt.tailKeyword(""))
        assertEquals("", TypedPrompt.tailKeyword("   "))
        assertEquals("", TypedPrompt.tailKeyword("\n\t"))
    }

    @Test
    fun overlongKeywordKeepsTail() {
        val keyword = TypedPrompt.tailKeyword("一二三四五六七八九十十一十二十三")
        assertEquals(TypedPrompt.KEYWORD_MAX, keyword.length)
        assertTrue(keyword.endsWith("十三"))
    }

    @Test
    fun truncationNeverSplitsSurrogatePair() {
        // emoji（2 个 UTF-16 单元）在前、11 个汉字在后：截断点正好落在代理对中间
        val text = "😀一二三四五六七八九十十"
        val keyword = TypedPrompt.tailKeyword(text)
        assertEquals(text, keyword)
        assertTrue(Character.isHighSurrogate(keyword[0]))
        assertTrue(Character.isLowSurrogate(keyword[1]))
    }

    @Test
    fun dashAndUnlistedPunctuationBreakKeyword() {
        assertEquals("开心", TypedPrompt.tailKeyword("哈哈—开心"))
        assertEquals("", TypedPrompt.tailKeyword("开心—"))
        assertEquals("world", TypedPrompt.tailKeyword("hello…world"))
    }

    @Test
    fun twelveCodePointsAreKeptWhole() {
        val emoji = "\uD83D\uDE00"
        val twelve = emoji.repeat(12)
        assertEquals(twelve, TypedPrompt.tailKeyword(twelve))
        val keyword = TypedPrompt.tailKeyword(emoji.repeat(13))
        assertEquals(12, keyword.codePointCount(0, keyword.length))
        assertEquals(twelve, keyword)
    }

    @Test
    fun likeWildcardsActAsBreaks() {
        assertEquals("off", TypedPrompt.tailKeyword("100%off"))
        assertEquals("包", TypedPrompt.tailKeyword("表情_包"))
    }

    @Test
    fun targetCapabilitiesFollowVerifiedPlatformBehavior() {
        val qq = TypedPrompt.targetOf(TypedPrompt.QQ)
        assertTrue(qq != null && qq.canDrag)
        val tim = TypedPrompt.targetOf(TypedPrompt.TIM)
        assertTrue(tim != null && tim.canDrag)
        val wechat = TypedPrompt.targetOf(TypedPrompt.WECHAT)
        assertTrue(wechat != null && !wechat.canDrag)
        val telegram = TypedPrompt.targetOf(TypedPrompt.TELEGRAM)
        assertTrue(telegram != null && !telegram.canDrag)
        assertNull(TypedPrompt.targetOf("com.example.chat"))
    }

    @Test
    fun targetLabelsAreUserFacing() {
        assertEquals("QQ", TypedPrompt.targetOf(TypedPrompt.QQ)?.label)
        assertEquals("TIM", TypedPrompt.targetOf(TypedPrompt.TIM)?.label)
        assertEquals("微信", TypedPrompt.targetOf(TypedPrompt.WECHAT)?.label)
        assertEquals("Telegram", TypedPrompt.targetOf(TypedPrompt.TELEGRAM)?.label)
        assertFalse(TypedPrompt.targetOf(TypedPrompt.QQ)?.label.isNullOrEmpty())
    }
}
