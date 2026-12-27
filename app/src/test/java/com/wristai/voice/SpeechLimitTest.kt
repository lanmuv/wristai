package com.wristai.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechLimitTest {
    @Test fun longTencentSentencesKeepTheirTail() {
        for (n in listOf(149, 150, 151, 240, 241, 500)) {
            val text = "长".repeat(n) + "🌙结尾"
            val parts = SpeechText.sentences(text, hardLimit = 150)
            assertTrue(parts.all { it.length <= 150 && !it.last().isHighSurrogate() })
            assertEquals(text, parts.joinToString(""))
        }
    }
}
