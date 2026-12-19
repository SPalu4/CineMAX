package com.rezkatv

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.app.Activity

class DetailActivity : Activity() {

    private var info: MovieInfo? = null
    private var currentTranslatorId: Int = 0
    private var currentEpisode: Episode? = null
    private var streams: List<StreamQuality> = emptyList()
    // Astra UPDATE #6.3: после ошибки плеера следующий «Смотреть» = РОВНО ОДИН свежий запрос
    // для выбранного tid; остальные переводы — только если свежий ответ явно отвергнут.
    private var freshOnlyTid = false

    // --- Filmix (независимый источник, без стены) ---
    private var useFilmix = false
    private var filmixBusy = false
    private var fFilmixId = 0
    private var fIsSeries = false
    private var fTranslations: List<FilmixApi.MovieTranslation> = emptyList()
    private var fTransIndex = 0
    private var fSeries: List<FilmixApi.SeriesEpisode> = emptyList()
    private var fEpisodeIndex = 0

    // --- Mirrors (Kinobox + Alloha агрегаторы) ---
    private var useMirrors = false
    private var mirrorsBusy = false
    private var mPlayers: List<MirrorsApi.MirrorPlayer> = emptyList()
    private var mAlloha: MirrorsApi.AllohaIframe? = null
    private var mCollaps: MirrorsApi.CollapsStreams? = null
    /** T12c: возраст ссылки Collaps — datavex-токены fckz2 короткоживущие (410 Gone). */
    @Volatile private var mCollapsAt = 0L
    private var mTransId: Int? = null
    private var mStreams: List<StreamQuality> = emptyList()

    // --- T15.2: Kinokong — полный источник (каталог+жанры+плеер) ---
    private var useKinokong = false
    private var kUuid = ""

    private lateinit var titleView: TextView
    private lateinit var descView: TextView
    private lateinit var translatorsLayout: LinearLayout
    private lateinit var mirrorsLayout: LinearLayout
    private lateinit var episodesLayout: LinearLayout
    private lateinit var playButton: Button
    private lateinit var sourceButton: Button
    private lateinit var statusView: TextView
    private lateinit var progress: ProgressBar

    private lateinit var eyebrowView: TextView
    private lateinit var posterView: ImageView

    // T13.3 (Astra §2): UI выбора серий — панель «Сезоны и серии»
    private lateinit var seasonsBtn: Button
    private var explicitEpisode: Pair<Int, String>? = null   // серия, явно выбранная в панели (приоритет №1)
    private var panelWasOpen = false                          // восстановление после плеера
    private var panelSeason: Int? = null                      // запомненный сезон при восстановлении
    private var panelEpBox: LinearLayout? = null              // колонка серий панели (для возврата фокуса)
    private var pendingPanelFocus: String? = null             // серия для фокуса при открытии/восстановлении
    private var episodePanel: View? = null

    // Постер из intent-extra карточки каталога (wall-страница rezka og:image не отдаёт)
    private var extraPoster: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Диагностика зеркал без UI: adb shell am start -n com.rezkatv/.DetailActivity --es diag_title "Рокки Это Я"
        intent.getStringExtra("diag_title")?.let { runMirrorsDiag(it); finish(); return }
        intent.getStringExtra("diag_url")?.let { runUrlDiag(it); finish(); return }
        val url = intent.getStringExtra("url") ?: run { finish(); return }

        val rootBg = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = Ui.background()
            setPadding(Ui.dp(36), Ui.dp(24), Ui.dp(36), Ui.dp(24))
        }
        val scroll = ScrollView(this)
        scroll.addView(rootBg)

        // панель-«диалог» как в макете: постер слева, инфо справа
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.rounded(Ui.PANEL, 22, 0x22FFFFFF, 1)
            setPadding(Ui.dp(24), Ui.dp(24), Ui.dp(30), Ui.dp(24))
        }
        rootBg.addView(panel)

        // T17.3: statusView BELOW the panel (not inside right column).
        // Root cause: statusView was last child of 'right' (MATCH_PARENT height in horizontal
        // panel). Panel height = poster height (648px). Right column content fills exactly 648px.
        // statusView got 0 height → invisible → uiautomator skipped it → "тихий отказ".
        // Fix: place statusView in rootBg below panel where it's never constrained by poster.
        statusView = TextView(this).apply {
            setTextColor(Ui.GOLD)
            textSize = 12f
            setPadding(0, Ui.dp(10), 0, 0)
        }
        rootBg.addView(statusView)

        // левая колонка — постер
        posterView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(216), Ui.dp(324))
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.rounded(0xFF1A2233.toInt(), 16)
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        panel.addView(posterView)

        // правая колонка
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(Ui.dp(26), Ui.dp(4), 0, 0)
        }
        panel.addView(right)

        eyebrowView = TextView(this).apply {
            text = "ЗАГРУЗКА…"
            setTextColor(Ui.ACCENT)
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
        }
        right.addView(eyebrowView)

        titleView = TextView(this).apply {
            setTextColor(Ui.TEXT)
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, Ui.dp(8), 0, Ui.dp(6))
        }
        right.addView(titleView)

        sourceButton = Button(this).apply {
            text = "Источник: Rezka"
            textSize = 11f
            isAllCaps = false
            isFocusable = true
            background = Ui.rounded(0x14FFFFFF, 10, Ui.STROKE, 1)
            setTextColor(Ui.TEXT)
            setPadding(Ui.dp(12), Ui.dp(6), Ui.dp(12), Ui.dp(6))
            layoutParams = LinearLayout.LayoutParams(Ui.dp(190), Ui.dp(32)).also { it.setMargins(0, 0, 0, Ui.dp(10)) }
            setOnClickListener { onSourceToggle() }
        }
        right.addView(sourceButton)

        descView = TextView(this).apply {
            setTextColor(Ui.MUTED)
            textSize = 12f
            maxLines = 5
            setPadding(0, 0, 0, Ui.dp(12))
        }
        right.addView(descView)

        translatorsLayout = makeHLine("ОЗВУЧКА")
        translatorsLayout.visibility = View.GONE
        right.addView(translatorsLayout)

        mirrorsLayout = makeHLine("ЗЕРКАЛА (Alloha/Kinobox)")
        mirrorsLayout.visibility = View.GONE
        right.addView(mirrorsLayout)

        episodesLayout = makeHLine("СЕРИИ")
        episodesLayout.visibility = View.GONE
        right.addView(episodesLayout)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(14), 0, 0)
        }
        playButton = Button(this).apply {
            text = "▶  СМОТРЕТЬ"
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            isFocusable = true
            background = Ui.rounded(Ui.ACCENT, 12)
            setTextColor(Ui.ACCENT_DARK)
            setPadding(Ui.dp(26), Ui.dp(11), Ui.dp(26), Ui.dp(11))
            layoutParams = LinearLayout.LayoutParams(Ui.dp(220), Ui.dp(44))
            setOnClickListener { onPlayClick() }
        }
        actions.addView(playButton)
        seasonsBtn = Button(this).apply {
            text = "☰ Сезоны и серии"
            textSize = 12f
            isAllCaps = false
            isFocusable = true
            background = Ui.pillBg(12)
            setTextColor(Ui.pillText())
            setPadding(Ui.dp(14), Ui.dp(10), Ui.dp(14), Ui.dp(10))
            layoutParams = LinearLayout.LayoutParams(Ui.dp(190), Ui.dp(44)).also { it.marginStart = Ui.dp(10) }
            visibility = View.GONE
            setOnClickListener { showEpisodePanel() }
        }
        actions.addView(seasonsBtn)
        val backBtn = Button(this).apply {
            text = "← Назад"
            textSize = 12f
            isAllCaps = false
            isFocusable = true
            background = Ui.pillBg(12)
            setTextColor(Ui.pillText())
            setPadding(Ui.dp(18), Ui.dp(10), Ui.dp(18), Ui.dp(10))
            layoutParams = LinearLayout.LayoutParams(Ui.dp(120), Ui.dp(44)).also { it.marginStart = Ui.dp(10) }
            setOnClickListener { finish() }
        }
        actions.addView(backBtn)
        right.addView(actions)

        val overlay = FrameLayout(this)
        overlay.addView(
            scroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        // 18.12 (T6): компактный спиннер 56dp вместо wrap_content (на стике дефолтный растягивался).
        progress = ProgressBar(this, null, android.R.attr.progressBarStyle)
        progress.visibility = View.VISIBLE
        progress.indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        val progressLp = FrameLayout.LayoutParams(Ui.dp(56), Ui.dp(56), Gravity.CENTER)
        progressLp.gravity = Gravity.CENTER
        overlay.addView(progress, progressLp)
        setContentView(overlay)

        val direct = intent.getBooleanExtra("f_direct", false)
        val fTitle = intent.getStringExtra("f_title").orEmpty()
        val fPoster = intent.getStringExtra("f_poster").orEmpty()
        extraPoster = fPoster

        Thread {
            if (isFinishing || isDestroyed) return@Thread
            if (direct) {
                // Карточка из каталога Filmix — идём напрямую по postId из URL
                val pid = Regex("/(\\d{2,7})-[a-z]").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val stub = MovieInfo(
                    id = pid.toLong(), title = fTitle.ifBlank { "Загрузка…" }, poster = fPoster,
                    description = "", isSeries = false, defaultTranslatorId = 0,
                    translators = emptyList(), episodes = emptyList()
                )
                info = stub
                useFilmix = true
                runOnUiThread {
                    titleView.text = stub.title
                    sourceButton.text = "Источник: Filmix"
                    sourceButton.background = Ui.rounded(Ui.ACCENT, 10)
                    sourceButton.setTextColor(Ui.ACCENT_DARK)
                }
                if (pid > 0) loadFilmixById(pid)
                else runOnUiThread { progress.visibility = View.GONE; statusView.text = "Filmix: id не найден" }
                return@Thread
            }
            // T15.2: Kinokong — карточка из JSON API /api/films/{uuid}, плеер из players[]
            // (живой только Collaps). DOM-страница /film/{uuid} = SPA, не парсим.
            KinokongApi.uuidFromUrl(url)?.let { uuid ->
                loadKinokong(uuid)
                return@Thread
            }
            try {
                val movieRaw = RezkaApi.fetchMovie(url)
                // T12c: заголовок карточки каталога (fTitle) точнее обратной
                // транслитерации walled-slug: «Человек Паук Новый Ден» (den→Ден,
                // без пунктуации) ломает точные совпадения Alloha/Collaps.
                val movie = if (fTitle.isNotBlank()) movieRaw.copy(title = fTitle) else movieRaw
                info = movie
                currentTranslatorId = movie.defaultTranslatorId
                currentEpisode = movie.episodes.firstOrNull()
                runOnUiThread { render(movie) }
                // T3: ajax-проба get_cdn_* по известным tid ДО фолбэка на Filmix.
                // Даже под стеной ajax-стрим API жив; tid'ы берутся из карточки или из tid-кэша.
                // Найденные стримы прогоняются через StubCheck (анти-заглушка, T4).
                if (movie.embeddedStreams.isEmpty() && !useFilmix && !useMirrors) {
                    android.util.Log.i("RezkaTV", "no embedded streams for id=${movie.id} -> ajax probe (tids=${movie.translators.map { it.id }})")
                    Thread {
                        if (isFinishing) return@Thread
                        val ep = currentEpisode
                        val season = ep?.season ?: 0
                        val episode = ep?.number ?: 0
                        // T9 (Astra §1): tid'ы карточки — источник истины; выбранный перевод первым;
                        // отвергнутые сервером пропускаем; число проб ограничено (max 4).
                        var tids = movie.translators.map { it.id }
                        if (tids.isEmpty() && movie.defaultTranslatorId > 0) tids = listOf(movie.defaultTranslatorId)
                        if (tids.isEmpty()) tids = RezkaApi.cachedTids(movie.id)
                        val ordered = mutableListOf<Int>()
                        if (currentTranslatorId > 0) ordered.add(currentTranslatorId)
                        for (t in tids) if (t !in ordered && !RezkaApi.isBadTid(movie.id, t)) ordered.add(t)
                        tids = ordered.take(4)
                        var found = emptyList<StreamQuality>()
                        var rawTotal = 0
                        for (t in tids) {
                            try {
                                val list = RezkaApi.fetchStreams(movie, t, season, episode)
                                if (list.isEmpty()) continue
                                rawTotal += list.size
                                // Классификация (T4.1): премиум-флаг из ajax — сигнал №1
                                val res = StubCheck.filter(list, RezkaApi.lastAjaxPremium)
                                if (res.kept.isNotEmpty()) { found = res.kept; break }
                            } catch (e: Exception) {
                                android.util.Log.w("RezkaTV", "ajax probe tid=$t: ${e.javaClass.simpleName}")
                            }
                        }
                        if (isFinishing) return@Thread
                        if (found.isNotEmpty()) {
                            streams = found
                            android.util.Log.i("RezkaTV", "ajax probe OK: ${found.size} качеств через rezka-ajax")
                            runOnUiThread {
                                statusView.text = "Качества: " + found.joinToString(", ") { it.quality } + "  (rezka-ajax)"
                                progress.visibility = View.GONE
                            }
                        } else {
                            // Saмотест 18.12 + Astra UPDATE #7: подтверждённая премиум-заглушка
                            // остаётся на Rezka — статус показываем, Filmix его не маскирует,
                            // чипсы озвучек не сбрасываем. «Смотреть» повторит свежий ajax
                            // для выбранного tid (заглушки в кэш не кладутся).
                            val noTids = tids.isEmpty()
                            val verdict = when {
                                RezkaApi.lastAjaxPremium -> "премиум-заглушка (premium_content=1)"
                                noTids && rawTotal == 0 -> "tid'ы неизвестны (wall-страница, ajax не вызывался)"
                                else -> "заглушка/стена"
                            }
                            val stay = RezkaApi.lastAjaxPremium
                            android.util.Log.i("RezkaTV", "ajax probe: стримов нет (всего сырых: $rawTotal, $verdict)" + if (stay) " -> остаёмся на Rezka" else " -> Filmix fallback")
                            runOnUiThread {
                                if (stay) {
                                    statusView.text = "⚠️ Премиум-контент: Rezka отдаёт заглушку (premium_content=1). «Смотреть» повторит свежий запрос; Filmix — вручную кнопкой «Источник»."
                                } else {
                                    statusView.text = "⚠️ Rezka: $verdict — Filmix fallback"
                                    onSourceToggle()
                                }
                            }
                        }
                    }.start()
                }
            } catch (e: Exception) {
                android.util.Log.w("RezkaTV", "fetchMovie failed: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
                if (!useFilmix && !useMirrors) {
                    // Карточка Rezka не отдалась (премиум-стенка и т.п.) — пробуем Filmix.
                    android.util.Log.i("RezkaTV", "rezka card failed -> auto-switch to Filmix")
                    runOnUiThread { onSourceToggle() }
                } else {
                    runOnUiThread {
                        statusView.text = "Ошибка загрузки: ${e.message}"
                        progress.visibility = View.GONE
                    }
                }
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        // T10 (Astra): ошибка воспроизведения в PlayerActivity -> сброс stream-cache;
        // следующий «Смотреть» делает один свежий ajax-запрос (без зацикливания).
        if (PlayerActivity.lastPlaybackError) {
            PlayerActivity.lastPlaybackError = false
            val m = info
            if (m != null && !useFilmix && !useMirrors) {
                android.util.Log.i("RezkaTV", "playback error -> streams invalidated for id=${m.id}, fresh ajax на следующий «Смотреть»")
                RezkaApi.invalidateStreams(m.id)
                freshOnlyTid = true
                streams = emptyList()
                statusView.text = "Ошибка воспроизведения: потоки сброшены. Нажмите «Смотреть» — будет один свежий запрос."
            }
        }
        // T13.3 (Astra §2): после плеера — восстановить панель «Сезоны и серии»
        // (тот же сезон + фокус на выбранной/последней серии)
        if (panelWasOpen && episodePanel == null) {
            android.util.Log.i("RezkaTV", "resume: восстановление панели сезонов/серий")
            showEpisodePanel()
        }
        // метка «Продолжить» устаревала после смены указателя/плеера (полевой баг T13.3)
        info?.let { updatePlayLabel(it) }
    }

    // T13.3: при потере/возврате фокуса окна (плеер поверх) панель должна вернуть фокус себе
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) episodePanel?.post { reapplyPanelFocus() }
    }

    // T13.3: BACK при открытой панели закрывает только панель, а не всю activity
    // (полевой баг: фокус вне панели -> BACK уводил на launcher)
    override fun onBackPressed() {
        if (episodePanel != null) { closeEpisodePanel(); return }
        super.onBackPressed()
    }

    private fun reapplyPanelFocus() {
        val box = panelEpBox ?: return
        val target = pendingPanelFocus?.let { f -> (0 until box.childCount).firstOrNull { box.getChildAt(it).tag == f } }
        (target?.let { box.getChildAt(it) } ?: box.getChildAt(0))?.requestFocus()
    }

    private fun makeHLine(label: String): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ui.dp(4), 0, Ui.dp(8))
        }
        val head = TextView(this).apply {
            text = label
            setTextColor(0xFF72798A.toInt())
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, Ui.dp(6))
        }
        wrap.addView(head)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, Ui.dp(4))
        }
        val scrollH = HorizontalScrollView(this)
        scrollH.addView(row)
        wrap.addView(scrollH)
        wrap.tag = row
        return wrap
    }

    @Suppress("UNUSED_PARAMETER")
    private fun hlineRow(wrap: LinearLayout): LinearLayout = wrap.tag as LinearLayout

    private fun render(movie: MovieInfo) {
        titleView.text = movie.title
        descView.text = movie.description
        eyebrowView.text = (if (movie.isSeries) "СЕРИАЛ" else "ФИЛЬМ") +
            (if (useKinokong) "  •  KINOKONG" else if (useMirrors) "  •  MIRRORS" else if (useFilmix) "  •  FILMIX" else "  •  REZKA")
        // T15.3: постер-CDN Kinokong блокируется на TLS/SNI — https→http rewrite перед Glide
        val posterUrl = KinokongApi.posterRewrite(movie.poster.ifBlank { extraPoster })
        if (posterUrl.isNotBlank() && posterView.drawable == null) {
            try {
                com.bumptech.glide.Glide.with(this)
                    .load(posterUrl)
                    .transform(com.bumptech.glide.load.resource.bitmap.RoundedCorners(Ui.dp(16)))
                    .into(posterView)
            } catch (_: Exception) {}
        }

        val tRow = hlineRow(translatorsLayout)
        tRow.removeAllViews()
        translatorsLayout.visibility = View.VISIBLE
        mirrorsLayout.visibility = View.GONE
        if (useKinokong) {
            // T15.2: озвучки из Collaps-embed (audio.names) — информационные чипсы;
            // выбор дорожки — внутри плеера (мульти-аудио master.m3u8, ExoPlayer треки).
            val names = (mCollaps?.audioNames ?: emptyList()).filter { it.isNotBlank() }.distinct()
            if (names.isEmpty()) translatorsLayout.visibility = View.GONE
            for (n in names) {
                val b = Ui.makeChip(this, n)
                b.isFocusable = false
                b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(34)).also { it.marginEnd = Ui.dp(7) }
                tRow.addView(b)
            }
        } else if (useMirrors) {
            // озвучки из Alloha fileList
            val tr = mAlloha?.translations ?: emptyList()
            if (tr.isEmpty()) translatorsLayout.visibility = View.GONE
            for ((idx, t) in tr.withIndex()) {
                val b = Ui.makeChip(this, t.second)
                val active = mTransId == null && idx == 0 || mTransId == t.first
                b.background = if (active) Ui.rounded(Ui.ACCENT, 10) else Ui.rounded(0x14FFFFFF, 10, Ui.STROKE, 1)
                b.setTextColor(if (active) Ui.ACCENT_DARK else Ui.TEXT)
                b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(34)).also { it.marginEnd = Ui.dp(7) }
                b.isFocusable = true
                b.setOnClickListener {
                    mTransId = t.first
                    mStreams = emptyList()
                    render(info!!)
                }
                tRow.addView(b)
            }
            // список зеркал Kinobox
            val mRow = hlineRow(mirrorsLayout)
            mRow.removeAllViews()
            mirrorsLayout.visibility = if (mPlayers.isEmpty()) View.GONE else View.VISIBLE
            for (p in mPlayers) {
                val b = Ui.makeChip(this, p.type + if (p.iframeUrl == null) " (нет)" else "")
                b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(30)).also { it.marginEnd = Ui.dp(7) }
                b.isFocusable = true
                b.setOnClickListener {
                    statusView.text = "Зеркало ${p.type}: ${p.iframeUrl ?: "ссылка отсутствует"}"
                }
                mRow.addView(b)
            }
        } else if (useFilmix) {
            for ((idx, t) in fTranslations.withIndex()) {
                val b = Ui.makeChip(this, t.name)
                val active = idx == fTransIndex
                b.background = if (active) Ui.rounded(Ui.ACCENT, 10) else Ui.rounded(0x14FFFFFF, 10, Ui.STROKE, 1)
                b.setTextColor(if (active) Ui.ACCENT_DARK else Ui.TEXT)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(34)).also { it.marginEnd = Ui.dp(7) }
                b.layoutParams = lp
                b.isFocusable = true
                b.setOnClickListener {
                    fTransIndex = idx
                    streams = emptyList()
                    fEpisodeIndex = 0
                    if (fIsSeries) loadFilmixSeries()
                    else runOnUiThread { render(info!!) }
                }
                tRow.addView(b)
            }
        } else {
            for (t in movie.translators) {
                val b = Ui.makeChip(this, t.name)
                val active = t.id == currentTranslatorId
                b.background = if (active) Ui.rounded(Ui.ACCENT, 10) else Ui.rounded(0x14FFFFFF, 10, Ui.STROKE, 1)
                b.setTextColor(if (active) Ui.ACCENT_DARK else Ui.TEXT)
                b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(34)).also { it.marginEnd = Ui.dp(7) }
                b.isFocusable = true
                b.setOnClickListener {
                    currentTranslatorId = t.id
                    streams = emptyList()
                    render(info!!)
                }
                tRow.addView(b)
            }
        }

        val eRow = hlineRow(episodesLayout)
        eRow.removeAllViews()
        if (useMirrors) {
            episodesLayout.visibility = View.GONE
        } else if (useFilmix) {
            if (fIsSeries && fSeries.isNotEmpty()) {
                episodesLayout.visibility = View.VISIBLE
                for ((idx, ep) in fSeries.withIndex()) {
                    val b = Ui.makeChip(this, "S${ep.season}E${ep.number}", small = true)
                    val active = idx == fEpisodeIndex
                    b.background = if (active) Ui.rounded(Ui.ACCENT, 8) else Ui.rounded(0x14FFFFFF, 8, Ui.STROKE, 1)
                    b.setTextColor(if (active) Ui.ACCENT_DARK else Ui.TEXT)
                    b.layoutParams = LinearLayout.LayoutParams(Ui.dp(64), Ui.dp(28)).also { it.marginEnd = Ui.dp(6) }
                    b.isFocusable = true
                    b.setOnClickListener {
                        fEpisodeIndex = idx
                        streams = emptyList()
                        render(info!!)
                    }
                    eRow.addView(b)
                }
            } else {
                episodesLayout.visibility = View.GONE
            }
        } else if (movie.isSeries && movie.episodes.isNotEmpty()) {
            episodesLayout.visibility = View.VISIBLE
            for (ep in movie.episodes.take(50)) {
                val b = Ui.makeChip(this, if (ep.season > 0) "S${ep.season}E${ep.number}" else "E${ep.number}", small = true)
                val active = ep == currentEpisode
                b.background = if (active) Ui.rounded(Ui.ACCENT, 8) else Ui.rounded(0x14FFFFFF, 8, Ui.STROKE, 1)
                b.setTextColor(if (active) Ui.ACCENT_DARK else Ui.TEXT)
                b.layoutParams = LinearLayout.LayoutParams(Ui.dp(64), Ui.dp(28)).also { it.marginEnd = Ui.dp(6) }
                b.isFocusable = true
                b.setOnClickListener {
                    currentEpisode = ep
                    streams = emptyList()
                    render(info!!)
                }
                eRow.addView(b)
            }
        } else {
            episodesLayout.visibility = View.GONE
        }
        // T13.3 (Astra §2): кнопка панели серий — только сериал на источнике Зеркала с эпизодами;
        // для фильмов блок скрыт
        seasonsBtn.visibility = if (movie.isSeries && (useMirrors || useKinokong) && (mCollaps?.episodes?.size ?: 0) > 0) View.VISIBLE else View.GONE

        // T13.3: render() перестраивает чипы под панелью и мог сбрасывать фокус —
        // если панель открыта, возвращаем фокус на её серию (полевой баг: фокус уходил на карточку)
        episodePanel?.post { reapplyPanelFocus() }

        progress.visibility = View.GONE
        updatePlayLabel(movie)
    }

    private fun onSourceToggle() {
        val movie = info ?: return
        // T15.2: Kinokong — полный источник; переключения нет (карточка живёт только здесь).
        if (useKinokong) {
            statusView.text = "Kinokong: единственный источник для этой карточки"
            return
        }
        // цикл: Rezka → Filmix → Зеркала → Rezka
        val next = if (!useFilmix && !useMirrors) 1 else if (useFilmix) 2 else 0
        useFilmix = next == 1
        useMirrors = next == 2
        sourceButton.text = when (next) {
            1 -> "Источник: Filmix" // T18: без «(720p)» — гостевой кап теперь 480p (FilmixApi.GUEST_QUALITY_CAP)
            2 -> "Источник: Зеркала (Alloha)"
            else -> "Источник: Rezka"
        }
        sourceButton.background = if (next != 0) Ui.rounded(Ui.ACCENT, 10) else Ui.rounded(0x14FFFFFF, 10, Ui.STROKE, 1)
        sourceButton.setTextColor(if (next != 0) Ui.ACCENT_DARK else Ui.TEXT)
        statusView.setTextColor(Ui.GOLD)
        streams = emptyList()
        when (next) {
            1 -> loadFilmix()
            2 -> loadMirrors()
            else -> render(movie)
        }
    }

    /** T17.3: единственная точка показа результата «СМОТРЕТЬ»: statusView + Toast + лог.
     *  Toast независим от view-иерархии — если statusView по какой-то причине не отрисуется,
     *  сообщение всё равно дойдёт до пользователя. Логи трассируют каждый шаг для отладки. */
    private fun showPlayStatus(msg: String) {
        android.util.Log.i("RezkaTV", "play: showPlayStatus inst=${hashCode()} msg=${msg.take(80)}")
        runOnUiThread {
            playButton.isEnabled = true
            statusView.visibility = View.VISIBLE
            statusView.text = msg
            statusView.requestLayout()
            try {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                android.util.Log.w("RezkaTV", "play: toast failed: ${t.javaClass.simpleName}")
            }
            android.util.Log.i("RezkaTV", "play: status applied inst=${hashCode()} text=${msg.take(60)}")
        }
    }

    /**_diag: fetch произвольного URL сетевым стеком приложения — изучение embed-страниц (лог «UrlDiag»).*/
    private fun runUrlDiag(url: String) {
        Thread {
            val dir = getExternalFilesDir(null)
            try {
                android.util.Log.i("UrlDiag", "=== fetch: ${MirrorsApi.maskUrl(url)} ===")
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126 Safari/537.36")
                c.setRequestProperty("Referer", "https://apicollaps.cc/")
                c.connectTimeout = 15000; c.readTimeout = 20000
                val code = c.responseCode
                val body = (if (code in 200..399) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
                android.util.Log.i("UrlDiag", "HTTP $code len=${body.length}")
                android.util.Log.i("UrlDiag", "headers: " + c.headerFields.entries.joinToString("; ") { (k, v) -> "$k=${v?.joinToString(",")?.take(80)}" })
                dir?.let { java.io.File(it, "url_diag.html").writeText(body) }
                for (m in listOf("fileList", "hlsSource", "m3u8", ".mp4", "playerjs", "sources", "video", "translation", "404", "eval", "atob", "JSON")) {
                    val cnt = Regex(Regex.escape(m)).findAll(body).count()
                    if (cnt > 0) android.util.Log.i("UrlDiag", "marker '$m': ${cnt}x")
                }
                android.util.Log.i("UrlDiag", "head: " + body.take(1200).replace('\n', ' '))
            } catch (e: Exception) {
                android.util.Log.e("UrlDiag", "fetch failed: ${e.javaClass.simpleName}: ${e.message?.take(150)}")
            }
            android.util.Log.i("UrlDiag", "=== done ===")
        }.start()
    }

    /**_diag: полный конвейер зеркал по названию — для автотеста через adb (лог «MirrorsDiag»).*/
    private fun runMirrorsDiag(title: String) {
        Thread {
            val dir = getExternalFilesDir(null)
            try {
                android.util.Log.i("MirrorsDiag", "=== diag start: '$title' ===")
                // 0) полный сырой ответ поиска в файл (logcat обрезает длинные строки)
                try {
                    val rawUrl = "https://api.alloha.tv/?token=" + MirrorsApi.ALLOHA_TOKEN +
                        "&name=" + java.net.URLEncoder.encode(title, "UTF-8")
                    val raw = MirrorsApi.fetchHtml(rawUrl)
                    dir?.let { java.io.File(it, "alloha_search.json").writeText(raw) }
                    android.util.Log.i("MirrorsDiag", "raw search saved: ${raw.length} chars -> ${dir}")
                } catch (e: Exception) { android.util.Log.e("MirrorsDiag", "raw dump failed", e) }
                val found = MirrorsApi.allohaSearch(title)
                android.util.Log.i(
                    "MirrorsDiag",
                    "found: ${found?.let { "name=${it.name} year=${it.year} kp=${it.kpId} imdb=${it.imdbId} " +
                        "q=${it.quality} series=${it.isSeries} dubs=${it.translationNames.size}: ${it.translationNames.take(12)} " +
                        "iframe=${it.iframe?.take(90)}" } ?: "null"}"
                )
                val iframe = found?.iframe
                if (iframe != null) {
                    // 1) HTML iframe с разными Referer + сохранение в файл
                    for (ref in listOf<String?>(null, "https://alloha.to/", "https://alloha.tv/", "https://kinohost.web.app/")) {
                        try {
                            val html = MirrorsApi.fetchHtml(iframe, ref)
                            val tag = ref?.replace(Regex("[^a-z.]"), "") ?: "none"
                            dir?.let { java.io.File(it, "iframe_$tag.html").writeText(html) }
                            android.util.Log.i("MirrorsDiag", "iframe ref=$ref len=${html.length} is404=${html.contains("404 Not Found")}")
                        } catch (e: Exception) {
                            android.util.Log.e("MirrorsDiag", "iframe ref=$ref failed", e)
                        }
                    }
                    // 2) полная структура translation_iframe (озвучки со своими iframe)
                    var dubIframe: String? = null
                    var cookies: String? = null
                    try {
                        val rawUrl = "https://api.alloha.tv/?token=" + MirrorsApi.ALLOHA_TOKEN +
                            "&name=" + java.net.URLEncoder.encode(title, "UTF-8")
                        // сырой fetch с заголовками: ловим Set-Cookie для сессии
                        val rc = java.net.URL(rawUrl).openConnection() as java.net.HttpURLConnection
                        rc.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126 Safari/537.36")
                        val rawBody = rc.inputStream.bufferedReader().readText()
                        cookies = rc.headerFields["Set-Cookie"]?.joinToString("; ")
                        android.util.Log.i("MirrorsDiag", "api set-cookie: ${cookies?.take(200) ?: "(none)"}")
                        val o = org.json.JSONObject(rawBody)
                        val data = o.optJSONObject("data")
                        val ti = data?.optJSONObject("translation_iframe")
                        dir?.let { ti?.let { t -> java.io.File(it, "translation_iframe.json").writeText(t.toString(2)) } }
                        android.util.Log.i("MirrorsDiag", "translation_iframe: ${ti?.length() ?: 0} dubs, saved")
                        // первый даб как кандидат на iframe-тест
                        ti?.keys()?.asSequence()?.firstOrNull()?.let { k ->
                            dubIframe = ti.optJSONObject(k)?.optString("iframe", null)
                            android.util.Log.i("MirrorsDiag", "dub[$k] iframe: ${dubIframe?.take(140)}")
                        }
                    } catch (e: Exception) { android.util.Log.e("MirrorsDiag", "translation_iframe dump failed", e) }
                    // 3) варианты iframe-страницы: с translation, с cookies, path-форма
                    try {
                        val base = iframe.substringBefore("?")
                        val tm = Regex("token_movie=([a-f0-9]+)").find(iframe)?.groupValues?.get(1)
                        val variants = mutableListOf<Pair<String, String?>>()
                        if (dubIframe != null) variants.add("dub" to dubIframe)
                        if (tm != null) {
                            variants.add("path" to "$base/$tm/")
                            variants.add("main+tr87" to "$iframe&translation=87")
                        }
                        for ((tag, u) in variants) {
                            try {
                                val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126 Safari/537.36")
                                c.setRequestProperty("Referer", "https://alloha.to/")
                                if (cookies != null) c.setRequestProperty("Cookie", cookies)
                                val code = c.responseCode
                                val body = (if (code in 200..399) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
                                dir?.let { java.io.File(it, "variant_$tag.html").writeText("HTTP $code\n" + body) }
                                android.util.Log.i("MirrorsDiag", "variant[$tag] HTTP $code len=${body.length} head=${body.take(160).replace('\n', ' ')}")
                            } catch (e: Exception) {
                                android.util.Log.e("MirrorsDiag", "variant[$tag] failed", e)
                            }
                        }
                    } catch (e: Exception) { android.util.Log.e("MirrorsDiag", "variants failed", e) }
                    val ai = MirrorsApi.parseIframe(iframe)
                    android.util.Log.i(
                        "MirrorsDiag",
                        "iframe parsed: ${ai?.let { "film=${it.filmId} user.len=${it.user.length} trans=${it.translations.size}: ${it.translations.take(10)}" } ?: "null"}"
                    )
                    if (ai != null) {
                        val first = ai.translations.firstOrNull()?.first
                        val streams = MirrorsApi.allohaStreams(ai, first)
                        android.util.Log.i(
                            "MirrorsDiag",
                            "streams(trans=$first): ${streams.size} -> ${streams.joinToString { it.quality }}; first=${streams.firstOrNull()?.url?.take(70)}"
                        )
                    }
                }
                // 4) Компонент-проверки build100 (T11.2/T11.3/T11.5): IdResolver round-trip,
                //    checkAllohaIframe, kinoboxPlayers + availability первого зеркала
                try {
                    val t2 = title
                    IdResolver.put(this, t2, found?.year, found?.kpId, found?.imdbId, found?.type ?: ContentType.UNKNOWN)
                    val cached = IdResolver.find(this, t2, null)
                    android.util.Log.i("MirrorsDiag", "IdResolver round-trip: ${cached?.let { "kp=${it.kp} imdb=${it.imdb} type=${it.type}" } ?: "MISS"}")
                    android.util.Log.i("MirrorsDiag", "namesMatch: exact=${IdResolver.namesMatch(t2, t2)} contain=${IdResolver.namesMatch(t2, t2 + " 720p")} other=${IdResolver.namesMatch(t2, "Гарри Поттер")}")
                    if (iframe != null) {
                        val (st, snip) = MirrorsApi.checkAllohaIframe(iframe)
                        android.util.Log.i("MirrorsDiag", "checkAllohaIframe -> $st snip=${snip?.take(80)?.replace('\n', ' ')}")
                    }
                    val kpT = found?.kpId
                    if (kpT != null && kpT > 0) {
                        // Kinobox — отдельно (EOF не должен обрывать остальные проверки); 1 retry для подтверждения
                        repeat(2) { attempt ->
                            try {
                                val players = MirrorsApi.kinoboxPlayers(kpT)
                                android.util.Log.i("MirrorsDiag", "kinoboxPlayers(kp=$kpT, attempt=$attempt): ${players.size} -> ${players.joinToString { it.type }}")
                                players.firstOrNull()?.iframeUrl?.let { u ->
                                    val st2 = MirrorsApi.checkAvailability(u)
                                    android.util.Log.i("MirrorsDiag", "kinobox[0] availability -> $st2")
                                }
                            } catch (e: Exception) {
                                android.util.Log.e("MirrorsDiag", "kinoboxPlayers attempt=$attempt failed: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
                            }
                        }
                        // Collaps — запасной источник (apicollaps.cc)
                        try {
                            val cols = MirrorsApi.collapsList(kpT)
                            android.util.Log.i("MirrorsDiag", "collapsList(kp=$kpT): ${cols.size} -> ${cols.joinToString { it.take(70) }}")
                            cols.firstOrNull()?.let { u ->
                                val st3 = MirrorsApi.checkAvailability(u)
                                android.util.Log.i("MirrorsDiag", "collaps[0] availability -> $st3")
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("MirrorsDiag", "collapsList failed: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
                        }
                    } else android.util.Log.i("MirrorsDiag", "kinoboxPlayers: нет kp — пропуск")
                    // Collaps полная цепочка (НЕ зависит от kp): поиск по названию -> embed -> datavexParse
                    try {
                        var items = MirrorsApi.collapsItems(name = title)
                        if (items.isEmpty()) {
                            val lat = MirrorsApi.translitRuToLat(title)
                            if (lat.isNotBlank() && lat != title) items = MirrorsApi.collapsItems(name = lat)
                        }
                        val best = MirrorsApi.bestCollapsMatch(items, title, null)
                        android.util.Log.i("MirrorsDiag", "collapsItems: ${items.size}, exact=${best?.name} (${best?.originName}) ${best?.year} type=${best?.type} kp=${best?.kpId}")
                        val bestUrl = best?.iframeUrl
                        if (bestUrl != null) {
                            val (st, html) = MirrorsApi.checkAllohaIframe(bestUrl, listOf("makePlayer", "master.m3u8"))
                            android.util.Log.i("MirrorsDiag", "collaps embed -> $st len=${html.length}")
                            if (st == SourceStatus.AVAILABLE) {
                                val cs = MirrorsApi.datavexParse(html)
                                android.util.Log.i("MirrorsDiag", "datavexParse: hls=${cs?.hls?.let { MirrorsApi.maskUrl(it)?.take(90) }} audio=${cs?.audioNames} cc=${cs?.cc?.size}")
                            }
                        } else android.util.Log.i("MirrorsDiag", "collaps: no exact match for '$title' (items=${items.size})")
                    } catch (e: Exception) { android.util.Log.e("MirrorsDiag", "collaps chain failed: ${e.javaClass.simpleName}") }
                } catch (e: Exception) { android.util.Log.e("MirrorsDiag", "component checks failed", e) }
                android.util.Log.i("MirrorsDiag", "=== diag done ===")
            } catch (e: Exception) {
                android.util.Log.e("MirrorsDiag", "diag failed", e)
            }
        }.start()
    }

    private fun loadMirrors() {
        val movie = info ?: return
        if (mirrorsBusy) return
        mirrorsBusy = true
        progress.visibility = View.VISIBLE
        statusView.text = "Зеркала: резолв ID..."
        Thread {
            try {
                // T11.3 (Астра §Q3): цепочка ID — карточка → локальный кэш → поиск Alloha → unresolved.
                var kp = movie.kinopoiskId.takeIf { it > 0 }
                var imdb = movie.imdbId.takeIf { it.isNotBlank() }
                var found: MirrorsApi.AllohaFound? = null
                var unresolved = false
                if (kp == null && imdb.isNullOrBlank()) {
                    IdResolver.find(this, movie.title, null)?.let { (k, i, t) ->
                        if (k > 0 || i.isNotBlank()) {
                            kp = k.takeIf { it > 0 }; imdb = i.takeIf { it.isNotBlank() }
                        }
                    }
                }
                if (kp == null && imdb.isNullOrBlank()) {
                    runOnUiThread { statusView.text = "Зеркала: поиск Alloha по названию..." }
                    found = try { MirrorsApi.allohaSearch(movie.title) } catch (e: Exception) {
                        android.util.Log.w("MirrorsApi", "allohaSearch failed", e); null }
                    if (found == null && movie.title.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                        val ru = FilmixApi.translitToRu(movie.title)
                        if (ru.isNotBlank() && ru != movie.title) {
                            found = try { MirrorsApi.allohaSearch(ru) } catch (e: Exception) { null }
                        }
                    }
                    // T11.0 (Астра §Q3): проверка совпадения названия — не форсим первый результат
                    if (found != null && !IdResolver.namesMatch(movie.title, found.name)) {
                        android.util.Log.i("MirrorsApi", "name mismatch: '${movie.title}' vs '${found.name}' -> unresolved")
                        found = null
                    }
                    if (found != null) {
                        IdResolver.put(this, found.name, found.year, found.kpId, found.imdbId, found.type)
                        kp = found.kpId
                        imdb = found.imdbId
                    } else unresolved = true
                }
                // T11.1 (Астра §Q2): Kinobox = metadata-адаптер (список зеркал), НЕ авто-поток
                val kpNow = kp
                mPlayers = if (kpNow != null && kpNow > 0) {
                    try { MirrorsApi.kinoboxPlayers(kpNow) } catch (e: Exception) {
                        android.util.Log.w("MirrorsApi", "kinobox failed", e); emptyList() }
                } else emptyList()
                // T11.2 (Астра §Q1): iframe Alloha — как пришёл из API; одна проверка доступности;
                // NOT_FOUND => источник отключён, без повторов и перебора хостов
                var iframeUrl: String? = found?.iframe
                if (iframeUrl == null && (kp != null || !imdb.isNullOrBlank())) {
                    iframeUrl = try { MirrorsApi.allohaIndex(kp, imdb) } catch (e: Exception) {
                        android.util.Log.w("MirrorsApi", "allohaIndex(id) failed", e); null }
                }
                var allohaStatus: SourceStatus? = null
                mAlloha = null
                if (iframeUrl != null) {
                    val (st, _) = MirrorsApi.checkAllohaIframe(iframeUrl)
                    allohaStatus = st
                    if (st == SourceStatus.AVAILABLE) {
                        mAlloha = try { MirrorsApi.parseIframe(iframeUrl) } catch (e: Exception) {
                            android.util.Log.w("MirrorsApi", "iframe parse failed", e); null }
                    }
                }
                // T11.1/T11.4 (поле 18.12): Collaps = каталог+источник (Kinobox EOF от стика).
                // Астра §Q3 вариант A: каталог отдаёт kp/imdb/type — TMDb/скрейпинг не нужны.
                var collapsStatus: SourceStatus = SourceStatus.UNSUPPORTED
                mCollaps = null
                var collName: String? = null
                try {
                    var items = MirrorsApi.collapsItems(name = movie.title)
                    if (items.isEmpty() && movie.title.any { it.code in 0x400..0x4FF }) {
                        val lat = MirrorsApi.translitRuToLat(movie.title)
                        if (lat.isNotBlank() && lat != movie.title) items = MirrorsApi.collapsItems(name = lat)
                    }
                    if (items.isEmpty() && kpNow != null && kpNow > 0) items = MirrorsApi.collapsItems(kp = kpNow)
                    val best = MirrorsApi.bestCollapsMatch(items, movie.title, null)
                    android.util.Log.i("MirrorsApi", "collaps: items=${items.size}, exact=${best?.name} (${best?.originName})")
                    if (best?.iframeUrl != null) {
                        IdResolver.put(this, best.name, best.year, best.kpId, best.imdbId,
                            if (best.type == "serial" || best.type == "tv" || best.type == "series") ContentType.SERIES else ContentType.MOVIE)
                        val (st, html) = MirrorsApi.checkAllohaIframe(best.iframeUrl!!, listOf("makePlayer", "master.m3u8"))
                        collapsStatus = st
                        if (st == SourceStatus.AVAILABLE) {
                            mCollaps = MirrorsApi.datavexParse(html)
            mCollapsAt = if (mCollaps != null) System.currentTimeMillis() else 0L
                            collName = best.name
                            if (mCollaps == null) collapsStatus = SourceStatus.UNSUPPORTED
                        }
                    } else collapsStatus = SourceStatus.NOT_FOUND
                } catch (e: Exception) {
                    collapsStatus = SourceStatus.NETWORK_ERROR
                    android.util.Log.w("MirrorsApi", "collaps chain failed: ${e.javaClass.simpleName}")
                }
                mTransId = null
                mStreams = emptyList()
                val resolvedInfo = when {
                    found != null -> "«${found.name}» ${found.year ?: ""} (kp=${found.kpId ?: 0})"
                    kp != null || !imdb.isNullOrBlank() -> "kp=${kp ?: 0}"
                    else -> "не резолвится"
                }
                val srcInfo = when (allohaStatus) {
                    SourceStatus.AVAILABLE -> "Alloha AVAILABLE" + (mAlloha?.let { " — ${it.translations.size} озвучек" } ?: "")
                    SourceStatus.NOT_FOUND -> "Alloha NOT_FOUND (отключён)"
                    SourceStatus.NETWORK_ERROR -> "Alloha NETWORK_ERROR"
                    null -> "Alloha: нет iframe"
                    else -> "Alloha $allohaStatus"
                }
                val kbInfo = if (mPlayers.isNotEmpty()) "Kinobox: ${mPlayers.size} ист. [${mPlayers.joinToString { it.type }}]" else "Kinobox: пусто"
                val colInfo = when {
                    mCollaps != null -> "Collaps AVAILABLE — ${mCollaps!!.audioNames.size} озвучек"
                    collapsStatus == SourceStatus.NOT_FOUND -> "Collaps: не найден"
                    else -> "Collaps $collapsStatus"
                }
                val finalText = if (unresolved && mCollaps == null) "Зеркала: не удалось однозначно определить фильм" else
                    "Зеркала: ${collName ?: resolvedInfo} · $srcInfo · $colInfo · $kbInfo"
                android.util.Log.i("MirrorsApi", "loadMirrors result: $finalText")
                runOnUiThread {
                    mirrorsBusy = false
                    progress.visibility = View.GONE
                    statusView.text = finalText
                    render(movie)
                }
            } catch (e: Exception) {
                android.util.Log.e("MirrorsApi", "loadMirrors failed", e)
                runOnUiThread {
                    mirrorsBusy = false
                    progress.visibility = View.GONE
                    statusView.text = "Зеркала: ошибка ${e.javaClass.simpleName}"
                    render(movie)
                }
            }
        }.start()
    }

    private fun loadFilmix() {
        val movie = info ?: return
        if (filmixBusy) return
        filmixBusy = true
        progress.visibility = View.VISIBLE
        statusView.text = "Filmix: поиск «${movie.title}»..."
        Thread {
            if (isFinishing || isDestroyed) return@Thread
            try {
                var results = FilmixApi.search(movie.title)
                android.util.Log.i("FilmixApi", "search '${movie.title}': ${results.size} results")
                // T21/R2: тай-брейк точных совпадений по типу карточки Rezka («Кухня»: сериал vs фильм)
                var best = FilmixApi.bestMatch(movie.title, results, preferSeries = movie.isSeries)
                // Filmix ищет только кириллицей — пробуем реверс-транслит Rezka-заголовка
                if (best == null && movie.title.any { it in 'a'..'z' || it in 'A'..'Z' }) {
                    val ru = FilmixApi.translitToRu(movie.title)
                    if (ru.isNotBlank() && ru != movie.title) {
                        results = FilmixApi.search(ru)
                        android.util.Log.i("FilmixApi", "search ru '$ru': ${results.size} results")
                        best = FilmixApi.bestMatch(ru, results, preferSeries = movie.isSeries)
                    }
                }
                if (best == null) {
                    runOnUiThread {
                        filmixBusy = false
                        progress.visibility = View.GONE
                        statusView.text = "Filmix: не найдено. Вернитесь на Rezka."
                        render(movie)
                    }
                    return@Thread
                }
                fFilmixId = best.id
                fIsSeries = best.section == 7
                if (fIsSeries) {
                    val names = FilmixApi.fetchSeriesTranslations(best.id)
                    fTranslations = names.map { FilmixApi.MovieTranslation(it, emptyList()) }
                    fTransIndex = names.indexOfFirst { it.contains("Кубик") || it.contains("Dublyazh") || it.contains("Дубляж") }.takeIf { it >= 0 } ?: 0
                    fSeries = if (names.isNotEmpty()) FilmixApi.fetchSeriesEpisodes(best.id, names[fTransIndex]) else emptyList()
                } else {
                    fTranslations = FilmixApi.fetchMovie(best.id)
                    fTransIndex = 0
                }
                if (isFinishing || isDestroyed) return@Thread
                runOnUiThread {
                    filmixBusy = false
                    if (fTranslations.isEmpty()) {
                        progress.visibility = View.GONE
                        statusView.text = "Filmix: найдено «${best.title}» (${best.year}), но потоков нет."
                        render(movie)
                    } else {
                        statusView.text = "Filmix: «${best.title}» (${best.year}) — источник готов"
                        render(movie)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("FilmixApi", "loadFilmix failed", e)
                runOnUiThread {
                    filmixBusy = false
                    progress.visibility = View.GONE
                    statusView.text = "Filmix: ошибка ${e.javaClass.simpleName}"
                    render(movie)
                }
            }
        }.start()
    }

    /** Прямой режим: Filmix-карточка из каталога, postId уже известен. */
    private fun loadFilmixById(id: Int) {
        if (filmixBusy) return
        filmixBusy = true
        progress.visibility = View.VISIBLE
        statusView.text = "Filmix: загрузка #$id..."
        Thread {
            if (isFinishing || isDestroyed) return@Thread
            try {
                fFilmixId = id
                fIsSeries = false
                val tr = try { FilmixApi.fetchMovie(id) } catch (e: Exception) {
                    android.util.Log.w("FilmixApi", "fetchMovie($id) failed: ${e.javaClass.simpleName}")
                    emptyList()
                }
                if (tr.isNotEmpty()) {
                    fTranslations = tr
                    fTransIndex = 0
                } else {
                    val names = FilmixApi.fetchSeriesTranslations(id)
                    if (names.isNotEmpty()) {
                        fIsSeries = true
                        fTranslations = names.map { FilmixApi.MovieTranslation(it, emptyList()) }
                        fTransIndex = names.indexOfFirst { it.contains("Кубик") || it.contains("Дубляж") }.takeIf { it >= 0 } ?: 0
                        fSeries = FilmixApi.fetchSeriesEpisodes(id, fTranslations[fTransIndex].name)
                    }
                }
                val movie = info
                if (movie == null) { filmixBusy = false; return@Thread }
                info = movie.copy(isSeries = fIsSeries)
                runOnUiThread {
                    filmixBusy = false
                    if (fTranslations.isEmpty()) {
                        progress.visibility = View.GONE
                        statusView.text = "Filmix: потоков нет для #$id"
                        render(info!!)
                    } else {
                        statusView.text = "Filmix: источник готов (#$id)"
                        render(info!!)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("FilmixApi", "loadFilmixById($id) failed", e)
                runOnUiThread {
                    filmixBusy = false
                    progress.visibility = View.GONE
                    statusView.text = "Filmix: ошибка ${e.javaClass.simpleName}"
                    info?.let { render(it) }
                }
            }
        }.start()
    }

    private fun loadFilmixSeries() {
        if (filmixBusy || fTranslations.isEmpty() || fTransIndex >= fTranslations.size) return
        filmixBusy = true
        progress.visibility = View.VISIBLE
        val name = fTranslations[fTransIndex].name
        Thread {
            try {
                val eps = FilmixApi.fetchSeriesEpisodes(fFilmixId, name)
                runOnUiThread {
                    filmixBusy = false
                    fSeries = eps
                    progress.visibility = View.GONE
                    statusView.text = "Filmix: $name — ${eps.size} серий"
                    info?.let { render(it) }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    filmixBusy = false
                    progress.visibility = View.GONE
                    info?.let { render(it) }
                }
            }
        }.start()
    }

    /** T12c: повторный запрос цепочки Collaps -> свежий master.m3u8 (короткий TTL токена). */
    private fun refreshCollapsLinks(): Boolean {
        val title = info?.title ?: return false
        try {
            var items = MirrorsApi.collapsItems(name = title)
            if (items.isEmpty()) {
                val lat = MirrorsApi.translitRuToLat(title)
                if (lat.isNotBlank() && lat != title) items = MirrorsApi.collapsItems(name = lat)
            }
            if (items.isEmpty()) { android.util.Log.w("MirrorsApi", "collaps refresh: items empty"); return false }
            val best = MirrorsApi.bestCollapsMatch(items, title, null) ?: return false
            val embedUrl = best.iframeUrl ?: return false
            val (st, html) = MirrorsApi.checkAllohaIframe(embedUrl, listOf("makePlayer", "master.m3u8"))
            if (html == null) { android.util.Log.w("MirrorsApi", "collaps refresh: embed html null, st=$st"); return false }
            val cs = MirrorsApi.datavexParse(html) ?: return false
            mCollaps = cs
            mCollapsAt = System.currentTimeMillis()
            android.util.Log.i("MirrorsApi", "collaps refresh: свежая ссылка, audio=${cs.audioNames.size}")
            return true
        } catch (e: Exception) {
            android.util.Log.w("MirrorsApi", "collaps refresh failed: ${e.javaClass.simpleName}: ${e.message?.take(100)}")
            return false
        }
    }

    // ============ T13.3 (Astra §2): панель «Сезоны и серии» ============
    // Слева сезоны, справа серии выбранного сезона. D-pad влево/вправо — колонки,
    // вверх/вниз — внутри колонки (крайние позиции не выбрасывают фокус за панель),
    // запуск только по OK. После плеера — восстановление сезона/фокуса (onResume).
    private fun showEpisodePanel() {
        val movie = info ?: return
        val col = mCollaps ?: return
        // T15.2: указатель последней серии — в пространстве имён текущего источника
        val ptrSrc = if (useKinokong) "kinokong" else "collaps"
        val eps = col.episodes
        if (eps.isEmpty()) return
        val seasons = eps.map { it.season }.distinct().sorted()
        var selSeason = panelSeason?.takeIf { it in seasons }
            ?: eps.firstOrNull { it.season == col.playedSeason && it.episode == col.playedEpisode }?.season
            ?: seasons.first()
        panelSeason = selSeason

        val panel = FrameLayout(this).apply {
            setBackgroundColor(0xF2000000.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
        }
        // ScrollView с фокус-ловушкой по вертикали: край списка не переводит фокус
        // на Views под панелью; влево/вправо (внутри панели) — работает штатно
        fun makeEdgeScroll(lp: LinearLayout.LayoutParams): ScrollView = object : ScrollView(this) {
            override fun focusSearch(dir: Int): View? {
                val next = super.focusSearch(dir)
                if (next == null || next === this) return next
                var v: View? = next
                if (dir == View.FOCUS_DOWN || dir == View.FOCUS_UP) {
                    // вверх/вниз — только внутри своей колонки. Колонка серий выше колонки
                    // сезонов: без этого ловушки фокус «перепрыгивал» на серию той же высоты
                    // (полевой баг: OK с низа «Сезон 5» открывал Serial 7 вместо серии колонки сезонов)
                    while (v != null) { if (v === this) break; v = v.parent as? View }
                    return if (v != null) next else null
                }
                // влево/вправо — переключение колонок: цель должна быть внутри панели
                while (v != null) { if (v === panel) break; v = v.parent as? View }
                return if (v != null) next else null
            }
        }.apply { layoutParams = lp }

        val vertical = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(36), Ui.dp(20), Ui.dp(36), Ui.dp(20))
        }
        vertical.addView(TextView(this).apply {
            text = "${movie.title} — Сезоны и серии"
            setTextColor(Ui.TEXT); textSize = 15f; setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, Ui.dp(12))
        })
        val cols = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val seasonsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val seasonButtons = mutableListOf<Button>()
        val epsHeader = TextView(this).apply {
            setTextColor(0xFF72798A.toInt()); textSize = 10f; setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, Ui.dp(8))
        }
        val epsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun buildEpisodes() {
            epsHeader.text = "СЕЗОН $selSeason — СЕРИИ"
            epsBox.removeAllViews()
            val list = eps.filter { it.season == selSeason }.sortedBy { it.episode.toIntOrNull() ?: 0 }
            val ptr = lastEpisode(ptrSrc, movie)
            for (ep in list) {
                val marks = StringBuilder()
                if (ep.blocked) marks.append(" · заблокировано") else if (ep.hls == null) marks.append(" · нет потока")
                // duration источника — в секундах (сверено: S5E1 fixture 2578s = замеренные 2578.6s)
                (ep.duration ?: 0).takeIf { it > 0 }?.let { marks.append(" · ${it / 60} мин") }
                val isPtr = ptr != null && ptr.first == ep.season && ptr.second == ep.episode
                val b = Button(this).apply {
                    text = "Серия ${ep.episode}$marks"
                    textSize = 11.5f; isAllCaps = false; isFocusable = true
                    tag = ep.episode
                    background = if (isPtr) Ui.rounded(Ui.ACCENT, 8) else Ui.rounded(0x14FFFFFF, 8, Ui.STROKE, 1)
                    setTextColor(if (isPtr) Ui.ACCENT_DARK else Ui.TEXT)
                    layoutParams = LinearLayout.LayoutParams(Ui.dp(290), Ui.dp(36)).also { it.bottomMargin = Ui.dp(5) }
                    setOnClickListener {
                        explicitEpisode = ep.season to ep.episode
                        closeEpisodePanel()
                        // ВАЖНО: после closeEpisodePanel — она сбрасывает panelWasOpen в false,
                        // иначе onResume не восстановит панель после плеера (полевой баг T13.3)
                        panelWasOpen = true
                        onPlayClick()
                    }
                    // T13.3 (полевой прогон): focusSearch-ловушка на ScrollView НЕ вызывалась в цепочке
                    // поиска -> UP/DOWN перепрыгивали между колонками и фокус убегал на карточку.
                    // Детерминированный перенос по индексам колонки (Astra §2: край stay в колонке).
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                        val i = epsBox.indexOfChild(this)
                        when (keyCode) {
                            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> seasonButtons.getOrNull(seasons.indexOf(selSeason))?.requestFocus()
                            android.view.KeyEvent.KEYCODE_DPAD_UP -> if (i > 0) epsBox.getChildAt(i - 1)?.requestFocus()
                            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (i < epsBox.childCount - 1) epsBox.getChildAt(i + 1)?.requestFocus()
                            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {} // stay в колонке серий
                            else -> return@setOnKeyListener false
                        }
                        true
                    }
                }
                epsBox.addView(b)
            }
        }
        fun buildSeasons() {
            seasonsBox.removeAllViews()
            seasonButtons.clear()
            for (s in seasons) {
                val count = eps.count { it.season == s }
                val active = s == selSeason
                val b = Button(this).apply {
                    text = "Сезон $s · $count сер."
                    textSize = 12f; isAllCaps = false; isFocusable = true
                    background = if (active) Ui.rounded(Ui.ACCENT, 10) else Ui.rounded(0x14FFFFFF, 10, Ui.STROKE, 1)
                    setTextColor(if (active) Ui.ACCENT_DARK else Ui.TEXT)
                    layoutParams = LinearLayout.LayoutParams(Ui.dp(180), Ui.dp(38)).also { it.bottomMargin = Ui.dp(6) }
                    setOnClickListener {
                        if (selSeason != s) { selSeason = s; panelSeason = s; buildEpisodes() }
                    }
                    // T13.3: детерминированный перенос фокуса по колонке сезонов (см. выше)
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                        val i = seasonsBox.indexOfChild(this)
                        when (keyCode) {
                            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> epsBox.getChildAt(0)?.requestFocus()
                            android.view.KeyEvent.KEYCODE_DPAD_UP -> if (i > 0) seasonsBox.getChildAt(i - 1)?.requestFocus()
                            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (i < seasonsBox.childCount - 1) seasonsBox.getChildAt(i + 1)?.requestFocus()
                            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {} // stay в колонке сезонов
                            else -> return@setOnKeyListener false
                        }
                        true
                    }
                }
                seasonButtons.add(b)
                seasonsBox.addView(b)
            }
        }
        buildSeasons()
        buildEpisodes()

        val seasonsScroll = makeEdgeScroll(LinearLayout.LayoutParams(Ui.dp(190), Ui.dp(330)))
        seasonsScroll.addView(seasonsBox)
        cols.addView(seasonsScroll)
        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rightCol.addView(epsHeader)
        val epsScroll = makeEdgeScroll(LinearLayout.LayoutParams(Ui.dp(300), Ui.dp(310)).also { it.marginStart = Ui.dp(18) })
        epsScroll.addView(epsBox)
        rightCol.addView(epsScroll)
        cols.addView(rightCol)
        vertical.addView(cols)
        vertical.addView(TextView(this).apply {
            text = "OK — смотреть серию  ·  ◄► — колонки  ·  BACK — закрыть"
            setTextColor(Ui.MUTED); textSize = 10.5f
            setPadding(0, Ui.dp(12), 0, 0)
        })
        val clp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        clp.gravity = android.view.Gravity.CENTER
        panel.addView(vertical, clp)
        panel.setOnKeyListener { _, keyCode, event ->
            if (event.action == android.view.KeyEvent.ACTION_DOWN && keyCode == android.view.KeyEvent.KEYCODE_BACK) { closeEpisodePanel(); true } else false
        }
        episodePanel = panel
        panelEpBox = epsBox
        addContentView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // фокус: серия, выбранная/последняя просмотренная (Astra §2: восстановление фокуса)
        val focusTarget = explicitEpisode?.second ?: lastEpisode(ptrSrc, movie)?.second
        pendingPanelFocus = focusTarget
        panel.post { reapplyPanelFocus() }
    }

    private fun closeEpisodePanel() {
        episodePanel?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        episodePanel = null
        panelEpBox = null
        pendingPanelFocus = null
        panelWasOpen = false
    }

    private fun startCollapsPlayer(movie: MovieInfo, src: String = "collaps") {
        val col = mCollaps ?: return
        val label = if (src == "kinokong") "Kinokong" else "Зеркала"
        // Astra UPDATE#10 §1: порядок выбора серии: явно выбранная в UI (T13.3)
        // -> последняя открытая -> валидный current -> первая доступная. Серия без hls
        // не подменяется соседней молча (статус на экране).
        val ptr = if (movie.isSeries) lastEpisode(src, movie) else null
        val selEp = explicitEpisode?.let { p -> col.episodes.firstOrNull { it.season == p.first && it.episode == p.second } }
        val ep = if (selEp != null) {
            if (selEp.hls == null) {
                android.util.Log.w("DetailActivity", "collaps: явно выбранная серия S${selEp.season}E${selEp.episode} без hls — не подменяем молча")
                statusView.text = "$label: серия S${selEp.season}E${selEp.episode} — нет потока (blocked или только DASH)"
                return
            }
            selEp
        } else col.episodes.firstOrNull { ptr != null && it.season == ptr.first && it.episode == ptr.second && it.hls != null }
            ?: col.episodes.firstOrNull { it.season == col.playedSeason && it.episode == col.playedEpisode && it.hls != null }
            ?: col.episodes.firstOrNull { it.hls != null }
        val hls = if (movie.isSeries && col.episodes.isNotEmpty()) ep?.hls else col.hls
        if (hls == null) {
            android.util.Log.w("DetailActivity", "collaps: нет серии с hls (blocked/premium?)")
            statusView.text = "$label: нет воспроизводимой серии"
            return
        }
        val key = playbackKey(movie, src, ep?.season ?: col.playedSeason, ep?.episode ?: col.playedEpisode)
        if (movie.isSeries && ep != null) saveLastEpisode(src, movie, ep.season, ep.episode)
        android.util.Log.i("DetailActivity", "play: $src key=$key")
        val payload = StreamQuality("HLS (${(ep?.audioNames ?: col.audioNames).size} озвучек)", hls).let { "${it.quality}|${it.url}" }
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra("streams", payload)
            putExtra("title", "${movie.title} " + if (src == "kinokong") "[Kinokong]" else "[Collaps]")
            putExtra("movieKey", key)
            putExtra("startAt", if (key.isEmpty()) 0L else PlayerActivity.getPosition(this@DetailActivity, key))
        })
    }

    // ---------- T15.2: Kinokong — загрузка карточки и воспроизведение ----------

    /**
     * Карточка из JSON API + Collaps-embed → mCollaps (та же структура makePlayer/playlist,
     * что у datavex — PlaylistParser/datavexParse переиспользуются как есть). Для сериалов
     * embed отдаёт seasons/episodes с hls — работает панель «Сезоны и серии» (T13.3).
     */
    private fun loadKinokong(uuid: String) {
        kUuid = uuid
        useKinokong = true
        val fPoster = intent.getStringExtra("f_poster").orEmpty()
        val fTitle = intent.getStringExtra("f_title").orEmpty()
        // Стаб-карточка из extras каталога — экран не пустеет, пока ждём API
        val stub = MovieInfo(
            id = kotlin.math.abs(uuid.hashCode().toLong()),
            title = fTitle.ifBlank { "Загрузка…" },
            poster = KinokongApi.posterRewrite(fPoster),
            description = "", isSeries = false, defaultTranslatorId = 0,
            translators = emptyList(), episodes = emptyList()
        )
        info = stub
        runOnUiThread {
            titleView.text = stub.title
            sourceButton.text = "Источник: Kinokong"
            sourceButton.background = Ui.rounded(Ui.ACCENT, 10)
            sourceButton.setTextColor(Ui.ACCENT_DARK)
        }
        Thread {
            if (isFinishing || isDestroyed) return@Thread
            val api = KinokongApi.fetchMovie(uuid)
            if (api == null) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    statusView.text = "Kinokong: карточка не получена (сеть/API)"
                }
                return@Thread
            }
            // T15.1: из players[] живой только Collaps — остальные (alloha/HDVB/lumex) мертвы
            // глобально и не пробуются (экономия тайм-аутов). Трейлеры исключены.
            val player = KinokongApi.pickCollapsPlayer(api)
            var cs: MirrorsApi.CollapsStreams? = null
            var playerErr: String? = null
            when {
                api.blocked -> playerErr = "playbackBlocked=true (блокировка на стороне источника)"
                player == null -> playerErr = "в players[] нет рабочего плеера (жив только Collaps, T15.1)"
                else -> {
                    val html = KinokongApi.fetchEmbedHtml(player.url)
                    if (html != null) cs = MirrorsApi.datavexParse(html)
                    if (cs == null) playerErr = "embed не отдал поток (blocked/структура плеера изменилась)"
                }
            }
            if (isFinishing) return@Thread
            val movie = MovieInfo(
                id = kotlin.math.abs(uuid.hashCode().toLong()),
                title = api.title,
                poster = api.poster.ifBlank { KinokongApi.posterRewrite(fPoster) },
                description = listOfNotNull(
                    api.genres.takeIf { it.isNotEmpty() }?.joinToString(", ") { "Жанр: $it" },
                    api.description.takeIf { it.isNotBlank() }
                ).joinToString("\n\n"),
                isSeries = (cs?.episodes?.size ?: 0) > 0,
                defaultTranslatorId = 0,
                translators = emptyList(), episodes = emptyList()
            )
            info = movie
            mCollaps = cs
            mCollapsAt = if (cs != null) System.currentTimeMillis() else 0L
            android.util.Log.i(
                "KinokongApi",
                "kinokong card: uuid=$uuid title=${api.title} series=${movie.isSeries} " +
                    "players=${api.players.size} collaps=${player?.url != null} streams=${cs != null} " +
                    "audio=${cs?.audioNames?.size ?: 0} episodes=${cs?.episodes?.size ?: 0}"
            )
            runOnUiThread {
                render(movie)
                statusView.setTextColor(Ui.GOLD)
                statusView.text = when {
                    cs == null -> "Kinokong: поток не найден — $playerErr"
                    movie.isSeries -> "Kinokong: ${cs!!.episodes.size} эп., ${cs!!.audioNames.size} озвучек — «СМОТРЕТЬ» / «Сезоны и серии»"
                    else -> "Kinokong: поток готов (${cs!!.audioNames.size} озвучек) — «СМОТРЕТЬ»"
                }
                if (cs == null) statusView.setTextColor(0xFFEF4444.toInt())
            }
        }.start()
    }

    /** T15.2: свежий Collaps-embed (подписанные interkh-ссылки живут ~10 сут, но переспрашиваем). */
    private fun refreshKinokongLinks(): Boolean {
        if (kUuid.isBlank()) return false
        val api = KinokongApi.fetchMovie(kUuid) ?: return false
        val player = KinokongApi.pickCollapsPlayer(api) ?: return false
        val html = KinokongApi.fetchEmbedHtml(player.url) ?: return false
        val cs = MirrorsApi.datavexParse(html) ?: return false
        mCollaps = cs
        mCollapsAt = System.currentTimeMillis()
        android.util.Log.i("KinokongApi", "kinokong refresh: свежая ссылка, audio=${cs.audioNames.size} episodes=${cs.episodes.size}")
        return true
    }

    /** T15.2: просмотр Kinokong = Collaps embed → master.m3u8 (interkh) → ExoPlayer, как Rezka. */
    private fun onPlayKinokong(movie: MovieInfo) {
        val col = mCollaps
        // T12c-аналог: подпись свежая ~10 сут — обновляем только если ссылки нет или ей >6ч
        val fresh = col != null && System.currentTimeMillis() - mCollapsAt <= 6 * 3600_000L
        if (fresh) {
            startCollapsPlayer(movie, "kinokong")
            return
        }
        statusView.text = if (col != null) "Kinokong: обновление ссылки..." else "Kinokong: поиск потока..."
        playButton.isEnabled = false
        Thread {
            val ok = refreshKinokongLinks()
            runOnUiThread {
                playButton.isEnabled = true
                if (ok || mCollaps != null) startCollapsPlayer(movie, "kinokong")
                else statusView.text = "Kinokong: поток не найден — попробуйте позже"
            }
        }.start()
    }

    private fun onPlayClick() {
        val movie = info ?: return
        if (useKinokong) {
            onPlayKinokong(movie)
            return
        }
        if (useMirrors) {
            val iframe = mAlloha
            if (iframe == null) {
                val col = mCollaps
                if (col == null || col.hls == null) { statusView.text = "Зеркала не загружены — переключитесь на источник «Зеркала» и подождите"; return }
                // T12c: свежая ссылка перед плеем — fckz2-токены datavex живут секунды,
                // кэш older 25s => 410 Gone от CDN. Переспрашиваем embed синхронно-фоново.
                if (System.currentTimeMillis() - mCollapsAt > 25_000) {
                    statusView.text = "Зеркала: обновление ссылки..."
                    playButton.isEnabled = false
                    Thread {
                        val ok = refreshCollapsLinks()
                        runOnUiThread {
                            playButton.isEnabled = true
                            if (ok) startCollapsPlayer(movie) else statusView.text = "Зеркала: не удалось обновить ссылку — попробуйте ещё раз"
                        }
                    }.start()
                    return
                }
                startCollapsPlayer(movie)
                return
            }
            if (mStreams.isEmpty()) {
                statusView.text = "Зеркала: запрос потоков..."
                playButton.isEnabled = false
                Thread {
                    try {
                        val list = MirrorsApi.allohaStreams(iframe, mTransId)
                        mStreams = list
                        runOnUiThread {
                            playButton.isEnabled = true
                            statusView.text = if (list.isEmpty()) "Зеркала: потоков нет" else "Качества: " + list.joinToString(", ") { it.quality }
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("MirrorsApi", "allohaStreams failed", e)
                        runOnUiThread { playButton.isEnabled = true; statusView.text = "Зеркала: ошибка ${e.javaClass.simpleName}" }
                    }
                }.start()
                return
            }
            val payload = mStreams.joinToString("\n") { "${it.quality}|${it.url}" }
            // Astra UPDATE#10 §3: для сериала ключ по серии (episode-изолированный)
            val key = playbackKey(movie, "rezka", currentEpisode?.season, currentEpisode?.number?.toString())
            startActivity(Intent(this, PlayerActivity::class.java).apply {
                putExtra("streams", payload)
                putExtra("title", "${movie.title} [Зеркала]")
                putExtra("movieKey", key)
                putExtra("startAt", if (key.isEmpty()) 0L else PlayerActivity.getPosition(this@DetailActivity, key))
            })
            return
        }
        if (useFilmix) {
            val list = if (fIsSeries) {
                fSeries.getOrNull(fEpisodeIndex)?.qualities ?: emptyList()
            } else {
                fTranslations.getOrNull(fTransIndex)?.qualities ?: emptyList()
            }
            if (list.isEmpty()) {
                statusView.text = "Filmix: потоков нет. Переключитесь на Rezka."
                return
            }
            // T18: FilmixApi теперь сам режет качества под guest-кап (<=480p; 720p+ = короткие
            // превью), поэтому 720p в списке уже не бывает — prefer остаточный, плеер берёт лучшее из payload.
            val prefer = if (list.any { it.quality == "720p" }) "720p" else ""
            val payload = list.joinToString("\n") { "${it.quality}|${it.url}" }
            // Astra UPDATE#10 §3: серия из выбранного индекса Filmix
            val fEp = if (fIsSeries) fSeries.getOrNull(fEpisodeIndex) else null
            val key = playbackKey(movie, "filmix", fEp?.season, fEp?.number?.toString())
            if (fEp != null) saveLastEpisode("filmix", movie, fEp.season, fEp.number.toString())
            startActivity(Intent(this, PlayerActivity::class.java).apply {
                putExtra("streams", payload)
                putExtra("title", "${movie.title} [Filmix]")
                putExtra("prefer", prefer)
                putExtra("movieKey", key)
                putExtra("startAt", if (key.isEmpty()) 0L else PlayerActivity.getPosition(this@DetailActivity, key))
            })
            return
        }
        if (streams.isEmpty()) {
            android.util.Log.i("RezkaTV", "play: click inst=${hashCode()} streams empty -> loading")
            statusView.text = "Загрузка потоков..."
            playButton.isEnabled = false
            Thread {
                try {
                    val ep = currentEpisode
                    // T9 (Astra §1.5): сначала выбранный перевод, потом остальные; отвергнутые
                    // сервером пропускаем; пробы ограничены (текущий + 3 других). Финал — понятный статус,
                    // а не бесконечные повторы.
                    val cand = mutableListOf<Int>()
                    if (currentTranslatorId > 0) cand.add(currentTranslatorId)
                    for (t in movie.translators.map { it.id }) if (t !in cand && !RezkaApi.isBadTid(movie.id, t)) cand.add(t)
                    for (t in RezkaApi.cachedTids(movie.id)) if (t !in cand && !RezkaApi.isBadTid(movie.id, t)) cand.add(t)
                    var list: List<StreamQuality> = emptyList()
                    var filtered = StubCheck.FilterResult(emptyList(), 0, 0, StubCheck.StreamStatus.EMPTY_STREAM, false, "")
                    for (t in cand.take(if (freshOnlyTid) 1 else 4)) {
                        try {
                            val l = RezkaApi.fetchStreams(movie, t, ep?.season ?: 0, ep?.number ?: 0)
                            if (l.isEmpty()) continue
                            // T4.1 анти-заглушка: классификация (премиум-флаг + длительность + одинаковые URL).
                            val f = StubCheck.filter(l, RezkaApi.lastAjaxPremium)
                            if (f.kept.isNotEmpty()) {
                                list = l; filtered = f
                                currentTranslatorId = t
                                break
                            }
                            // из отказов держим самый информативный статус (не пустой)
                            if (f.status != StubCheck.StreamStatus.EMPTY_STREAM && filtered.status == StubCheck.StreamStatus.EMPTY_STREAM) filtered = f
                        } catch (e: Exception) {
                            android.util.Log.w("RezkaTV", "play: tid=$t fetch failed: ${e.javaClass.simpleName}")
                        }
                    }
                    // Astra UPDATE #6.3: если единственный свежий запрос для выбранного tid явно
                    // отвергнут сервером (badTids) — один доп. проход по остальным переводам;
                    // при любой другой ошибке — без повторов.
                    if (freshOnlyTid && cand.isNotEmpty() && cand[0] == currentTranslatorId && list.isEmpty()
                        && RezkaApi.isBadTid(movie.id, cand[0])) {
                        android.util.Log.i("RezkaTV", "play: fresh request tid=${cand[0]} explicitly rejected -> one more pass")
                        for (t in movie.translators.map { it.id } + RezkaApi.cachedTids(movie.id)) {
                            if (t == cand[0] || RezkaApi.isBadTid(movie.id, t)) continue
                            try {
                                val l2 = RezkaApi.fetchStreams(movie, t, ep?.season ?: 0, ep?.number ?: 0)
                                if (l2.isEmpty()) continue
                                val f2 = StubCheck.filter(l2, RezkaApi.lastAjaxPremium)
                                if (f2.kept.isNotEmpty()) { list = l2; filtered = f2; currentTranslatorId = t; break }
                                if (f2.status != StubCheck.StreamStatus.EMPTY_STREAM && filtered.status == StubCheck.StreamStatus.EMPTY_STREAM) filtered = f2
                            } catch (e: Exception) {
                                android.util.Log.w("RezkaTV", "play2: tid=$t fetch failed: ${e.javaClass.simpleName}")
                            }
                        }
                    }
                    freshOnlyTid = false
                    streams = filtered.kept
                    // T17.3: сообщение через единую точку показа (statusView + Toast + лог).
                    val msg = PlayStatusMessage.forBlockedOutcome(
                        keptCount = streams.size,
                        rawCount = list.size,
                        stubbed = filtered.stubbed,
                        status = filtered.status,
                        qualities = streams.map { it.quality },
                    )
                    android.util.Log.i(
                        "RezkaTV",
                        "play: thread done inst=${hashCode()} kept=${streams.size} raw=${list.size} " +
                            "stubbed=${filtered.stubbed} status=${filtered.status}"
                    )
                    showPlayStatus(msg)
                } catch (e: Exception) {
                    android.util.Log.w("RezkaTV", "play: thread error inst=${hashCode()}: ${e.javaClass.simpleName}: ${e.message}")
                    showPlayStatus("Ошибка: ${e.message}")
                }
            }.start()
            return
        }
        val payload = streams.joinToString("\n") { "${it.quality}|${it.url}" }
        // Astra UPDATE#10 §3: Rezka-путь — ключ по текущей серии
        val key = playbackKey(movie, "rezka", currentEpisode?.season, currentEpisode?.number?.toString())
        if (movie.isSeries && currentEpisode != null)
            saveLastEpisode("rezka", movie, currentEpisode!!.season, currentEpisode!!.number.toString())
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra("streams", payload)
            putExtra("title", movie.title)
            putExtra("movieKey", key)
            putExtra("startAt", if (key.isEmpty()) 0L else PlayerActivity.getPosition(this@DetailActivity, key))
        })
    }

    private fun progressKey(movie: MovieInfo) = "m:${movie.id}"

    // Astra UPDATE#10 §3: прогресс сериала — по серии: стабильный ID каталога + пространство
    // имён источника + сезон/серия. Качество/озвучка в ключ НЕ входят (переключение дорожки
    // не сбрасывает позицию). Старый ключ m:{id} для сериалов не мигрируется автоматически.
    private fun seriesKey(source: String, movie: MovieInfo, season: Int, episode: String) =
        "v2:series:$source:${movie.id}:s:$season:e:$episode"

    private fun lastEpisode(source: String, movie: MovieInfo): Pair<Int, String>? {
        val v = getSharedPreferences("progress", Context.MODE_PRIVATE)
            .getString("v2:series:$source:${movie.id}:last", null) ?: return null
        val p = v.split(":")
        val s = p.getOrNull(0)?.toIntOrNull() ?: return null
        val e = p.getOrNull(1) ?: return null
        return s to e
    }

    private fun saveLastEpisode(source: String, movie: MovieInfo, season: Int, episode: String) {
        getSharedPreferences("progress", Context.MODE_PRIVATE).edit()
            .putString("v2:series:$source:${movie.id}:last", "$season:$episode").apply()
    }

    private fun activeSource(): String = if (useKinokong) "kinokong" else if (useFilmix) "filmix" else if (useMirrors) "collaps" else "rezka"

    private fun playbackKey(movie: MovieInfo, source: String, season: Int?, episode: String?): String = when {
        !movie.isSeries -> progressKey(movie)
        season != null && episode != null -> seriesKey(source, movie, season, episode)
        else -> "" // серия без известной серии — прогресс не пишем и не читаем (не угадываем)
    }

    private fun updatePlayLabel(movie: MovieInfo) {
        // Astra UPDATE#10 §3: у сериала «Продолжить» — только по последней открытой серии
        // текущего источника; старый сериальный ключ m:{id} не читаем.
        val key = if (movie.isSeries) {
            lastEpisode(activeSource(), movie)?.let { (s, e) -> seriesKey(activeSource(), movie, s, e) } ?: ""
        } else progressKey(movie)
        val pos = if (key.isEmpty()) 0L else PlayerActivity.getPosition(this, key)
        if (pos > 60_000) {
            val dur = PlayerActivity.getDuration(this, key)
            playButton.text = if (dur > 0) {
                "▶  Продолжить ${fmtMs(pos)} / ${fmtMs(dur)}"
            } else {
                "▶  Продолжить с ${fmtMs(pos)}"
            }
        } else {
            playButton.text = "▶  СМОТРЕТЬ"
        }
    }

    private fun fmtMs(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
