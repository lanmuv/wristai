package com.wristai.web

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WebReplyTest {
    @Test fun cancelledBetweenDeliveryAndRead() = runTest {
        val closed = mutableListOf<Int>()
        val reply = WebReply<Int> { closed += it }
        val job = launch { reply.read { fail("取消后不能读取") } }
        runCurrent()
        reply.complete(1)
        job.cancel()
        runCurrent()
        assertEquals(listOf(1), closed)
    }

    @Test fun closeOnlyAfterReaderExits() = runTest {
        val events = mutableListOf<String>()
        val reply = WebReply<Int> { events += "关闭" }
        val job = launch {
            reply.read {
                try {
                    awaitCancellation()
                } finally {
                    events += "结束"
                }
            }
        }
        runCurrent()
        reply.complete(1)
        runCurrent()
        assertEquals(0, events.size)
        job.cancel()
        runCurrent()
        assertEquals(listOf("结束", "关闭"), events)
    }

    @Test fun successAndLateResultAreBothReleased() = runTest {
        val closed = mutableListOf<Int>()
        val reply = WebReply<Int> { closed += it }
        reply.complete(1)
        val value = reply.read { it + 10 }
        assertEquals(11, value)
        reply.complete(2)
        assertEquals(listOf(1, 2), closed)
    }
}
