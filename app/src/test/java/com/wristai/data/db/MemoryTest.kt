package com.wristai.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MemoryTest {
    private class FakeDao : MemoryDao {
        val rows = mutableListOf<MemoryEntity>()
        private var next = 0L
        override suspend fun insert(m: MemoryEntity): Long {
            rows.add(0, m.copy(id = ++next))
            return next
        }
        override suspend fun trim(keep: Int) {
            while (rows.size > keep) rows.removeAt(rows.lastIndex)
        }
        override suspend fun deleteRow(id: Long) { rows.removeAll { it.id == id } }
        override suspend fun deleteAll() = rows.clear()
        override suspend fun all() = rows.toList()
        override fun observeAll() = kotlinx.coroutines.flow.flowOf(rows.toList())
        override suspend fun update(m: MemoryEntity) = error("unused")
    }

    @Test fun saveKeepsNewestAndRemovalInvalidatesPendingExtraction() = runBlocking {
        val dao = FakeDao()
        repeat(151) { dao.add(MemoryEntity(text = it.toString())) }
        assertEquals(150, dao.rows.size)
        assertEquals(2L, dao.rows.last().id)
        val beforeDelete = MemoryExtraction.current()
        dao.delete(2)
        assertNotEquals(beforeDelete, MemoryExtraction.current())
        val beforeClear = MemoryExtraction.current()
        dao.clear()
        assertNotEquals(beforeClear, MemoryExtraction.current())
        assertEquals(0, dao.rows.size)
    }
}
