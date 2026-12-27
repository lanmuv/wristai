package com.wristai.ui.settings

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
        assertEquals(MsgStatus.DONE, old.messages.single().restore(1).status)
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
