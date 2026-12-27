package com.wristai.ui

import android.content.Intent
import android.net.Uri
import com.wristai.WristApp
import com.wristai.data.Attachments
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input

/** 别的应用选中或分享过来的文字 */
class SharedText(val text: String, val title: String = "") {
    val isUrl = Regex("https?://\\S+").matches(text)

    /** 可以直接问的几种 */
    fun questions(): List<Pair<String, String>> = if (isUrl) {
        listOf("总结这个网页" to "读一下这个网页，总结要点：\n${titled()}")
    } else {
        listOfNotNull(
            "解释" to "解释下面这段文字的意思：\n\n$text",
            "翻译" to "翻译下面这段文字（外文译成中文，中文译成英文），只给译文：\n\n$text",
            if (text.length > 80) "总结" to "总结下面这段文字的要点：\n\n$text" else null,
        )
    }

    fun ask(question: String) = if (isUrl) "$question\n\n${titled()}" else "$question\n\n$text"

    private fun titled() = if (title.isBlank()) text else "$title\n$text"

    companion object {
        private const val MAX = 30_000

        fun of(text: String?, title: String? = null): SharedText? =
            text?.trim()?.take(MAX)?.ifEmpty { null }?.let { SharedText(it, title?.trim().orEmpty().take(100)) }
    }
}

object Incoming {
    @Suppress("DEPRECATION")
    fun uris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
        Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty().take(Attachments.MAX_COUNT)
        else -> emptyList()
    }

    fun text(intent: Intent): SharedText? = when (intent.action) {
        Intent.ACTION_PROCESS_TEXT -> SharedText.of(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
        Intent.ACTION_SEND -> SharedText.of(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(), intent.getStringExtra(Intent.EXTRA_SUBJECT))
        else -> null
    }

    fun show(overlays: Overlays, shared: SharedText) = overlays.push { close ->
        val engine = WristApp.instance.engine
        fun ask(question: String) {
            close()
            engine.askInNewSession(question)
        }
        Page(if (shared.isUrl) "网页" else "选中的文字") {
            item { Hint(shared.title.ifBlank { shared.text }.let { if (it.length > 60) it.take(60) + "…" else it }) }
            shared.questions().forEach { (label, question) -> item { ItemCard(label) { ask(question) } } }
            item {
                ItemCard("自己提问") {
                    overlays.input(TextRequest("想问什么？") { q -> if (q.isNotBlank()) ask(shared.ask(q.trim())) })
                }
            }
            item { ActionButton("取消", onClick = close) }
        }
    }
}
