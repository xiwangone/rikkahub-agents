package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HtmlToMarkdownTest {
    @Test
    fun `headings emphasis links and lists convert`() {
        val html = "<h2>Title</h2><p>Hello <strong>bold</strong> and <em>italic</em> " +
            "<a href=\"https://example.com\">link</a></p><ul><li>one</li><li>two</li></ul>"
        assertEquals(
            "## Title\n\nHello **bold** and *italic* [link](https://example.com)\n\n- one\n- two",
            htmlToMarkdown(html),
        )
    }

    @Test
    fun `entities decode and script content drops`() {
        val html = "<script>alert(1)</script><p>a &amp; b &lt;c&gt;</p>"
        val result = htmlToMarkdown(html)
        assertEquals("a & b <c>", result)
        assertFalse(result.contains("alert"))
    }

    @Test
    fun `code and quote convert`() {
        assertEquals("`x=1`", htmlToMarkdown("<code>x=1</code>"))
        assertEquals("> quoted", htmlToMarkdown("<blockquote>quoted</blockquote>"))
    }
}
