package com.rezkatv

import android.net.Uri
import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.widget.FrameLayout
import android.app.Activity
import android.app.AlertDialog
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

class PlayerActivity : Activity() {

    companion object {
        private const val PREFS = "progress"
        private const val TAIL_SECONDS = 60

        /** T10 (Astra): последнее воспроизведение закончилось ошибкой — DetailActivity при
         *  возврате сбрасывает stream-cache, следующий «Смотреть» делает ОДИН свежий ajax (без цикла). */
        @Volatile
        var lastPlaybackError = false

        fun savePosition(context: Context, movieKey: String, positionMs: Long, durationMs: Long) {
            if (movieKey.isEmpty() || positionMs <= 0 || durationMs <= 0) return
            val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (durationMs - positionMs < TAIL_SECONDS * 1000) {
                // почти досмотрено — убираем запись, чтобы не предлагать «продолжить»
                e.remove(movieKey).remove(movieKey + "_dur")
            } else {
                e.putLong(movieKey, positionMs).putLong(movieKey + "_dur", durationMs)
            }
            e.apply()
        }

        fun getPosition(context: Context, movieKey: String): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(movieKey, 0L)

        fun getDuration(context: Context, movieKey: String): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(movieKey + "_dur", 0L)

        fun clearPosition(context: Context, movieKey: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(movieKey).apply()
        }
    }

    private var player: ExoPlayer? = null
    private var movieKey: String = ""
    private var streams: List<StreamQuality> = emptyList()
    private var currentQuality: String = ""
    private var preferQuality: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val payload = intent.getStringExtra("streams") ?: run { finish(); return }
        val title = intent.getStringExtra("title") ?: "CineMAX"
        preferQuality = intent.getStringExtra("prefer") ?: ""
        movieKey = intent.getStringExtra("movieKey") ?: ""
        streams = payload.split("\n").mapNotNull { line ->
            val idx = line.indexOf('|')
            if (idx > 0) StreamQuality(line.substring(0, idx), line.substring(idx + 1)) else null
        }

        val container = FrameLayout(this)
        val playerView = PlayerView(this)
        container.addView(playerView)
        setContentView(container)

        player = ExoPlayer.Builder(this).build().also { p ->
            playerView.player = p
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    android.util.Log.e("RezkaTV", "player error: ${error.errorCode} ${error.message}", error)
                    lastPlaybackError = true
                    // DIAG: что реально вернул сервер по URL потока (HTML вместо видео?)
                    try {
                        val uri = player?.currentMediaItem?.localConfiguration?.uri
                        if (uri != null) {
                            // Astra: подписанные URL целиком не логируем — хост + длина.
                            android.util.Log.e("RezkaTV", "failed URL host=${android.net.Uri.parse(uri.toString()).host} len=${uri.toString().length}")
                            Thread {
                                try {
                                    val c = java.net.URL(uri.toString()).openConnection() as java.net.HttpURLConnection
                                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/126.0")
                                    c.setConnectTimeout(8000); c.setReadTimeout(8000)
                                    val ct = c.contentType
                                    val head = c.inputStream.use { it.readNBytes(300).toString(Charsets.ISO_8859_1) }
                                        .replace("\n", " ").replace("\r", "")
                                    android.util.Log.e("RezkaTV", "URL probe: http=${c.responseCode} type=$ct len=${c.contentLengthLong} head=$head")
                                } catch (e: Exception) {
                                    android.util.Log.e("RezkaTV", "URL probe err: ${e.javaClass.simpleName}: ${e.message}")
                                }
                            }.start()
                        }
                    } catch (_: Exception) {}
                    runOnUiThread {
                        AlertDialog.Builder(this@PlayerActivity)
                            .setTitle("Ошибка воспроизведения")
                            .setMessage(error.errorCode.toString() + "\n" + (error.message ?: ""))
                            .setPositiveButton("Закрыть") { d: android.content.DialogInterface, _ -> d.dismiss() }
                            .show()
                    }
                }
            })
        }

        setTitle(title)
        playQuality(preferredQuality())

        // авто-сохранение позиции каждые 5 секунд
        startProgressTicker()
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            saveNow()
            handler.postDelayed(this, 5000)
        }
    }

    private fun startProgressTicker() {
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 5000)
    }

    private fun saveNow() {
        val p = player ?: return
        if (movieKey.isEmpty()) return
        val dur = p.duration
        if (dur == androidx.media3.common.C.TIME_UNSET || dur <= 0) return
        savePosition(this, movieKey, p.currentPosition, dur)
    }

    private fun preferredQuality(): String {
        // явный приоритет от экрана деталей (например 720p у Filmix-гостя: 1080p там обрезано)
        if (preferQuality.isNotEmpty()) {
            streams.firstOrNull { it.quality == preferQuality }?.let { return it.quality }
        }
        // приоритет: 1080p > 720p > 480p > 360p > первое
        val order = listOf("1080p", "720p", "480p", "360p")
        for (q in order) {
            streams.firstOrNull { it.quality == q }?.let { return it.quality }
        }
        return streams.firstOrNull()?.quality ?: ""
    }

    private fun playQuality(quality: String) {
        val s = streams.firstOrNull { it.quality == quality } ?: return
        currentQuality = quality
        val startAt = intent.getLongExtra("startAt", 0L)
        android.util.Log.i("RezkaTV", "play: ${s.quality} ${s.url.take(200)}")
        player?.setMediaItem(MediaItem.fromUri(Uri.parse(s.url)))
        player?.prepare()
        if (startAt > 0) player?.seekTo(startAt)
        player?.playWhenReady = true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            showQualityMenu()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showQualityMenu() {
        val labels = streams.map { it.quality }.toTypedArray()
        if (labels.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Качество (сейчас: $currentQuality)")
            .setItems(labels) { _, which -> playQuality(streams[which].quality) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    override fun onPause() {
        super.onPause()
        // сохраняем прогресс при уходе с экрана (в т.ч. при нажатии BACK)
        saveNow()
    }

    override fun onDestroy() {
        super.onDestroy()
        saveNow()
        handler.removeCallbacks(ticker)
        player?.release()
        player = null
    }
}
