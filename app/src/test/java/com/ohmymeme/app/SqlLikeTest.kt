package com.ohmymeme.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SqlLikeTest {

    @Test
    fun escapesLikeWildcards() {
        assertEquals("100\\%", SqlLike.escape("100%"))
        assertEquals("a\\_b", SqlLike.escape("a_b"))
    }

    @Test
    fun escapesEscapeCharacterItself() {
        assertEquals("a\\\\b", SqlLike.escape("a\\b"))
    }

    @Test
    fun containsWrapsEscapedPattern() {
        assertEquals("%a\\_b%", SqlLike.contains("a_b"))
        assertEquals("%plain%", SqlLike.contains("plain"))
    }
}
