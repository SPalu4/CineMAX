package com.rezkatv

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Дизайн-система CineMAX (по макету CineMAX visual mockup):
 * фон #090b10 + радиальные засветки (фиолетовый справа-вверху, синий слева),
 * лаймовый акцент #c4ff4d, фокус-кольцо #d8ff85, панели #11141c.
 */
object Ui {
    val BG = 0xFF090B10.toInt()
    val PANEL = 0xFF11141C.toInt()
    val PANEL2 = 0xFF171B26.toInt()
    val MUTED = 0xFF9298A8.toInt()
    val TEXT = 0xFFF6F7FB.toInt()
    val ACCENT = 0xFFC4FF4D.toInt()
    val ACCENT_DARK = 0xFF13180B.toInt()
    val FOCUS = 0xFFD8FF85.toInt()
    val PURPLE = 0xFF8B5CF6.toInt()
    val GOLD = 0xFFFFE18A.toInt()
    val STROKE = 0x1AFFFFFF

    fun dp(v: Int): Int = (v * android.content.res.Resources.getSystem().displayMetrics.density).toInt()

    /** Радиальная засветка: cx/cy/r в долях экрана, цвет с альфой. */
    private fun radialGlow(cx: Float, cy: Float, r: Float, color: Int): Drawable = object : Drawable() {
        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().coerceAtLeast(1).toFloat()
            val h = b.height().coerceAtLeast(1).toFloat()
            val shader = RadialGradient(cx * w, cy * h, r * w, color, color and 0x00FFFFFF, Shader.TileMode.CLAMP)
            val paint = android.graphics.Paint()
            paint.shader = shader
            canvas.drawCircle(cx * w, cy * h, r * w, paint)
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Фон: тёмная база + две радиальные засветки (фиолет справа-вверху, синий слева). */
    fun background(): Drawable {
        val base = GradientDrawable().apply { setColor(BG) }
        return LayerDrawable(arrayOf(
            base,
            radialGlow(0.82f, 0.02f, 0.55f, 0x4D8B5CF6),
            radialGlow(0.08f, 0.30f, 0.50f, 0x4D13283B)
        ))
    }

    fun rounded(color: Int, radiusDp: Int = 12, strokeColor: Int? = null, strokeWidthDp: Int = 1): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) { g.setStroke(dp(strokeWidthDp), strokeColor) }
        return g
    }

    /** Кольцо фокуса: в фокусе — лаймовая обводка 3dp, иначе тонкая белёсая. */
    fun focusRing(radiusDp: Int = 14): StateListDrawable {
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(0x00000000, radiusDp, FOCUS, 3))
            addState(intArrayOf(), rounded(0x00000000, radiusDp, STROKE, 1))
        }
    }

    /** Фон кнопки-пилюли: в фокусе — лайм, иначе полупрозрачная панель. */
    fun pillBg(radiusDp: Int = 10): StateListDrawable {
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(ACCENT, radiusDp))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(PANEL2, radiusDp))
            addState(intArrayOf(), rounded(0x14FFFFFF, radiusDp, STROKE, 1))
        }
    }

    fun pillText(): android.content.res.ColorStateList {
        return android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(0)),
            intArrayOf(ACCENT_DARK, TEXT)
        )
    }

    /** Пилюля-кнопка для чипов/озвучек/серий. */
    fun makeChip(ctx: android.content.Context, text: String, small: Boolean = false): Button {
        return Button(ctx).apply {
            this.text = text
            isAllCaps = false
            isFocusable = true
            setBackgroundResource(0)
            background = pillBg(if (small) 8 else 10)
            setTextColor(pillText())
            textSize = if (small) 11f else 12f
            setPadding(dp(14), dp(if (small) 7 else 9), dp(14), dp(if (small) 7 else 9))
        }
    }

    fun sectionHead(ctx: android.content.Context, title: String, count: String?): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(4), 0, dp(4), dp(8))
            addView(TextView(ctx).apply {
                text = title
                setTextColor(TEXT)
                textSize = 17f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            if (count != null) addView(TextView(ctx).apply {
                text = "  $count"
                setTextColor(MUTED)
                textSize = 11f
                gravity = Gravity.BOTTOM
            })
        }
    }

    /** Постер-карточка: обложка 2:3 + кольцо фокуса + название/подпись. */
    class PosterCard(ctx: android.content.Context) : LinearLayout(ctx) {
        val poster: FrameLayout
        val image: ImageView
        val placeholder: TextView
        val titleView: TextView
        val subView: TextView
        private var loaded = false

        init {
            orientation = VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            val w = dp(148); val h = dp(222)
            poster = FrameLayout(ctx).apply {
                layoutParams = LayoutParams(w, h)
                background = rounded(0xFF1A2233.toInt(), 14)
                // Clip every child (poster bitmap, placeholder and overlays) to the same rounded outline.
                outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
                clipToOutline = true
                foreground = focusRing(14)
            }
            image = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(w, h)
                scaleType = ImageView.ScaleType.CENTER_CROP
                // FrameLayout's outline clips the image exactly to poster corners on Android TV.
                clipToOutline = true
            }
            // Заглушка: когда стена не отдаёт обложку — тёмный градиент + лаймовый ▶
            placeholder = TextView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(w, h)
                text = "▶"
                setTextColor(0x59C4FF4D)
                textSize = 26f
                gravity = Gravity.CENTER
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xFF1C1533.toInt(), 0xFF101422.toInt())).apply {
                    cornerRadius = dp(14).toFloat()
                }
                visibility = View.GONE
            }
            poster.addView(image)
            poster.addView(placeholder)
            addView(poster)
            titleView = TextView(ctx).apply {
                setTextColor(TEXT); textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                maxLines = 1
                setPadding(dp(4), dp(7), dp(2), 0)
            }
            addView(titleView)
            subView = TextView(ctx).apply {
                setTextColor(0xFF858B9A.toInt()); textSize = 9.5f
                maxLines = 1
                setPadding(dp(4), dp(2), dp(2), 0)
            }
            addView(subView)
            setOnClickListener { performClick() }
            setOnFocusChangeListener { _, has ->
                val s = if (has) 1.055f else 1f
                poster.scaleX = s; poster.scaleY = s
                titleView.setTextColor(if (has) FOCUS else TEXT)
            }
        }

        fun bind(item: RezkaItem) {
            titleView.text = item.title
            // Источник карточки — по хосту URL (Rezka-фолбэк 18.12)
            // Бейдж источника — по хосту URL (Фаза 2: добавлен Kinokong).
            subView.text = when {
                item.url.contains("filmix.") -> "HD · filmix"
                item.url.contains("kinokong") -> "HD · kinokong"
                else -> "HD · rezka"
            }
            if (item.poster.isNotBlank()) {
                if (tag != item.poster) {
                    tag = item.poster
                    loaded = true
                    placeholder.visibility = View.VISIBLE
                    image.setImageDrawable(null)
                    loadPoster(item.poster)
                }
            } else {
                tag = null
                loaded = false
                image.setImageDrawable(null)
                placeholder.visibility = View.VISIBLE
            }
        }

        /** Загрузка постера через Glide с disk+memory cache (по совету Астры). */
        private fun loadPoster(url: String) {
            // T15.3: постер-CDN Kinokong (kinogo-hd.moy.su / kinokong.day|.es|.is) блокируется
            // на TLS/SNI (SSL handshake timeout) — https→http rewrite; http:80 отдаёт
            // валидный JPEG (poster_http_check.txt). Cleartext разрешён в манифесте.
            val urlRw = KinokongApi.posterRewrite(url)
            // 18.12: bind() вызывается из фонового потока loadSingle — Glide .into()
            // требует главный поток (IllegalArgumentException без обёртки).
            image.post {
            try {
                // CDN filmix требует Referer/UA — шлём GlideUrl с заголовками
                val model: Any = if (urlRw.contains("filmix") || urlRw.contains("thumbs.")) {
                    com.bumptech.glide.load.model.GlideUrl(
                        urlRw,
                        com.bumptech.glide.load.model.LazyHeaders.Builder()
                            .addHeader("Referer", "https://filmix.gg/")
                            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                            .build()
                    )
                } else urlRw
                com.bumptech.glide.Glide.with(image.context)
                    .load(model)
                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                    .transform(com.bumptech.glide.load.resource.bitmap.RoundedCorners(dp(14)))
                    .listener(object : com.bumptech.glide.request.RequestListener<android.graphics.drawable.Drawable> {
                        override fun onLoadFailed(
                            e: com.bumptech.glide.load.engine.GlideException?, model: Any?,
                            target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>,
                            isFirstResource: Boolean
                        ): Boolean {
                            // Фаза 2: логируем РЕАЛЬНУЮ причину (403 / SSL / timeout),
                            // а не просто «fail» — rootCauses GlideException.
                            val cause = e?.rootCauses?.joinToString("; ") {
                                "${it.javaClass.simpleName}: ${it.message?.take(90)}"
                            } ?: "unknown"
                            android.util.Log.w("RezkaTV", "poster glide fail: $urlRw | $cause")
                            // T19 (решение 1): хост-статистика — ground truth живости хостов со стика
                            PosterHostStats.record(urlRw, false)
                            placeholder.visibility = View.VISIBLE
                            return false
                        }
                        override fun onResourceReady(
                            resource: android.graphics.drawable.Drawable, model: Any,
                            target: com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable>,
                            dataSource: com.bumptech.glide.load.DataSource, isFirstResource: Boolean
                        ): Boolean {
                            android.util.Log.i("RezkaTV", "poster glide ok: $urlRw")
                            PosterHostStats.record(urlRw, true)
                            placeholder.visibility = View.GONE
                            return false
                        }
                    })
                    .into(image)
            } catch (e: Exception) {
                android.util.Log.e("RezkaTV", "poster glide error: ${e.javaClass.simpleName}", e)
                placeholder.visibility = View.VISIBLE
            }
            }
        }
    }
}
