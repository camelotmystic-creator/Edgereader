package com.example.edgereader

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvTitle: TextView
    private lateinit var tvText: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var btnChapter: Button
    private lateinit var btnPlay: Button
    private lateinit var spVoice: Spinner
    private lateinit var sbSpeed: SeekBar

    private val voices = listOf(
        "Hoài My (Việt, nữ)" to "vi-VN-HoaiMyNeural",
        "Nam Minh (Việt, nam)" to "vi-VN-NamMinhNeural",
        "Aria (Anh, nữ)" to "en-US-AriaNeural",
        "Guy (Anh, nam)" to "en-US-GuyNeural"
    )

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            loadBook(uri, 0)
        }
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvTitle = findViewById(R.id.tvTitle)
        tvText = findViewById(R.id.tvText)
        tvStatus = findViewById(R.id.tvStatus)
        tvSpeed = findViewById(R.id.tvSpeed)
        btnChapter = findViewById(R.id.btnChapter)
        btnPlay = findViewById(R.id.btnPlay)
        spVoice = findViewById(R.id.spVoice)
        sbSpeed = findViewById(R.id.sbSpeed)

        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        // Giọng đọc
        Book.voice = Prefs.voice(this)
        spVoice.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, voices.map { it.first }
        )
        spVoice.setSelection(voices.indexOfFirst { it.second == Book.voice }.coerceAtLeast(0))
        spVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                Book.voice = voices[pos].second
                Prefs.setVoice(this@MainActivity, Book.voice)
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        // Tốc độ: -50% .. +50%
        Book.rate = Prefs.rate(this)
        sbSpeed.progress = Book.rate + 50
        updateSpeedLabel()
        sbSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                Book.rate = progress - 50
                updateSpeedLabel()
                if (fromUser) Prefs.setRate(this@MainActivity, Book.rate)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnOpen).setOnClickListener { openDoc.launch(arrayOf("*/*")) }

        btnPlay.setOnClickListener {
            if (Book.chunks.isEmpty()) {
                tvStatus.text = "Hãy chọn một file EPUB trước"
            } else {
                TtsService.send(this, TtsService.ACTION_TOGGLE)
            }
        }
        findViewById<Button>(R.id.btnNext).setOnClickListener { jump(1) }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { jump(-1) }

        btnChapter.setOnClickListener {
            if (Book.chapterTitles.isEmpty()) return@setOnClickListener
            val items = Book.chapterTitles.mapIndexed { i, t -> "${i + 1}. $t" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Chọn chương")
                .setItems(items) { _, which -> seekToChapter(which) }
                .show()
        }

        // Tự mở lại sách đang đọc dở
        if (Book.chunks.isEmpty()) {
            Prefs.lastUri(this)?.let { loadBook(Uri.parse(it), Prefs.pos(this)) }
        }
        refresh()
    }

    override fun onStart() {
        super.onStart()
        Book.onChange = { refresh() }
        refresh()
    }

    override fun onStop() {
        Book.onChange = null
        super.onStop()
    }

    private fun updateSpeedLabel() {
        val r = Book.rate
        tvSpeed.text = "Tốc độ đọc: " + (if (r >= 0) "+" else "") + r + "%"
    }

    private fun jump(delta: Int) {
        if (Book.chunks.isEmpty()) return
        if (Book.playing) {
            TtsService.send(this, if (delta > 0) TtsService.ACTION_NEXT else TtsService.ACTION_PREV)
        } else {
            Book.jumpChapter(delta)
            Prefs.setPos(this, Book.position)
            refresh()
        }
    }

    private fun seekToChapter(chapter: Int) {
        if (chapter !in Book.chapterStart.indices) return
        val target = Book.chapterStart[chapter]
        if (Book.playing) {
            TtsService.send(this, TtsService.ACTION_SEEK, target)
        } else {
            Book.position = target
            Prefs.setPos(this, target)
            refresh()
        }
    }

    private fun loadBook(uri: Uri, startPos: Int) {
        if (Book.playing) TtsService.send(this, TtsService.ACTION_STOP)
        tvStatus.text = "Đang mở sách…"
        Thread {
            try {
                val result = contentResolver.openInputStream(uri)?.use { EpubParser.parse(it) }
                    ?: throw IllegalStateException("Không đọc được file")
                runOnUiThread {
                    Book.title = result.title
                    Book.chapterTitles = result.chapterTitles
                    Book.chunks = result.chunks
                    Book.chapterStart = result.chapterStart
                    Book.position = startPos.coerceIn(0, result.chunks.size - 1)
                    Book.playing = false
                    Book.status = ""
                    Prefs.setLastUri(this, uri.toString(), Book.position)
                    refresh()
                }
            } catch (e: Exception) {
                runOnUiThread { tvStatus.text = "Không mở được sách: ${e.message}" }
            }
        }.start()
    }

    private fun refresh() {
        tvTitle.text = if (Book.title.isEmpty()) "Chưa chọn sách" else Book.title
        val c = Book.chunks.getOrNull(Book.position)
        if (c != null) {
            tvText.text = c.text
            btnChapter.text = "Chương ${c.chapter + 1}/${Book.chapterTitles.size}: ${Book.chapterTitles[c.chapter]}"
            val progress = "Đoạn ${Book.position + 1}/${Book.chunks.size}"
            tvStatus.text = if (Book.status.isEmpty()) progress else "$progress · ${Book.status}"
        } else {
            tvText.text = ""
            btnChapter.text = "Chương"
            if (Book.status.isNotEmpty()) tvStatus.text = Book.status
        }
        btnPlay.text = if (Book.playing) "⏸ Tạm dừng" else "▶ Đọc"
    }
}
