package com.rezkatv

import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.app.Activity
import android.app.AlertDialog

class MainActivity : Activity() {

    private lateinit var contentCol: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var sideList: LinearLayout
    private var activeChip = "Все фильмы"
    private lateinit var sourceButton: TextView

    // Иконки категорий — из референса MAXimaTOR-TV-v3.html (.category button .ico)
    private val catIcons = mapOf(
        "Все фильмы" to "⌂", "Новинки" to "✦", "Боевики" to "ϟ", "Драмы" to "◈",
        "Фантастика" to "✧", "Комедии" to "☻", "Сериалы" to "▣", "Аниме" to "✿"
    )

    // пути — категории filmix.gg (премиум-стена Rezka отдаёт одну и ту же
    // страницу для всех путей, поэтому каталог берём с Filmix)
    private val categories = listOf(
        "Все фильмы" to "",
        "Новинки" to "premiere/",
        "Боевики" to "film/boevik/",
        "Драмы" to "film/drama/",
        "Фантастика" to "film/fantastiks/",
        "Комедии" to "film/komedia/",
        "Сериалы" to "seria/",
        "Аниме" to "film/animes/"
    )

    // Фаза 2: счётчик поколений загрузки. Каждый loadSingle инкрементит его и
    // запоминает своё значение; рендер происходит только если поколение не сменилось.
    // Это предотвращает гонку: медленная стартовая загрузка (Rezka ~20с) не должна
    // перезаписывать результат более нового переключения источника (Kinokong).
    @Volatile private var loadGen = 0
    // T19: отложенный дамп хост-статистики постеров (решение диспетчера 1)
    private var posterStatsDump: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecureCredentials.initialize(applicationContext)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.background()
        }

        // ----- Верхняя панель -----
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(34), Ui.dp(14), Ui.dp(34), Ui.dp(10))
            // референсный .topbar: почти сплошная тёмная полоса (вертикальный градиент
            // фона .97→.78) — верх не растворяется в засветках контентного фона
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF7090B10.toInt(), 0xC7090B10.toInt())
            )
        }
        val brand = TextView(this).apply {
            text = "C"
            setTextColor(Ui.ACCENT_DARK)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = Ui.rounded(Ui.ACCENT, 9)
            layoutParams = LinearLayout.LayoutParams(Ui.dp(30), Ui.dp(30))
        }
        val logo = TextView(this).apply {
            val full = "CineMAX"
            val sp = SpannableString(full)
            sp.setSpan(ForegroundColorSpan(Ui.ACCENT), full.length - 3, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text = sp
            setTextColor(Ui.TEXT)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setPadding(Ui.dp(10), 0, 0, 0)
        }
        topBar.addView(brand)
        topBar.addView(logo)
        sourceButton = TextView(this).apply {
            text = "${SourceManager.activeSource().name} ▾"
            setTextColor(Ui.MUTED)
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            defaultFocusHighlightEnabled = false
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(0x14FFFFFF, 12, Ui.FOCUS, 2))
                addState(intArrayOf(), Ui.rounded(0x0BFFFFFF, 12, Ui.STROKE, 1))
            }
            setPadding(Ui.dp(14), Ui.dp(9), Ui.dp(14), Ui.dp(9))
            layoutParams = LinearLayout.LayoutParams(-2, -2).also { it.marginStart = Ui.dp(12) }
            setOnClickListener { showSourceSelector() }
        }
        topBar.addView(sourceButton)
        val spacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        topBar.addView(spacer)
        val searchBox = TextView(this).apply {
            text = "⌕  Найти фильм…"
            setTextColor(Ui.MUTED)
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            defaultFocusHighlightEnabled = false
            // 18.12 (UI#1): фокус поиска был невидим — как и сайдбар, теперь кольцо
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), Ui.rounded(0x14FFFFFF, 12, Ui.FOCUS, 2))
                addState(intArrayOf(), Ui.rounded(0x0BFFFFFF, 12, Ui.STROKE, 1))
            }
            setPadding(Ui.dp(14), Ui.dp(9), Ui.dp(14), Ui.dp(9))
            setOnClickListener { showSearchDialog() }
        }
        topBar.addView(searchBox)
        val settingsButton = Ui.makeChip(this, "⚙ Настройки")
        settingsButton.contentDescription = "Настройки учётных записей"
        settingsButton.setOnClickListener { showCredentialsSettings() }
        val settingsLp = LinearLayout.LayoutParams(-2, -2).also { it.marginStart = Ui.dp(12) }
        topBar.addView(settingsButton, settingsLp)
        root.addView(topBar)

        // ----- Библиотека слева + контент справа -----
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val sideScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(Ui.dp(210), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        sideList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(34), Ui.dp(6), Ui.dp(12), Ui.dp(10))
        }
        sideScroll.addView(sideList)
        main.addView(sideScroll)
        renderSidebar()

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(10), 0, Ui.dp(34), Ui.dp(24))
        }
        scroll.addView(contentCol)
        main.addView(scroll)
        root.addView(main)

        val overlay = FrameLayout(this)
        overlay.addView(root)
        // 18.12 (T6): дефолтный спиннер на стике растягивался на весь экран —
        // фиксируем компактный размер 56dp по центру оверлея.
        progress = ProgressBar(this, null, android.R.attr.progressBarStyle).apply {
            visibility = View.VISIBLE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            layoutParams = FrameLayout.LayoutParams(Ui.dp(56), Ui.dp(56), android.view.Gravity.CENTER)
        }
        overlay.addView(progress)
        setContentView(overlay)

        loadSingle(categories[0].first, categories[0].second)
        // Фаза 1: авто-проверка доступности источников в фоне при старте
        SourceManager.checkAll {}
    }

    private fun renderSidebar() {
        sideList.removeAllViews()
        val label = TextView(this).apply {
            text = "БИБЛИОТЕКА"
            setTextColor(Ui.MUTED)
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setPadding(Ui.dp(10), Ui.dp(6), 0, Ui.dp(10))
        }
        sideList.addView(label)
        for ((name, _) in categories) {
            val active = name == activeChip
            val item = SidebarItem(this).apply {
                val icon = catIcons[name].orEmpty()
                val sp = SpannableString("$icon  $name")
                // референс: у активной категории иконка акцентного цвета
                if (active && icon.isNotEmpty()) {
                    sp.setSpan(ForegroundColorSpan(Ui.ACCENT), 0, icon.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                text = sp
                textSize = 13f
                isFocusable = true
                isActive = active
                typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                // референс: обычный текст приглушённый, активный/в фокусе — белый
                setTextColor(android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(0)),
                    intArrayOf(Ui.TEXT, if (active) Ui.TEXT else Ui.MUTED)
                ))
                setPadding(Ui.dp(14), Ui.dp(9), Ui.dp(10), Ui.dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.bottomMargin = Ui.dp(4) }
                setOnClickListener { onChipClick(name) }
            }
            sideList.addView(item)
        }
    }

    /** Селектор источников: список с статусами доступности + «Проверить ещё раз». */
    private fun showSourceSelector() {
        lateinit var dialog: AlertDialog
        val dialogLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(20), Ui.dp(16), Ui.dp(20), Ui.dp(16))
            background = Ui.rounded(Ui.PANEL, 16)
        }
        val title = TextView(this).apply {
            text = "Источники"
            setTextColor(Ui.TEXT)
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, Ui.dp(12))
        }
        dialogLayout.addView(title)

        for ((i, s) in SourceManager.sources.withIndex()) {
            val statusStr = SourceManager.statusText(s)
            val color = SourceManager.statusColor(s)
            val isActive = i == SourceManager.activeIndex
            val item = TextView(this).apply {
                text = (if (isActive) "● " else "○ ") + "${s.name} — $statusStr"
                setTextColor(if (isActive) Ui.ACCENT else color)
                textSize = 14f
                isFocusable = true
                setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10))
                background = Ui.pillBg(8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.bottomMargin = Ui.dp(4) }
                setOnClickListener {
                    SourceManager.setActive(i)
                    sourceButton.text = "${SourceManager.activeSource().name} ▾"
                    dialog.dismiss()
                    // Фаза 2: смена источника -> перезагрузить текущую категорию,
                    // чтобы новый источник сразу вступил в силу (без повторного выбора).
                    val cat = categories.firstOrNull { it.first == activeChip }
                    if (cat != null) loadSingle(cat.first, cat.second)
                }
            }
            dialogLayout.addView(item)
        }

        val recheckBtn = TextView(this).apply {
            text = "Проверить ещё раз"
            setTextColor(Ui.MUTED)
            textSize = 13f
            isFocusable = true
            setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10))
            background = Ui.pillBg(8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = Ui.dp(8) }
            setOnClickListener {
                SourceManager.checkAll {
                    runOnUiThread {
                        dialog.dismiss()
                        showSourceSelector()
                    }
                }
            }
        }
        dialogLayout.addView(recheckBtn)

        dialog = AlertDialog.Builder(this)
            .setView(dialogLayout)
            .create()
        dialog.show()
    }

    /** Фокус на активную категорию сайдбара — фолбэк, когда в контенте нечего фокусировать. */
    private fun focusActiveSidebar(): Boolean {
        for (i in 0 until sideList.childCount) {
            val v = sideList.getChildAt(i)
            if (v is SidebarItem && v.isActive) return v.requestFocus()
        }
        return false
    }

    /** build118: фокус внутри сетки фильмов (contentCol или потомок)? */
    private fun isInContent(v: View?): Boolean {
        var p = v
        while (p != null) { if (p === contentCol) return true; p = p.parent as? View }
        return false
    }

    /** build118: фокус в сайдбаре категорий (sideList или потомок)? */
    private fun isInSidebar(v: View?): Boolean {
        var p = v
        while (p != null) { if (p === sideList) return true; p = p.parent as? View }
        return false
    }

    private fun onChipClick(name: String) {
        activeChip = name
        renderSidebar()
        // UI#3: OK активирует категорию и грузит каталог, но фокус ОСТАЁТСЯ в меню —
        // в сетку фильмов заходим отдельно кнопкой ВПРАВО. renderSidebar() пересоздаёт
        // вью, без возврата фокуса guard'ы рендера увидели бы пустой currentFocus
        // и утащили бы его на постер (старое поведение).
        focusActiveSidebar()
        val cat = categories.firstOrNull { it.first == name } ?: return
        loadSingle(cat.first, cat.second)
    }

    /**
     * T19 (решение диспетчера 1): «все доступные хосты + хост-статистика в логах».
     * Постеры грузятся асимптотично (Glide), поэтому дамп отложенный: +20 c после
     * построения сетки — 24 карточки успевают отгрузиться. Повторные вызовы коалесцируются.
     */
    private fun schedulePosterStatsDump() {
        posterStatsDump?.let { contentCol.removeCallbacks(it) }
        val r = Runnable {
            android.util.Log.i("RezkaTV", "poster host stats: ${PosterHostStats.summary()}")
        }
        posterStatsDump = r
        contentCol.postDelayed(r, 20_000)
    }

    private fun firstFocusableIn(v: View): View? {
        if (v is Ui.PosterCard) return v
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                firstFocusableIn(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // Plan B (совет Астры 18.12): Rezka-категории как ЯВНЫЙ резервный источник.
    // Пути проверены 18.12 с ПК (после anubis): каждый даёт ~36 карточек.
    // «Новинки» отдельной страницы не имеют — отдаём главную (сортировка по свежим).
    private fun rezkaPathFor(filmixPath: String): String = when (filmixPath) {
        "film/boevik/" -> "/action/"
        "film/drama/" -> "/drama/"
        "film/fantastiks/" -> "/fantasy/"
        "film/komedia/" -> "/comedy/"
        "seria/" -> "/series/"
        "film/animes/" -> "/animation/"
        else -> ""
    }

    private fun loadSingle(title: String, path: String) {
        val myGen = ++loadGen   // захватываем поколение этой загрузки
        progress.visibility = View.VISIBLE
        Thread {
            // Фаза 2: если активный источник — Kinokong и категория им поддерживается,
            // грузим из Kinokong (РЕАЛЬНЫЕ жанры, не genre-blind rezka.fi).
            // Неподдерживаемые категории (Сериалы/Новинки) -> фолбэк на Filmix/Rezka.
            val kkSlug = KinokongApi.genreSlugFor(path)
            if (SourceManager.activeSource().type == "kinokong" && kkSlug != null) {
                try {
                    val kk = KinokongApi.fetchCategory(kkSlug)
                    if (kk.isNotEmpty()) {
                        val kItems = kk
                        runOnUiThread {
                            if (myGen != loadGen) return@runOnUiThread
                            progress.visibility = View.GONE
                            contentCol.removeAllViews()
                            val row = buildRow(title, kItems, count = "${kItems.size} · Kinokong")
                            contentCol.addView(row)
                            schedulePosterStatsDump()
                            contentCol.post {
                                val cur = currentFocus
                                if (isInContent(cur)) {
                                    val f = firstFocusableIn(contentCol); if (f != null) f.requestFocus()
                                } else if (!isInSidebar(cur)) focusActiveSidebar()
                            }
                        }
                        return@Thread
                    }
                } catch (e: Exception) {
                    android.util.Log.w("RezkaTV", "Kinokong '$path' failed: ${e.javaClass.simpleName} — фолбэк на Filmix/Rezka")
                }
            }
            // 1) Основной источник — Filmix. Ошибку НЕ маскируем: фиксируем и показываем в фолбэке.
            // T8c: Filmix и Rezka грузятся ПАРАЛЛЕЛЬНО — карточки больше не ждут
            // ~1 минуты прямых таймаутов Filmix (3+2+2 попытки × dial+sleep).
            // Rezka ждём до 15 c и показываем сразу; Filmix добирается в фоне и,
            // если успеет успешно, тихо заменяет источник на приоритетный.
            val lock = Object()
            var filmixItems: List<RezkaItem>? = null
            var rezkaItems: List<RezkaItem>? = null
            var filmixErr: Throwable? = null
            var rezkaErr: Throwable? = null
            var rezkaDone = false
            val tF = Thread {
                try {
                    val it = FilmixApi.fetchCategory(path)
                    if (it.isNotEmpty()) filmixItems = it
                    else filmixErr = IllegalStateException("пустой каталог")
                } catch (e: Throwable) {
                    filmixErr = e
                    android.util.Log.w("RezkaTV", "Filmix category '$path' failed: ${e.javaClass.simpleName} (${e.message?.take(60)})")
                }
            }
            val tR = Thread {
                try {
                    val it = RezkaApi.fetchCategory(rezkaPathFor(path))
                    if (it.isNotEmpty()) {
                        rezkaItems = it
                        android.util.Log.i("RezkaTV", " Rezka-fallback '$title' (${rezkaPathFor(path)}): ${it.size} items")
                    } else rezkaErr = IllegalStateException("пустой каталог")
                } catch (e: Throwable) {
                    rezkaErr = e
                    android.util.Log.w("RezkaTV", "Rezka-fallback '$path' failed: ${e.javaClass.simpleName} (${e.message?.take(60)})")
                }
                synchronized(lock) { rezkaDone = true; lock.notifyAll() }
            }
            tF.start()
            tR.start()
            // Ждём Rezka (быстрый источник) максимум 15 секунд
            synchronized(lock) {
                val deadline = System.currentTimeMillis() + 15_000
                while (!rezkaDone && System.currentTimeMillis() < deadline) lock.wait(500)
            }
            var items: List<RezkaItem>? = rezkaItems
            var source = "Rezka"
            if (items != null) {
                runOnUiThread { if (myGen == loadGen) renderList(title, items!!, source, filmixErr, rezkaErr, path) }
                tF.join(30_000)
                val fItems = filmixItems
                if (fItems != null) { items = fItems; source = "Filmix" }
            } else {
                // T12b: Rezka не успела в 15 с — даём grace 20 с на «опаздывающий»
                // результат (тупые зеркала), затем приоритет Filmix, затем Rezka.
                synchronized(lock) {
                    val deadline2 = System.currentTimeMillis() + 20_000
                    while (!rezkaDone && System.currentTimeMillis() < deadline2) lock.wait(500)
                }
                tF.join(45_000)
                if (filmixItems != null) { items = filmixItems; source = "Filmix" }
                else if (rezkaItems != null) { items = rezkaItems; source = "Rezka" }
            }
            val finalItems = items
            val src = source
            val fErr = filmixErr
            val rErr = rezkaErr
            runOnUiThread {
                if (myGen != loadGen) return@runOnUiThread
                progress.visibility = View.GONE
                contentCol.removeAllViews()
                if (finalItems != null) {
                    // Прозрачность источника: чип «Rezka» в счётчике + примечание об ошибке Filmix
                    val suffix = if (src == "Rezka") " · Rezka" else ""
                    val row = buildRow(title, finalItems, count = "${finalItems.size}$suffix")
                    if (src == "Rezka" && fErr != null) {
                        row.addView(TextView(this).apply {
                            text = "Filmix недоступен (${fErr.javaClass.simpleName}) — показан резервный каталог Rezka"
                            setTextColor(Ui.MUTED); textSize = 11f
                            setPadding(Ui.dp(8), Ui.dp(2), 0, 0)
                        })
                    }
                    contentCol.addView(row)
                    contentCol.post {
                        // UI#1: не красть фокус, если пользователь ушёл в сайдбар —
                        // перерендер каталога (Filmix-подмена T8c) не должен выдёргивать его на сетку
                        val cur = currentFocus
                        // build118: фокус на постер тянем ТОЛЬКО если пользователь в сетке.
                        // При старте currentFocus==null (и когда фокус в сайдбаре) — фокус
                        // остаётся в меню; раньше guard утаскивал на первый постер.
                        if (isInContent(cur)) {
                            val f = firstFocusableIn(contentCol)
                            if (f != null) f.requestFocus()
                        } else if (!isInSidebar(cur)) {
                            focusActiveSidebar()
                        }
                    }
                } else {
                    android.util.Log.e("RezkaTV", "category '$path' failed both sources")
                    contentCol.addView(emptyState(
                        "Не удалось загрузить «$title»\nFilmix: ${fErr?.javaClass?.simpleName ?: "?"}"
                            + (rErr?.let { " · Rezka: ${rErr.javaClass.simpleName}" } ?: "")))
                }
            }
        }.start()
    }

    /** T8c: рендер списка карточек (используется и для мгновенного Rezka, и для финала). */
    private fun renderList(title: String, finalItems: List<RezkaItem>, src: String, fErr: Throwable?, rErr: Throwable?, path: String) {
        progress.visibility = View.GONE
        contentCol.removeAllViews()
        val suffix = if (src == "Rezka") " · Rezka" else ""
        val row = buildRow(title, finalItems, count = "${finalItems.size}$suffix")
        if (src == "Rezka" && fErr != null) {
            row.addView(TextView(this).apply {
                text = "Filmix недоступен (${fErr.javaClass.simpleName}) — показан резервный каталог Rezka"
                setTextColor(Ui.MUTED); textSize = 11f
                setPadding(Ui.dp(8), Ui.dp(2), 0, 0)
            })
        }
        contentCol.addView(row)
        contentCol.post {
                        // UI#1: не красть фокус, если пользователь ушёл в сайдбар —
                        // перерендер каталога (Filmix-подмена T8c) не должен выдёргивать его на сетку
                        val cur = currentFocus
                        // build118: фокус на постер тянем ТОЛЬКО если пользователь в сетке.
                        // При старте currentFocus==null (и когда фокус в сайдбаре) — фокус
                        // остаётся в меню; раньше guard утаскивал на первый постер.
                        if (isInContent(cur)) {
                            val f = firstFocusableIn(contentCol)
                            if (f != null) f.requestFocus()
                        } else if (!isInSidebar(cur)) {
                            focusActiveSidebar()
                        }
                    }
    }

    private fun emptyState(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(Ui.MUTED)
            textSize = 13f
            setPadding(Ui.dp(8), Ui.dp(30), 0, 0)
        }
    }

    private fun buildRow(title: String, items: List<RezkaItem>, count: String? = null): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ui.dp(10), 0, 0)
        }
        col.addView(Ui.sectionHead(this, title, count ?: "${items.size}"))
        // 18.12: плитка по 4 карточки в ряд + вертикальный скролл (внешний ScrollView),
        // вместо горизонтального rail'а — так удобнее на D-pad и соответствует макету.
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(4), Ui.dp(5), Ui.dp(4), Ui.dp(12))
        }
        for (rowItems in items.chunked(4)) {
            val rail = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.bottomMargin = Ui.dp(16) }
            }
            for (item in rowItems) {
                val card = Ui.PosterCard(this).apply {
                    bind(item)
                    setOnClickListener { openDetail(item) }
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    lp.marginEnd = Ui.dp(14)
                    layoutParams = lp
                }
                rail.addView(card)
            }
            grid.addView(rail)
        }
        col.addView(grid)
        return col
    }

    private fun openDetail(item: RezkaItem) {
        startActivity(android.content.Intent(this, DetailActivity::class.java).apply {
            putExtra("url", item.url)
            // Saмотест 18.12: постер/заголовок передаём всегда — wall-страница rezka
            // не отдаёт og:image, а карточка каталога его знает.
            putExtra("f_title", item.title)
            putExtra("f_poster", item.poster)
            if (item.url.contains("filmix.")) {
                putExtra("f_direct", true)
            }
        })
    }

    // ---------- Поиск ----------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_SEARCH) {
                showSearchDialog()
                return true
            }
            // UI#3: вход в сетку фильмов из сайдбара — явный RIGHT (фокус-поиск
            // нативно мог бы уйти не туда); если каталог ещё не загружен — фокус в меню
            val cur = currentFocus
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && cur != null && sideList.indexOfChild(cur) >= 0) {
                val f = firstFocusableIn(contentCol)
                if (f != null && f.requestFocus()) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showCredentialsSettings() {
        fun editService(service: String, label: String) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ui.dp(20), Ui.dp(8), Ui.dp(20), Ui.dp(8))
            }
            val login = EditText(this).apply {
                hint = "$label — логин"
                setSingleLine(true)
                setText(SecureCredentials.login(service))
                isFocusable = true
            }
            val password = EditText(this).apply {
                hint = "$label — пароль"
                setSingleLine(true)
                // inputType ПОСЛЕ setSingleLine: setSingleLine(true) сбрасывает тип ввода, и маска пароля слетает
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                setText(SecureCredentials.password(service))
                isFocusable = true
            }
            box.addView(login)
            box.addView(password)
            AlertDialog.Builder(this).setTitle("Учётная запись $label").setView(box)
                .setPositiveButton("Сохранить") { _, _ ->
                    SecureCredentials.save(service, login.text.toString().trim(), password.text.toString())
                    if (service == "filmix") FilmixApi.clearAuthentication()
                }
                .setNeutralButton("Удалить") { _, _ ->
                    SecureCredentials.save(service, "", "")
                    if (service == "filmix") FilmixApi.clearAuthentication()
                }
                .setNegativeButton("Отмена", null).show()
        }
        AlertDialog.Builder(this).setTitle("CineMAX — настройки")
            .setItems(arrayOf("Учётная запись Filmix", "Учётная запись Rezka", "Готово")) { _, which ->
                when (which) {
                    0 -> editService("filmix", "Filmix")
                    1 -> editService("rezka", "Rezka")
                }
            }.show()
    }

    private fun showSearchDialog() {
        val input = EditText(this)
        input.hint = "Название фильма…"
        input.setTextColor(Ui.TEXT)
        input.setHintTextColor(Ui.MUTED)
        AlertDialog.Builder(this)
            .setTitle("Поиск")
            .setView(input)
            .setPositiveButton("Найти") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) doSearch(q)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun doSearch(query: String) {
        progress.visibility = View.VISIBLE
        Thread {
            var items: List<RezkaItem> = emptyList()
            try { items = RezkaApi.search(query) } catch (e: Exception) {
                android.util.Log.w("RezkaTV", "rezka search failed: ${e.javaClass.simpleName}")
            }
            if (items.isEmpty()) {
                // Rezka-стенка не ищет — фолбэк на Filmix (sphinx)
                try {
                    items = FilmixApi.search(query).map { RezkaItem(it.title, it.url, it.poster) }
                    android.util.Log.i("FilmixApi", "fallback search '$query': ${items.size}")
                } catch (e: Exception) {
                    android.util.Log.w("FilmixApi", "filmix search failed: ${e.javaClass.simpleName}")
                }
            }
            val result = items
            runOnUiThread {
                contentCol.removeAllViews()
                if (result.isNotEmpty()) {
                    contentCol.addView(buildRow("Результаты: $query", result))
                    contentCol.post {
                        // UI#1: не красть фокус, если пользователь ушёл в сайдбар —
                        // перерендер каталога (Filmix-подмена T8c) не должен выдёргивать его на сетку
                        val cur = currentFocus
                        // build118: фокус на постер тянем ТОЛЬКО если пользователь в сетке.
                        // При старте currentFocus==null (и когда фокус в сайдбаре) — фокус
                        // остаётся в меню; раньше guard утаскивал на первый постер.
                        if (isInContent(cur)) {
                            val f = firstFocusableIn(contentCol)
                            if (f != null) f.requestFocus()
                        } else if (!isInSidebar(cur)) {
                            focusActiveSidebar()
                        }
                    }
                } else {
                    contentCol.addView(emptyState("Ничего не найдено по запросу «$query»"))
                }
                progress.visibility = View.GONE
            }
        }.start()
    }
}

/**
 * Элемент сайдбара «Библиотека» — по референсу MAXimaTOR-TV-v3 (скрин пользователя 18.12):
 *  · активная категория — пилюля (отогнута на 3dp вправо) + ЛАЙМОВЫЙ «кистевой мазок»,
 *    садящийся НА ЕЁ ВНЕШНИЙ контур (хвостики по верх/низ кромке + дуги радиуса пилюли
 *    + боковая по левому краю): ширина sin^0.85-профилем по длине дуги, концы — «иголка»,
 *    середина ~2.5dp; вся фигура внутри вью — никаких прямых срезов клипом;
 *  · категория под курсором D-pad (не активная) — пилюля + белый жирный текст,
 *    БЕЗ полоски и БЕЗ кольца (ровно как в референсе: при перемещении полоски не видно);
 *  · системный дефолтный хайлайт фокуса отключён (рисовали бы свой).
 */
private class SidebarItem(ctx: android.content.Context) : TextView(ctx) {
    var isActive = false
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val r = android.graphics.RectF()

    init {
        defaultFocusHighlightEnabled = false
        // референс: активная/под курсором — белый жирный текст, остальные — приглушённый
        setOnFocusChangeListener { _, has ->
            typeface = if (has || isActive) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val rad = Ui.dp(12).toFloat()
        val w = width.toFloat()
        val h = height.toFloat()
        // пилюля: у активной и у категории под курсором (в референсе пилюля одинаковая)
        if (isActive || isFocused) {
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = 0x1AFFFFFF
            // пилюля отодвинута на 3dp вправо: слева от её контура есть тёмная полоса —
            // лайм-мазок активной сидит НА внешнем контуре, а не внутри тонировки
            r.set(Ui.dp(3).toFloat(), 0f, w, h)
            canvas.drawRoundRect(r, rad, rad, paint)
        }
        if (isActive) {
            // лайм-«кистевой мазок», огибающий левый контур пилюли (референс): вся
            // полоска ЦЕЛИКОМ внутри вью (клип не режет — прямых срезов нет), ширина
            // по длине дуги w(t)=wMax·sin(πt)^0.85 — концы плавно уходят в «иголку»
            // (почти в пиксель), середина ~2.5dp; мазок сидит НА контуре пилюли
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Ui.ACCENT
            val pr = Ui.dp(12).toFloat()       // радиус скругления пилюли
            val L = Ui.dp(3).toFloat()         // левый край пилюли (сдвинут на 3dp): мазок садится НА этот контур
            val tail = Ui.dp(8).toFloat()      // длина хвостиков по кромке
            val tipY = Ui.dp(1).toFloat()      // хвостики на 1dp от кромки: кончики у линии кнопки
            val pts = ArrayList<FloatArray>()
            fun add(x: Float, y: Float) {
                val last = pts.lastOrNull()
                if (last == null || Math.hypot((x - last[0]).toDouble(), (y - last[1]).toDouble()) > 0.5) {
                    pts.add(floatArrayOf(x, y))
                }
            }
            fun arc(cx: Float, cy: Float, r: Float, a0: Float, a1: Float, n: Int) {
                for (i in 0..n) {
                    val a = Math.toRadians((a0 + (a1 - a0) * i / n).toDouble())
                    add((cx + r * Math.cos(a)).toFloat(), (cy + r * Math.sin(a)).toFloat())
                }
            }
            fun seg(x0: Float, y0: Float, x1: Float, y1: Float, n: Int) {
                for (i in 1..n) add(x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n)
            }
            // хвостики вливаются в дугу на 250°/110°: там контур пилюли ещё не упирается
            // в y=0/y=h, поэтому мазок не вылезает за край вью и кончики НЕ обрезаются
            val axT = L + pr + pr * Math.cos(Math.toRadians(250.0)).toFloat()
            val ayT = pr + pr * Math.sin(Math.toRadians(250.0)).toFloat()
            add(L + pr + tail, tipY)                  // кончик хвостика сверху (сходится в точку)
            seg(L + pr + tail, tipY, axT, ayT, 4)     // хвостик вдоль верхней кромки
            arc(L + pr, pr, pr, 250f, 180f, 14)       // дуга РАДИУСА пилюли — мазок на её контуре
            seg(L, pr, L, h - pr, 8)                  // боковая: x = левый край пилюли
            arc(L + pr, h - pr, pr, 180f, 110f, 14)   // дуга нижнего скругления
            val axB = L + pr + pr * Math.cos(Math.toRadians(110.0)).toFloat()
            val ayB = (h - pr) + pr * Math.sin(Math.toRadians(110.0)).toFloat()
            seg(axB, ayB, L + pr + tail, h - tipY, 4) // хвостик снизу
            val n = pts.size
            // длина дуги → t∈[0,1]; ширина sin^0.85: толстая середина, иголки на концах
            val sArr = FloatArray(n)
            for (i in 1 until n) {
                sArr[i] = sArr[i - 1] + Math.hypot(
                    (pts[i][0] - pts[i - 1][0]).toDouble(), (pts[i][1] - pts[i - 1][1]).toDouble()
                ).toFloat()
            }
            val Ltot = sArr[n - 1].coerceAtLeast(1f)
            val wMax = Ui.dp(5) / 2f             // 2.5dp в самой толстой точке (тоньше, было 3.5)
            val nx = FloatArray(n); val ny = FloatArray(n); val hw = FloatArray(n)
            for (i in 0 until n) {
                val j = if (i == 0) 0 else i - 1
                val k = if (i == n - 1) n - 1 else i + 1
                var dx = pts[k][0] - pts[j][0]
                var dy = pts[k][1] - pts[j][1]
                val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(0.001f)
                dx /= len; dy /= len
                nx[i] = -dy; ny[i] = dx // нормаль наружу (путь идёт сверху вниз по левому краю)
                val t = sArr[i] / Ltot
                val prof = Math.pow(Math.sin(Math.PI * t), 0.85)
                hw[i] = (wMax * prof.toFloat()) / 2f
            }
            val path = android.graphics.Path()
            for (i in 0 until n) {
                val x = pts[i][0]; val y = pts[i][1]
                val ox = x + nx[i] * hw[i]; val oy = y + ny[i] * hw[i]
                if (i == 0) path.moveTo(ox, oy) else path.lineTo(ox, oy)
            }
            for (i in n - 1 downTo 0) {
                val x = pts[i][0]; val y = pts[i][1]
                path.lineTo(x - nx[i] * hw[i], y - ny[i] * hw[i])
            }
            path.close()
            canvas.drawPath(path, paint)
        }
        super.onDraw(canvas)
    }
}
