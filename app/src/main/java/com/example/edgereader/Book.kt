package com.example.edgereader

import android.content.Context

data class Chunk(val chapter: Int, val text: String)

object Book {
    var title = ""
    var chapterTitles: List<String> = emptyList()
    var chunks: List<Chunk> = emptyList()
    var chapterStart: List<Int> = emptyList()
    var position = 0
    var playing = false
    var status = ""
    var voice = "vi-VN-HoaiMyNeural"
    var rate = 0
    var onChange: (() -> Unit)? = null

    fun notifyChange() {
        onChange?.invoke()
    }

    fun jumpChapter(delta: Int) {
        if (chunks.isEmpty()) return
        val c = chunks[position].chapter
        val target = if (delta < 0 && position - chapterStart[c] > 2) {
            c
        } else {
            (c + delta).coerceIn(0, chapterStart.size - 1)
        }
        position = chapterStart[target]
    }
}

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("edge_reader", Context.MODE_PRIVATE)

    fun lastUri(c: Context): String? = sp(c).getString("uri", null)
    fun setLastUri(c: Context, uri: String, pos: Int) {
        sp(c).edit().putString("uri", uri).putInt("pos", pos).apply()
    }

    fun pos(c: Context): Int = sp(c).getInt("pos", 0)
    fun setPos(c: Context, p: Int) {
        sp(c).edit().putInt("pos", p).apply()
    }

    fun voice(c: Context): String = sp(c).getString("voice", "vi-VN-HoaiMyNeural") ?: "vi-VN-HoaiMyNeural"
    fun setVoice(c: Context, v: String) {
        sp(c).edit().putString("voice", v).apply()
    }

    fun rate(c: Context): Int = sp(c).getInt("rate", 0)
    fun setRate(c: Context, r: Int) {
        sp(c).edit().putInt("rate", r).apply()
    }
}
