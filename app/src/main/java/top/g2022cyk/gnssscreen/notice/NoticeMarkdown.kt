package top.g2022cyk.gnssscreen.notice

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import top.g2022cyk.gnssscreen.R

object NoticeMarkdown {

    fun load(context: Context, asset: String = "notice.md"): String =
        context.assets.open(asset).bufferedReader(Charsets.UTF_8).use { it.readText() }

    fun render(container: LinearLayout, markdown: String) {
        container.removeAllViews()
        val ctx = container.context
        val lines = markdown.replace("\r\n", "\n").split("\n")
        var i = 0
        var titleSkipped = false
        while (i < lines.size) {
            val raw = lines[i]
            val line = raw.trim()
            if (!titleSkipped && line.startsWith("# ") && container.childCount == 0) {
                titleSkipped = true
                i++
                continue
            }
            when {
                line.isEmpty() -> i++

                line == "---" -> {
                    container.addView(divider(ctx))
                    i++
                }

                line.startsWith("#### ") -> {
                    container.addView(heading(ctx, line.substring(5), 14.5f, 14))
                    i++
                }

                line.startsWith("### ") -> {
                    container.addView(heading(ctx, line.substring(4), 16f, 20))
                    i++
                }

                line.startsWith("## ") -> {
                    container.addView(heading(ctx, line.substring(3), 19f, 28))
                    i++
                }

                line.startsWith("# ") -> {
                    container.addView(heading(ctx, line.substring(2), 22f, 4))
                    i++
                }

                line.startsWith("|") -> i = table(container, lines, i)

                line.startsWith(">") -> i = quote(container, lines, i)

                else -> {
                    container.addView(body(ctx, raw))
                    i++
                }
            }
        }
    }

    private fun heading(ctx: Context, text: String, size: Float, marginTop: Int): TextView =
        TextView(ctx).apply {
            this.text = inline(ctx, text)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(dp(ctx, 4f).toFloat(), 1f)
            layoutParams = wrapParams(marginTop)
            setPadding(0, 0, 0, dp(ctx, 2f))
        }

    private fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(ContextCompat.getColor(ctx, R.color.stroke))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ctx, 1f)
        ).apply { topMargin = dp(ctx, 20f) }
    }

    private fun quote(container: LinearLayout, lines: List<String>, start: Int): Int {
        val ctx = container.context
        val builder = SpannableStringBuilder()
        var i = start
        while (i < lines.size && lines[i].trim().startsWith(">")) {
            val text = lines[i].trim().removePrefix(">").trim()
            if (text.isNotEmpty()) {
                if (builder.isNotEmpty()) builder.append("\n")
                builder.append(inline(ctx, text))
            }
            i++
        }
        val tv = TextView(ctx).apply {
            this.text = builder
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            setLineSpacing(dp(ctx, 5f).toFloat(), 1f)
            setPadding(dp(ctx, 12f), dp(ctx, 10f), dp(ctx, 12f), dp(ctx, 10f))
            setBackgroundResource(R.drawable.bg_quote)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
            layoutParams = wrapParams(12)
        }
        container.addView(tv)
        return i
    }

    private fun table(container: LinearLayout, lines: List<String>, start: Int): Int {
        val ctx = container.context
        val rows = mutableListOf<List<String>>()
        var i = start
        while (i < lines.size && lines[i].trim().startsWith("|")) {
            val cells = lines[i].trim().trim('|').split("|").map { it.trim() }
            if (!isSeparator(cells)) rows.add(cells)
            i++
        }
        if (rows.isEmpty()) return i

        val header = rows.first()
        val body = rows.drop(1)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_table)
            setPadding(dp(ctx, 14f), dp(ctx, 12f), dp(ctx, 14f), dp(ctx, 6f))
            layoutParams = wrapParams(14)
        }
        body.forEachIndexed { index, row ->
            if (index > 0) {
                box.addView(View(ctx).apply {
                    setBackgroundColor(ContextCompat.getColor(ctx, R.color.stroke))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1f)
                    ).apply { topMargin = dp(ctx, 10f); bottomMargin = dp(ctx, 10f) }
                })
            }
            val label = row.getOrNull(0).orEmpty()
            if (label.isNotEmpty()) {
                box.addView(TextView(ctx).apply {
                    text = inline(ctx, label, bold = true)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                })
            }
            for (k in 1 until header.size) {
                val value = row.getOrNull(k).orEmpty()
                if (value.isEmpty()) continue
                val key = header.getOrNull(k).orEmpty()
                val tv = TextView(ctx).apply {
                    text = if (key.isEmpty()) {
                        inline(ctx, value)
                    } else {
                        SpannableStringBuilder().apply {
                            append(inline(ctx, "$key：", subdued = true))
                            append(inline(ctx, value))
                        }
                    }
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                    setLineSpacing(dp(ctx, 4f).toFloat(), 1f)
                    setPadding(0, dp(ctx, 4f), 0, 0)
                    movementMethod = LinkMovementMethod.getInstance()
                    highlightColor = Color.TRANSPARENT
                }
                box.addView(tv)
            }
        }
        container.addView(box)
        return i
    }

    private fun isSeparator(cells: List<String>): Boolean =
        cells.isNotEmpty() && cells.all { it.isEmpty() || it.matches(Regex(":?-{2,}:?")) }

    private fun body(ctx: Context, raw: String): TextView {
        val indentSpaces = raw.length - raw.trimStart().length
        val text = raw.trim()

        val bullet = text.startsWith("- ") || text.startsWith("* ")
        val ordered = Regex("^\\d+\\.\\s").containsMatchIn(text)
        val shown = when {
            bullet -> "· " + text.substring(2)
            else -> text
        }
        val indent = if (bullet || ordered) 10f + (indentSpaces / 2) * 8f else 0f

        return TextView(ctx).apply {
            this.text = inline(ctx, shown)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            setLineSpacing(dp(ctx, 5f).toFloat(), 1f)
            setPadding(dp(ctx, indent), 0, 0, 0)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
            layoutParams = wrapParams(8)
        }
    }

    private fun inline(
        ctx: Context,
        text: String,
        bold: Boolean = false,
        subdued: Boolean = false,
    ): CharSequence {
        val out = SpannableStringBuilder()
        val color = ContextCompat.getColor(
            ctx, if (subdued) R.color.text_tertiary else R.color.text_primary
        )
        appendInline(ctx, out, text, bold, color)
        return out
    }

    private fun appendInline(
        ctx: Context,
        out: SpannableStringBuilder,
        text: String,
        bold: Boolean,
        color: Int,
    ) {
        var i = 0
        while (i < text.length) {
            if (text.startsWith("**", i)) {
                val end = text.indexOf("**", i + 2)
                if (end < 0) {
                    out.append(text.substring(i))
                    return
                }
                val start = out.length
                appendInline(ctx, out, text.substring(i + 2, end), true, color)
                if (!bold && out.length > start) {
                    out.setSpan(
                        StyleSpan(Typeface.BOLD), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                i = end + 2
                continue
            }

            if (text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end < 0) {
                    out.append(text.substring(i))
                    return
                }
                val start = out.length
                out.append(text, i + 1, end)
                if (out.length > start) {
                    out.setSpan(
                        TypefaceSpan("monospace"), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    out.setSpan(
                        BackgroundColorSpan(0x14000000), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                i = end + 1
                continue
            }

            if (text[i] == '<') {
                val end = text.indexOf('>', i + 1)
                if (end > i) {
                    val inner = text.substring(i + 1, end)
                    if (inner.startsWith("http")) {
                        link(ctx, out, inner, inner)
                        i = end + 1
                        continue
                    }
                }
            }

            if (text.startsWith("http://", i) || text.startsWith("https://", i)) {
                var end = i
                while (end < text.length && !text[end].isWhitespace() && text[end] != '>') end++
                val url = text.substring(i, end)
                link(ctx, out, url, url)
                i = end
                continue
            }

            out.append(text[i])
            i++
        }
    }

    private fun link(ctx: Context, out: SpannableStringBuilder, label: String, url: String) {
        val start = out.length
        out.append(label)
        if (out.length <= start) return
        out.setSpan(
            UrlSpan(url, ContextCompat.getColor(ctx, R.color.accent_dim)),
            start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        out.setSpan(UnderlineSpan(), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private class UrlSpan(private val url: String, private val color: Int) : ClickableSpan() {
        override fun onClick(widget: View) {
            try {
                widget.context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }

        override fun updateDrawState(ds: TextPaint) {
            ds.color = color
            ds.isUnderlineText = true
        }
    }

    private fun wrapParams(marginTop: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = marginTop }

    private fun dp(ctx: Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
