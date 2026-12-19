package com.anonimo00.dlnacaster.http

import org.junit.Assert.assertEquals
import org.junit.Test

class HttpRangeTest {

    @Test
    fun `parses a bounded range`() {
        assertEquals(
            HttpRange.Satisfiable(100, 199),
            HttpRange.parse("bytes=100-199", 1_000),
        )
    }

    @Test
    fun `parses an open ended range`() {
        assertEquals(
            HttpRange.Satisfiable(500, 999),
            HttpRange.parse("bytes=500-", 1_000),
        )
    }

    @Test
    fun `parses a suffix range`() {
        assertEquals(
            HttpRange.Satisfiable(750, 999),
            HttpRange.parse("bytes=-250", 1_000),
        )
    }

    @Test
    fun `clamps the end of a range to the representation`() {
        assertEquals(
            HttpRange.Satisfiable(900, 999),
            HttpRange.parse("bytes=900-5000", 1_000),
        )
    }

    @Test
    fun `marks a valid out of bounds range as unsatisfiable`() {
        assertEquals(
            HttpRange.Unsatisfiable,
            HttpRange.parse("bytes=1000-", 1_000),
        )
    }

    @Test
    fun `ignores multiple ranges`() {
        assertEquals(
            HttpRange.Ignore,
            HttpRange.parse("bytes=0-1,4-5", 1_000),
        )
    }

    @Test
    fun `ignores an unknown unit`() {
        assertEquals(
            HttpRange.Ignore,
            HttpRange.parse("items=0-1", 1_000),
        )
    }

    @Test
    fun `ignores malformed and reversed ranges`() {
        assertEquals(HttpRange.Ignore, HttpRange.parse("bytes=abc-def", 1_000))
        assertEquals(HttpRange.Ignore, HttpRange.parse("bytes=20-10", 1_000))
        assertEquals(HttpRange.Ignore, HttpRange.parse("bytes=-0", 1_000))
    }
}
