package com.wristai.ui.chat

import com.wristai.data.db.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class RestartTest {
    @Test fun warnOnlyBeforeLosingLaterTurns() {
        val rows = listOf("user", "assistant", "user", "assistant").mapIndexed { i, role ->
            MessageEntity(id = i.toLong(), sessionId = 1, role = role, content = "")
        }
        assertEquals(listOf(3, 2, 0, 0), rows.map { restartWarningCount(rows, it) })
        val unanswered = rows.filter { it.role == "user" }
        assertEquals(1, restartWarningCount(unanswered, rows.first()))
    }
}
