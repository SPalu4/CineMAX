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

    /** Фокус на активную категорию сайдбара — фолбэк, когда в контенте нечего фокусировать. */
    private fun focusActiveSidebar(): Boolean {
        for (i in 0 until sideList.childCount) {
            val v = sideList.getChildAt(i)
            if (v is SidebarItem && v.isActive) return v.requestFocus()
        }
        return false
    }

    private fun onChipClick(name: String) {
        activeChip = name
        renderSidebar()
        val cat = categories.firstOrNull { it.first == name } ?: return
        loadSingle(cat.first, cat.second)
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
        progress.visibility = View.VISIBLE
        Thread {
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
                runOnUiThread { renderList(title, items!!, source, filmixErr, rezkaErr, path) }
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
                        val sideHasFocus = cur != null && sideList.indexOfChild(cur) >= 0
                        if (!sideHasFocus) {
                            val f = firstFocusableIn(contentCol)
                            if (f != null) f.requestFocus() else focusActiveSidebar()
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
                        val sideHasFocus = cur != null && sideList.indexOfChild(cur) >= 0
                        if (!sideHasFocus) {
                            val f = firstFocusableIn(contentCol)
                            if (f != null) f.requestFocus() else focusActiveSidebar()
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
        if (event.keyCode == KeyEvent.KEYCODE_SEARCH && event.action == KeyEvent.ACTION_DOWN) {
            showSearchDialog()
            return true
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
                    items = FilmixApi.search(query).map { RezkaItem(it.title, it.url, "") }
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
                        val sideHasFocus = cur != null && sideList.indexOfChild(cur) >= 0
                        if (!sideHasFocus) {
                            val f = firstFocusableIn(contentCol)
                            if (f != null) f.requestFocus() else focusActiveSidebar()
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
 *  · активная категория — пилюля + аккуратная ЛАЙМОВАЯ ДУГООБРАЗНАЯ полоса у левого
 *    края с ПЕРЕМЕННОЙ шириной (кистевой мазок: ~4dp в середине, сужается в кончики);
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
            r.set(0f, 0f, w, h)
            canvas.drawRoundRect(r, rad, rad, paint)
        }
        if (isActive) {
            // лайм-дуга у левого края — как в референсе: Ширина ПЕРЕМЕННАЯ,
            // кистевой мазок: толстая в середине (~4dp), сужается в кончики.
            // Закрашенный серп: внешняя+внутренняя дуги 60° с шириной w(t)=wMax·sin(πt)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Ui.ACCENT
            val cy = h / 2f
            val radius = (cy - Ui.dp(3).toFloat()) / 0.643f // sin40°: концы дуги у верх/низ падинга (sweep 80°)
            val cx = Ui.dp(1).toFloat() + radius + Ui.dp(2).toFloat() // внешняя точка серпа на 1dp внутри левого края — иначе обрубается клипом вью
            val wMax = Ui.dp(4).toFloat()
            val path = android.graphics.Path()
            val steps = 24
            for (i in 0..steps) { // внешняя кромка: сверху вниз по дуге
                val a = Math.PI * (140.0 + 80.0 * i / steps) / 180.0
                val w = (wMax * Math.sin(Math.PI * i / steps)) / 2f
                val rr = radius + w
                val x = (cx + rr * Math.cos(a)).toFloat()
                val y = (cy + rr * Math.sin(a)).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            for (i in steps downTo 0) { // внутренняя кромка: обратно
                val a = Math.PI * (140.0 + 80.0 * i / steps) / 180.0
                val w = (wMax * Math.sin(Math.PI * i / steps)) / 2f
                val rr = radius - w
                path.lineTo((cx + rr * Math.cos(a)).toFloat(), (cy + rr * Math.sin(a)).toFloat())
            }
            path.close()
            canvas.drawPath(path, paint)
        }
        super.onDraw(canvas)
    }
}
