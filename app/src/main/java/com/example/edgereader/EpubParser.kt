package com.example.edgereader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipInputStream

object EpubParser {
    private const val MARK = "¶¶"
    private const val MAX = 350

    class Result(
        val title: String,
        val chapterTitles: List<String>,
        val chunks: List<Chunk>,
        val chapterStart: List<Int>
    )

    fun parse(input: InputStream): Result {
        val files = HashMap<String, ByteArray>()
        ZipInputStream(input).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val l = e.name.lowercase()
                    if (l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm") ||
                        l.endsWith(".opf") || l.endsWith(".xml")
                    ) {
                        files[e.name] = zis.readBytes()
                    }
                }
                e = zis.nextEntry
            }
        }

        val container = files["META-INF/container.xml"]
            ?: throw IllegalArgumentException("Không phải file EPUB hợp lệ")
        val opfPath = xml(String(container, Charsets.UTF_8)).select("rootfile").attr("full-path")
        val opfBytes = files[opfPath] ?: throw IllegalArgumentException("Không tìm thấy mục lục EPUB")
        val opf = xml(String(opfBytes, Charsets.UTF_8))

        val bookTitle = opf.select("metadata > title").first()?.text()?.trim().orEmpty()
            .ifEmpty { "Sách không tên" }

        val manifest = HashMap<String, String>()
        for (item in opf.select("manifest > item")) {
            manifest[item.attr("id")] = item.attr("href")
        }
        val opfDir = opfPath.substringBeforeLast('/', "")

        val chapterTitles = ArrayList<String>()
        val chunks = ArrayList<Chunk>()
        val starts = ArrayList<Int>()

        for (ref in opf.select("spine > itemref")) {
            val href = manifest[ref.attr("idref")] ?: continue
            val clean = URLDecoder.decode(href.substringBefore('#'), "UTF-8")
            val path = resolve(opfDir, clean)
            val bytes = files[path] ?: continue
            val (heading, paragraphs) = extract(String(bytes, Charsets.UTF_8))
            if (paragraphs.isEmpty()) continue
            val parts = chunkify(paragraphs)
            if (parts.isEmpty()) continue
            val idx = chapterTitles.size
            chapterTitles.add(heading ?: "Phần ${idx + 1}")
            starts.add(chunks.size)
            for (p in parts) chunks.add(Chunk(idx, p))
        }

        if (chunks.isEmpty()) throw IllegalArgumentException("Sách không có nội dung chữ để đọc")
        return Result(bookTitle, chapterTitles, chunks, starts)
    }

    private fun xml(s: String): Document {
        val stripped = s.trimStart('\uFEFF').replace(Regex("<(/?)[A-Za-z0-9_.-]+:"), "<\$1")
        return Jsoup.parse(stripped, "", Parser.xmlParser())
    }

    private fun resolve(dir: String, href: String): String {
        val full = if (dir.isEmpty()) href else "$dir/$href"
        val stack = ArrayList<String>()
        for (seg in full.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(seg)
            }
        }
        return stack.joinToString("/")
    }

    private fun extract(html: String): Pair<String?, List<String>> {
        val doc = Jsoup.parse(html)
        val heading = doc.select("h1, h2, h3").first()?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }?.take(80)
        doc.select("script, style").remove()
        doc.select("br").after(MARK)
        doc.select("p, h1, h2, h3, h4, h5, h6, li, div, tr, blockquote").prepend(MARK)
        val text = doc.body().text()
        val paragraphs = text.split(MARK)
            .map { it.trim() }
            .filter { p -> p.any { c -> c.isLetterOrDigit() } }
        return Pair(heading, paragraphs)
    }

    private fun chunkify(paragraphs: List<String>): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (p in paragraphs) {
            val pieces = if (p.length <= MAX) listOf(p) else splitSentences(p)
            for (s in pieces) {
                if (sb.isNotEmpty() && sb.length + s.length + 1 > MAX) {
                    out.add(sb.toString().trim())
                    sb.setLength(0)
                }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(s)
            }
        }
        if (sb.isNotBlank()) out.add(sb.toString().trim())
        return out
    }

    private fun splitSentences(p: String): List<String> {
        val out = ArrayList<String>()
        for (part in p.split(Regex("(?<=[.!?…;:])\\s+"))) {
            var s = part.trim()
            while (s.length > MAX) {
                var cut = s.lastIndexOf(' ', MAX)
                if (cut <= 0) cut = MAX
                out.add(s.substring(0, cut).trim())
                s = s.substring(cut).trim()
            }
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }
}
