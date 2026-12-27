package com.wristai.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagesTest {
    @Test fun completePageIsLeftAlone() {
        val html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>钟</title></head><body>1</body></html>"
        assertEquals(html, Pages.complete(html, "别的"))
        assertEquals("钟", Pages.titleOf(html))
    }

    @Test fun missingPartsAreAdded() {
        val out = Pages.complete("```html\n<div>你好</div>\n```", "a<b")
        assertTrue(out, out.startsWith("<!DOCTYPE html><html lang=\"zh\"><head><meta charset=\"utf-8\"><meta name=\"viewport\""))
        assertTrue(out.contains("<div>你好</div>"))
        assertEquals("a<b", Pages.titleOf(out))
        val doctype = Pages.complete("<!doctype html>\n<body>x</body>", "t")
        assertEquals(1, Regex("doctype", RegexOption.IGNORE_CASE).findAll(doctype).count())
        assertTrue(doctype.indexOf("<head>") < doctype.indexOf("<body>"))
        // <header> 不是 <head>
        assertTrue(Pages.complete("<html><header>x</header></html>", "t").startsWith("<!DOCTYPE html><html><head>"))
    }

    @Test fun brokenPagesAreReported() {
        assertNotNull(Pages.broken("<html><body><p>x</p><script>let a = 1"))
        assertNotNull(Pages.broken("<html><head><title>x</title></head><body></body></html>"))
        assertNull(Pages.broken("<div>x</div><script>1</script>"))
    }
}
