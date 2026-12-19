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
            // Astra UPDATE#10 §3: удалять парный ключ _dur вместе с позицией
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(movieKey).remove(movieKey + "_dur").apply()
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

        // T12c: datavex/interkh CDN отдаёт 410 Gone на UA «ExoPlayer/...» — браузерный
        // UA (проверено полем: probe 200 против ExoPlayer 410 на одном URL).
        // T12e: CDN interkh отдаёт сегменты только с ПОЛНЫМ desktop-Chrome UA
        // (проверено: Android/ExoPlayer/укорочённые → 410/503, desktop Windows Chrome → 200)
        val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
            .setAllowCrossProtocolRedirects(true)
        val dataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(this, httpFactory)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSourceFactory))
            .build().also { p ->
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
                                // T12c: многоуровневый probe — master -> первый child -> первый сегмент.
                                // 410 приходит на HlsMediaChunk (child/segment), не на master.
                                val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                                fun probeUrl(u: String, label: String, referer: String? = null, extra: Map<String, String> = emptyMap()): String {
                                    return try {
                                        val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                                        c.setRequestProperty("User-Agent", ua)
                                        if (referer != null) c.setRequestProperty("Referer", referer)
                                        for ((k, v) in extra) c.setRequestProperty(k, v)
                                        c.setConnectTimeout(8000); c.setReadTimeout(8000)
                                        val code = c.responseCode
                                        val stream = if (code in 200..399) c.inputStream else c.errorStream
                                        val body = stream?.use { input ->
                                            val buf = java.io.ByteArrayOutputStream()
                                            val tmp = ByteArray(256)
                                            var total = 0
                                            while (total < 4000) {
                                                val r = input.read(tmp, 0, minOf(256, 4000 - total))
                                                if (r <= 0) break
                                                buf.write(tmp, 0, r); total += r
                                            }
                                            String(buf.toByteArray(), Charsets.ISO_8859_1)
                                        } ?: ""
                                        android.util.Log.e("RezkaTV", "probe $label: http=$code type=${c.contentType} len=${body.length} head=${body.take(180).replace('\n', ' ')}")
                                        body
                                    } catch (e: Throwable) {
                                        android.util.Log.e("RezkaTV", "probe $label err: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
                                        ""
                                    }
                                }
                                try {
                                    val masterBody = probeUrl(uri.toString(), "master")
                                    // первый URI="..." (аудио-группа) из master
                                    val child = Regex("URI=\"([^\"]+)\"").find(masterBody)?.groupValues?.get(1)
                                    if (child != null) {
                                        val childUrl = java.net.URI(uri.toString()).resolve(child)?.toString() ?: child
                                        val childBody = probeUrl(childUrl, "child")
                                        // первый сегмент из child-плейлиста
                                        val seg = Regex("^(?!#)(\\S+)", RegexOption.MULTILINE).find(childBody)?.groupValues?.get(1)
                                        if (seg != null) {
                                            val segUrl = java.net.URI(childUrl).resolve(seg)?.toString() ?: seg
                                            android.util.Log.e("RezkaTV", "seg raw: $seg")
                                            android.util.Log.e("RezkaTV", "seg url: $segUrl")
                                            probeUrl(segUrl, "seg")
                                            probeUrl(segUrl, "seg+ref", childUrl)
                                            // сырой вариант без URI.resolve (могла нормализовать подпись)
                                            if (segUrl != seg) probeUrl(seg, "seg-raw")
                                            // T12c: матрица гипотез — что требует CDN для сегмента
                                            val embedCookies = try {
                                                val ec = java.net.URL("https://api.datavex.ws/embed/movie/90039").openConnection() as java.net.HttpURLConnection
                                                ec.setRequestProperty("User-Agent", ua)
                                                ec.connectTimeout = 8000; ec.readTimeout = 8000
                                                val code = ec.responseCode
                                                val sc = ec.getHeaderField("Set-Cookie") ?: ""
                                                android.util.Log.e("RezkaTV", "embed cookie probe: http=$code cookie=${sc.take(120)}")
                                                // T12c: лог Region HTML вокруг hls/seg — модифицирует ли JS URL сегментов
                                                val ebody = ec.inputStream.use { input ->
                                                    val buf = java.io.ByteArrayOutputStream(); val tmp = ByteArray(512)
                                                    var total = 0
                                                    while (total < 20000) {
                                                        val r = input.read(tmp, 0, minOf(512, 20000 - total))
                                                        if (r <= 0) break
                                                        buf.write(tmp, 0, r); total += r
                                                    }
                                                    String(buf.toByteArray(), Charsets.UTF_8)
                                                }
                                                val h = ebody.indexOf("hls")
                                                if (h >= 0) android.util.Log.e("RezkaTV", "embed@hls: ${ebody.substring(maxOf(0, h - 200), minOf(ebody.length, h + 700)).replace('\n', ' ')}")
                                                val t = ebody.indexOf(".ts")
                                                if (t >= 0) android.util.Log.e("RezkaTV", "embed@ts: ${ebody.substring(maxOf(0, t - 200), minOf(ebody.length, t + 400)).replace('\n', ' ')}")
                                                sc
                                            } catch (e: Throwable) { "" }
                                            if (embedCookies.isNotBlank())
                                                probeUrl(segUrl, "seg+cookie", extra = mapOf("Cookie" to embedCookies))
                                            probeUrl(segUrl, "seg+range", extra = mapOf("Range" to "bytes=0-"))
                                            probeUrl(segUrl, "seg+origin", extra = mapOf("Origin" to "https://api.datavex.ws"))
                                // T12d: тот же сегмент через uTLS Chrome-отпечаток (JA3-гипотеза)
                                android.util.Log.e("RezkaTV", "probe seg+utls: ${MirrorsApi.probeUtls(segUrl, ua)}")
                                        }
                                    }
                                } catch (e: Throwable) {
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
        // T12c: media3 DefaultMediaSourceFactory выбирает HlsMediaSource.Factory только по
        // суффиксу .m3u8 в URI или ЯВНОМУ mimeType. Подписанные datavex/collaps-ссылки не
        // оканчиваются на .m3u8 -> IllegalStateException "No suitable media source factory
        // found for content type: 2" и падение процесса. Ставим MIME явно + try/catch.
        val builder = MediaItem.Builder().setUri(Uri.parse(s.url))
        val isHls = s.url.contains(".m3u8", true) || title.contains("[Collaps]", true) || title.contains("[Kinokong]", true)
        val isDash = s.url.contains(".mpd", true)
        when {
            isHls -> builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            isDash -> builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD)
        }
        try {
            player?.setMediaItem(builder.build())
            player?.prepare()
            if (startAt > 0) player?.seekTo(startAt)
            player?.playWhenReady = true
        } catch (e: Exception) {
            android.util.Log.e("RezkaTV", "setMediaItem failed: ${e.javaClass.simpleName}: ${e.message?.take(150)}")
            lastPlaybackError = true
            runOnUiThread {
                AlertDialog.Builder(this@PlayerActivity)
                    .setTitle("Ошибка воспроизведения")
                    .setMessage(e.javaClass.simpleName + "\n" + (e.message ?: ""))
                    .setPositiveButton("Закрыть") { d: android.content.DialogInterface, _ -> d.dismiss() }
                    .show()
            }
        }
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
