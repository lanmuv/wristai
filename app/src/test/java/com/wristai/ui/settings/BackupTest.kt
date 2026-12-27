package com.wristai.ui.settings

import com.wristai.data.db.ExportRow
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MsgStatus
import com.wristai.llm.Http
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun oldBackupDropsUnmappedSummary() {
        val json = """{"session":{"title":"A","starred":false,"createdAt":1,"summary":"old"},
            "messages":[{"role":"user","content":"q","reasoning":"","createdAt":1}]}"""
        val old = Http.json.decodeFromString(SessionExport.serializer(), json)
        assertNull(old.session.restoredBoundary(listOf(91L)))
        val restored = old.messages.single().restore(1)
        assertEquals(MsgStatus.DONE, restored.status)
        assertEquals(List(7) { 0 }, usage(restored))
    }

    private fun usage(m: MessageEntity) = with(m) {
        listOf(inputTokens, outputTokens, cachedTokens, contextTokens, requests, headTokens, headCached)
    }

    @Test fun usageSurvivesExportAndImport() {
        val row = ExportRow(1, "assistant", "a", "r", 2, MsgStatus.DONE, "[]", 49000, 700, 41000, 28000, 3, 19000, 18800)
        val json = Http.json.encodeToString(MessageDto.serializer(), row.toDto())
        val restored = Http.json.decodeFromString(MessageDto.serializer(), json).restore(2)
        assertEquals(listOf(49000, 700, 41000, 28000, 3, 19000, 18800), usage(restored))
    }

    @Test fun mapSummaryAndPreserveSourcesAndStatus() {
        val session = SessionEntityDto("A", false, 1, "summary", 1)
        assertEquals(99L, session.restoredBoundary(listOf(90L, 99L, 102L)))
        assertNull(session.restoredBoundary(listOf(90L)))
        val m = MessageDto("assistant", "a", "r", 2, MsgStatus.ERROR, "[]")
        val restored = Http.json.decodeFromString(MessageDto.serializer(), Http.json.encodeToString(MessageDto.serializer(), m)).restore(2)
        assertEquals(MsgStatus.ERROR, restored.status)
        assertEquals("[]", restored.sources)
        assertEquals(MsgStatus.STOPPED, m.copy(status = MsgStatus.STREAMING).restore(2).status)
    }

    @Test fun replaceBackupWithoutLeavingTemporaryFiles() {
        val file = folder.newFile()
        file.writeText("old")
        file.writeBackup("新")
        assertEquals("新", file.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }
}
