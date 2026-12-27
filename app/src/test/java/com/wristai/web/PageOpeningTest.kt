package com.wristai.web

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PageOpeningTest {
    @Test fun lateCloseCannotReleaseNextOpening() {
        val opening = PageOpening()
        val first = checkNotNull(opening.begin())
        assertNull(opening.begin())
        opening.release(first)
        val next = checkNotNull(opening.begin())
        opening.release(first)
        assertNull(opening.begin())
        opening.release(next)
        assertNotNull(opening.begin())
    }
}
