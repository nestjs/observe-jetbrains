package com.nestjs.observe.core

/**
 * Renders a hover. Class names, routes and above all error messages are
 * production data that anybody may have written, so each is escaped: a
 * message must not be able to draw a link or an image in the IDE.
 */
fun renderHover(blocks: List<HoverBlock>, pageUrl: (String) -> String): String =
    blocks.joinToString("") { lines ->
        "<p>" + lines.joinToString("<br>") { parts -> parts.joinToString("") { render(it, pageUrl) } } + "</p>"
    }

private fun render(part: HoverPart, pageUrl: (String) -> String): String = when (part) {
    is HoverPart.Text -> escapeHtml(part.text).let { if (part.bold) "<b>$it</b>" else it }
    is HoverPart.Code -> "<code>${escapeHtml(part.text)}</code>"
    is HoverPart.Link -> "<a href=\"${escapeHtml(pageUrl(part.page))}\">${escapeHtml(part.text)}</a>"
}

fun escapeHtml(text: String): String = buildString {
    for (char in text.replace(Regex("[\\s\\p{Cc}]+"), " ")) {
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(char)
        }
    }
}
