package top.g2022cyk.gnssscreen.cards

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import top.g2022cyk.gnssscreen.media.MediaRemoteCenter
import top.g2022cyk.gnssscreen.notify.CardNotifyService
import top.g2022cyk.gnssscreen.notify.NotifyIcons

/**
 * 仪表左侧那块圆角卡片的绘制。
 *
 * 只依赖 [Canvas] 和目标矩形，和仪表分辨率无关：所有尺寸按卡片自身宽高取比例，
 * 848×480 和 1024×600 上看起来是同一个版式。
 *
 * 三件事在这里完成：
 * 1. **堆叠**：当前卡后面画几张只露边的「影子卡」，表示还有别的内容（其他功能 / 更早的消息）；
 * 2. **切换动画**：上下一张用纵向位移 + 淡入淡出，翻消息用横向，都是「新的从一边进来、
 *    旧的往另一边出去」。**底板固定不动，只有内容在动** —— 两张卡的底色完全一样，
 *    整块卡一起滑会让底板和影子卡错位，看起来就是"鬼畜"；内容在固定的底板里滑动 + 淡入淡出，
 *    既不会透出背景，也不会跟后面的堆叠打架；
 * 3. **内容**：音乐卡（封面 / 歌名 / 歌手 / 进度），消息卡（微信图标 / 发件人 / 正文）。
 *
 * 音乐卡的文字和封面同一套对齐：全部居中。
 *
 * ## 线程模型（重要）
 *
 * 同一份绘制代码会被两条线程同时调用：
 * - 投屏线程：`CastEngine` 的编码循环，20 fps；
 * - 主线程：控制台的小窗与全屏预览，约 15 fps。
 *
 * `Paint`、`Path`、`RectF` 这些全是**可变对象**，一个实例被两条线程交替改颜色 / 字号 / 对齐方式，
 * 就会画出「字号忽大忽小、字突然加粗、文字左右漂移、底色变绿、进度条突然一段到头」这类
 * 只闪一帧的鬼影（底色变绿正是微信图标的 0x07C160 漏进了底板那支笔）。
 * 所以这里所有会被改的绘制资源都放在 [Drawer] 里，**每线程一份**；
 * 跨线程共享的只剩微信图标位图缓存，读写加锁。
 *
 * 另外每帧只从 [CardHub.frame] 取**一次**快照：卡片、焦点、方向、进度、游标必须来自同一时刻，
 * 否则操作正好插在两次读取之间，这一帧就会把"新卡片 + 旧方向"混着画出来，同样表现为抽一下。
 */
object CardPainter {

    private const val TEXT_PRIMARY = 0xFFF1F3F2.toInt()
    private const val TEXT_SECONDARY = 0xFF9BA29E.toInt()
    private const val TEXT_TERTIARY = 0xFF747B78.toInt()
    private const val ACCENT = 0xFF35E0A1.toInt()
    private const val CARD_FILL = 0xFF161918.toInt()
    private const val CARD_STROKE = 0x26FFFFFF

    /** 每条线程一份绘制资源，避免两支笔同时改同一块内存。 */
    private val drawers = object : ThreadLocal<Drawer>() {
        override fun initialValue() = Drawer()
    }

    /** 微信图标：全进程共用一份，取到就不再变，读写都加锁。 */
    private var iconBitmap: Bitmap? = null
    private var iconTried = false

    fun draw(canvas: Canvas, rect: RectF, context: Context) {
        // initialValue 一定会给到，这里的兜底只是为了满足可空类型
        val drawer = drawers.get() ?: Drawer().also { drawers.set(it) }
        drawer.draw(canvas, rect, context)
    }

    /**
     * 微信图标：优先用通知里带的那个（最准）。
     *
     * 还没收到过消息时退回包图标——这需要清单里的 `<queries>` 才查得到，
     * 再拿不到就画一个绿方块，别让卡片顶上留个空洞。
     */
    @Synchronized
    private fun wechatIcon(context: Context): Bitmap? {
        NotifyIcons.get(CardNotifyService.WECHAT)?.let { return it }
        if (iconTried) return iconBitmap
        iconTried = true
        iconBitmap = runCatching {
            val info = context.packageManager.getApplicationInfo(CardNotifyService.WECHAT, 0)
            val drawable = context.packageManager.getApplicationIcon(info)
            Bitmap.createBitmap(
                drawable.intrinsicWidth.coerceAtLeast(96),
                drawable.intrinsicHeight.coerceAtLeast(96),
                Bitmap.Config.ARGB_8888,
            ).also { bmp ->
                val c = Canvas(bmp)
                drawable.setBounds(0, 0, c.width, c.height)
                drawable.draw(c)
            }
        }.getOrNull()
        return iconBitmap
    }

    /** 卡片被移除或换了功能之后，图标缓存还得留着（微信图标不会变），这里只提供个显式清理入口。 */
    @Synchronized
    fun resetCache() {
        iconBitmap = null
        iconTried = false
    }

    /**
     * 一条线程的绘制资源 + 本帧快照。
     *
     * 除 [draw] 之外没有任何对外入口，也不持有别的线程的东西。
     */
    private class Drawer {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            isSubpixelText = true
        }
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val clipPath = RectF()
        private val roundClip = RectF()
        private val roundPath = Path()
        private val srcRect = Rect()
        private val dstRect = RectF()

        /** 权限状态缓存：这是每分钟都在画的循环，别每帧去问一次系统。 */
        private var accessCheckedAt = 0L
        private var accessGranted = false

        /** 本帧快照：卡片、焦点、方向、进度、游标全部来自同一次 [CardHub.frame]。 */
        private var frame: CardHub.Frame = CardHub.Frame()
        private var msgs: List<MessageStore.Msg> = emptyList()

        fun draw(canvas: Canvas, rect: RectF, context: Context) {
            val f = CardHub.frame()
            if (f.cards.isEmpty() || rect.width() < 40f || rect.height() < 40f) return

            frame = f
            msgs = MessageStore.list()

            val cards = f.cards
            val focus = f.focus.coerceIn(0, cards.size - 1)
            val card = cards[focus]
            val t = f.progress
            val dir = f.dir
            val animating = t < 1f && dir != 0

            // 1. 后面的堆叠，永远在各层的最后面
            drawStacks(canvas, rect, card)

            // 2. 内容层：动画中会同时画「出去的那张」和「进来的那张」
            val messageSlide = animating &&
                card == CardId.MESSAGE &&
                f.axis == CardHub.Axis.HORIZONTAL
            when {
                messageSlide -> drawMessageSlide(canvas, rect, context, t, dir)
                animating && cards.size > 1 -> drawCardSlide(canvas, rect, focus, dir, t, context)
                else -> drawCard(canvas, rect, card, messageFor(card == CardId.MESSAGE), 0f, 0f, 1f, context)
            }
        }

        private fun messageFor(isMessage: Boolean): MessageStore.Msg? =
            if (isMessage) msgs.getOrNull(frame.cursor) else null

        /**
         * 换卡片的上下动画。
         *
         * 两件事要分开看：
         * - **是哪些卡**：`focus` 在操作那一刻就已经指向**新卡片**了，所以「出去的那张」是
         *   `focus - dir`，不是 `focus` —— 弄反的话动画照放，但放完还停在原来那张，
         *   看起来就是"按了没反应"；
         * - **往哪边滑**：这里取 `-dir`。用户按下来的手感是「音量 + 时新卡从下方顶上来」，
         *   与 `dir` 的正负正好相反，所以视觉方向单独翻一下，翻到的卡片不变。
         */
        private fun drawCardSlide(canvas: Canvas, rect: RectF, focus: Int, dir: Int, t: Float, context: Context) {
            val cards = frame.cards
            val size = cards.size
            val outIdx = ((focus - dir) % size + size) % size
            val outCard = cards[outIdx]
            val inCard = cards[focus]
            val e = easeOut(t)
            val span = rect.height() * 0.12f
            val vis = -dir

            canvas.save()
            canvas.clipRect(rect)
            drawCardPlate(canvas, rect, 1f)
            drawContent(canvas, rect, outCard, messageFor(outCard == CardId.MESSAGE), -vis * span * e, 1f - e, context)
            drawContent(canvas, rect, inCard, messageFor(inCard == CardId.MESSAGE), vis * span * (1f - e), e, context)
            canvas.restore()
        }

        /**
         * 翻消息的横移动画：刚才那条往一边褪出去，要翻到的那条从另一边进来。
         *
         * 到下一条的游标已经更新过了，所以「刚才那条」是 `cursor - dir`。
         */
        private fun drawMessageSlide(canvas: Canvas, rect: RectF, context: Context, t: Float, dir: Int) {
            val cursor = frame.cursor
            val e = easeOut(t)
            val span = rect.width() * 0.16f

            canvas.save()
            canvas.clipRect(rect)
            drawCardPlate(canvas, rect, 1f)
            msgs.getOrNull(cursor - dir)?.let {
                drawContent(canvas, rect, CardId.MESSAGE, it, -dir * span * e, 1f - e, context)
            }
            msgs.getOrNull(cursor)?.let {
                drawContent(canvas, rect, CardId.MESSAGE, it, dir * span * (1f - e), e, context)
            }
            canvas.restore()
        }

        /** 缓出：起步快、收尾慢，20 fps 下也不会显得"一顿一顿"。 */
        private fun easeOut(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        // ------------------------------------------------------------------ 堆叠

        /**
         * 影子卡：只画一层底 + 边，尺寸和当前卡一样，往右下（或往左）错开一点点。
         *
         * 错开的量很小——用户要的是「看得出有层次」，不是「占掉半块屏」。
         */
        private fun drawStacks(canvas: Canvas, rect: RectF, card: CardId) {
            val stepX = (rect.width() * 0.018f).coerceIn(2f, 6f)
            val stepY = (rect.height() * 0.010f).coerceIn(2f, 4f)

            val ghosts = ArrayList<Pair<Float, Float>>(6)

            if (card == CardId.MESSAGE) {
                val total = msgs.size
                val cursor = frame.cursor
                // 右边 = 还没翻到的更早消息；左边 = 已经翻过去的
                val right = (total - 1 - cursor).coerceIn(0, 3)
                val left = cursor.coerceIn(0, 3)
                for (i in right downTo 1) ghosts.add(i * stepX to i * stepY * 1.8f)
                for (i in left downTo 1) ghosts.add(-i * stepX to i * stepY * 1.8f)
            }

            // 其他功能卡：右下角堆一层
            val others = (frame.cards.size - 1).coerceIn(0, 2)
            for (i in others downTo 1) ghosts.add(i * stepX * 1.5f to i * stepY * 2.2f)

            ghosts.forEachIndexed { index, (dx, dy) ->
                // 越靠后的越淡，形成纵深
                val alpha = (0.55f - index * 0.08f).coerceAtLeast(0.18f)
                canvas.save()
                canvas.translate(dx, dy)
                drawPlate(canvas, rect, alpha)
                canvas.restore()
            }
        }

        /**
         * 影子卡的底板。
         *
         * 只有一层比当前卡稍亮的填充 + 极细的边，不加任何内容——看上去才像"后面还压着一叠"，
         * 而不是"卡片重影了"。
         */
        private fun drawPlate(canvas: Canvas, rect: RectF, alpha: Float) {
            val radius = rect.height() * 0.06f
            fillPaint.color = 0xFF1E2422.toInt()
            fillPaint.alpha = (alpha * 255).toInt()
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            strokePaint.color = 0x33FFFFFF
            strokePaint.alpha = (alpha * 150).toInt()
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        }

        // ------------------------------------------------------------------ 单张卡片

        private fun drawCard(
            canvas: Canvas,
            rect: RectF,
            card: CardId,
            msg: MessageStore.Msg?,
            dx: Float,
            dy: Float,
            alpha: Float,
            context: Context,
        ) {
            if (alpha <= 0.02f) return
            canvas.save()
            canvas.translate(dx, dy)
            drawCardPlate(canvas, rect, alpha)
            drawContent(canvas, rect, card, msg, 0f, alpha, context)
            canvas.restore()
        }

        /** 卡片底板：圆角填充 + 一圈极细的边。动画时它固定不动，只有内容在它里面滑。 */
        private fun drawCardPlate(canvas: Canvas, rect: RectF, alpha: Float) {
            fillPaint.color = CARD_FILL
            fillPaint.alpha = (255 * alpha).toInt()
            val radius = rect.height() * 0.06f
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            strokePaint.color = CARD_STROKE
            strokePaint.alpha = (255 * alpha * 0.9f).toInt()
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        }

        /** 卡片内容：裁在底板范围内画，位移和透明度由调用方给（切换动画用）。 */
        private fun drawContent(
            canvas: Canvas,
            rect: RectF,
            card: CardId,
            msg: MessageStore.Msg?,
            dy: Float,
            alpha: Float,
            context: Context,
        ) {
            if (alpha <= 0.02f) return
            canvas.save()
            canvas.clipRect(rect)
            canvas.translate(0f, dy)
            when (card) {
                CardId.MUSIC -> drawMusic(canvas, rect, alpha, context)
                CardId.MESSAGE -> drawMessage(canvas, rect, msg, alpha, context)
            }
            canvas.restore()
        }

        // ------------------------------------------------------------------ 音乐卡

        private fun drawMusic(canvas: Canvas, rect: RectF, alpha: Float, context: Context) {
            val w = rect.width()
            val h = rect.height()
            val pad = w * 0.075f
            val np = CardHub.nowPlaying()

            val coverSide = minOf(w - 2 * pad, h * 0.46f)
            val coverLeft = rect.left + (w - coverSide) / 2f
            val coverTop = rect.top + pad * 0.85f
            val coverRect = RectF(coverLeft, coverTop, coverLeft + coverSide, coverTop + coverSide)
            val coverRadius = coverSide * 0.10f

            val art = np?.artwork
            if (art != null) {
                canvas.save()
                roundClip.set(coverRect)
                roundPath.reset()
                roundPath.addRoundRect(roundClip, coverRadius, coverRadius, Path.Direction.CW)
                canvas.clipPath(roundPath)
                cropCenter(art, coverRect)
                bitmapPaint.alpha = (255 * alpha).toInt()
                canvas.drawBitmap(art, srcRect, dstRect, bitmapPaint)
                canvas.restore()
            } else {
                fillPaint.color = 0xFF232827.toInt()
                fillPaint.alpha = (255 * alpha).toInt()
                canvas.drawRoundRect(coverRect, coverRadius, coverRadius, fillPaint)
                textPaint.color = TEXT_TERTIARY
                textPaint.alpha = (255 * alpha * 0.8f).toInt()
                textPaint.textSize = coverSide * 0.34f
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                canvas.drawText("♪", coverRect.centerX(), coverRect.centerY() + textPaint.textSize * 0.36f, textPaint)
                textPaint.textAlign = Paint.Align.LEFT
                textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            }

            val hasAccess = hasAccess(context)
            val title = when {
                np != null -> np.title
                hasAccess -> "未在播放"
                else -> "未授予权限"
            }
            val artist = when {
                np != null -> np.artist.ifBlank { np.appLabel }
                hasAccess -> "手机上暂时没有音乐"
                else -> "在详细配置里授权"
            }

            // 文字和封面同一套对齐：整块居中，副标题短的时候也不会左边挤一撮、右边空一片
            val titleY = (coverTop + coverSide + h * 0.115f).coerceAtLeast(rect.top + h * 0.655f)
            drawEllipsized(canvas, title, rect.centerX(), titleY, w - 2 * pad, h * 0.085f,
                TEXT_PRIMARY, alpha, medium = true, align = Paint.Align.CENTER)

            val artistY = titleY + h * 0.098f
            drawEllipsized(canvas, artist, rect.centerX(), artistY, w - 2 * pad, h * 0.068f,
                TEXT_SECONDARY, alpha, medium = false, align = Paint.Align.CENTER)

            // 时间：进度 / 总长，放最底下一行
            if (np != null) {
                val pos = extrapolatedPosition(np)
                val timeText = if (np.durationMs > 0) {
                    "${clock(pos)} / ${clock(np.durationMs)}"
                } else {
                    clock(pos)
                }
                textPaint.color = TEXT_TERTIARY
                textPaint.alpha = (255 * alpha).toInt()
                textPaint.textSize = h * 0.060f
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                canvas.drawText(timeText, rect.centerX(), rect.bottom - pad * 0.9f, textPaint)
                textPaint.textAlign = Paint.Align.LEFT

                // 贴着卡片底边的一条细进度线，扫一眼就知道放到哪了
                if (np.durationMs > 0) {
                    val frac = (pos.toFloat() / np.durationMs).coerceIn(0f, 1f)
                    val barTop = rect.bottom - h * 0.018f
                    fillPaint.color = 0x33FFFFFF
                    fillPaint.alpha = (255 * alpha * 0.25f).toInt()
                    canvas.drawRect(rect.left + pad, barTop, rect.right - pad, rect.bottom - pad * 0.55f, fillPaint)
                    fillPaint.color = ACCENT
                    fillPaint.alpha = (255 * alpha).toInt()
                    canvas.drawRect(
                        rect.left + pad,
                        barTop,
                        rect.left + pad + (w - 2 * pad) * frac,
                        rect.bottom - pad * 0.55f,
                        fillPaint,
                    )
                }
            } else if (!hasAccess) {
                textPaint.color = TEXT_TERTIARY
                textPaint.alpha = (255 * alpha).toInt()
                textPaint.textSize = h * 0.060f
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                canvas.drawText("读取设备通知 → 允许", rect.centerX(), rect.bottom - pad * 0.9f, textPaint)
                textPaint.textAlign = Paint.Align.LEFT
            }
        }

        /** 授权状态每 3 秒问一次系统就够，切到设置页授完权回来最多差三秒。 */
        private fun hasAccess(context: Context): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (now - accessCheckedAt > 3_000L) {
                accessCheckedAt = now
                accessGranted = CardNotifyService.isGranted(context)
            }
            return accessGranted
        }

        /** 快照是每秒更新一次的，帧间按时间外推，秒数才不会「一秒一跳」。 */
        private fun extrapolatedPosition(np: MediaRemoteCenter.NowPlaying): Long {
            if (!np.isPlaying || np.durationMs <= 0L) return np.positionMs
            val extra = SystemClock.elapsedRealtime() - np.stampAt
            return (np.positionMs + extra).coerceIn(0L, np.durationMs)
        }

        private fun clock(ms: Long): String {
            val total = (ms / 1000L).coerceAtLeast(0L)
            return "%d:%02d".format(total / 60, total % 60)
        }

        // ------------------------------------------------------------------ 消息卡

        private fun drawMessage(canvas: Canvas, rect: RectF, msg: MessageStore.Msg?, alpha: Float, context: Context) {
            val w = rect.width()
            val h = rect.height()
            val pad = w * 0.075f

            if (msg == null) {
                textPaint.color = TEXT_TERTIARY
                textPaint.alpha = (255 * alpha * 0.9f).toInt()
                textPaint.textSize = h * 0.072f
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                canvas.drawText("暂无新消息", rect.centerX(), rect.centerY(), textPaint)
                textPaint.textAlign = Paint.Align.LEFT
                return
            }

            val iconSide = h * 0.105f
            val iconLeft = rect.left + pad
            val iconTop = rect.top + pad * 0.95f
            drawWechatIcon(canvas, RectF(iconLeft, iconTop, iconLeft + iconSide, iconTop + iconSide), alpha, context)

            // 发件人 + 时间（时间右对齐，不挤占发件人）
            val senderLeft = iconLeft + iconSide + pad * 0.5f
            val senderY = iconTop + iconSide * 0.66f
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = msg.at }
            val timeText = "%02d:%02d".format(
                cal.get(java.util.Calendar.HOUR_OF_DAY),
                cal.get(java.util.Calendar.MINUTE),
            )
            textPaint.color = TEXT_TERTIARY
            textPaint.alpha = (230 * alpha).toInt()
            textPaint.textSize = h * 0.055f
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            val timeWidth = textPaint.measureText(timeText)
            canvas.drawText(timeText, rect.right - pad - timeWidth, senderY, textPaint)

            drawEllipsized(
                canvas, msg.sender, senderLeft, senderY,
                rect.right - pad - timeWidth - senderLeft - pad * 0.3f,
                h * 0.075f, TEXT_PRIMARY, alpha, medium = true,
            )

            // 正文：最多 4 行，最后一行打点
            val bodyTop = iconTop + iconSide + h * 0.075f
            val lineHeight = h * 0.092f
            val maxLines = (((rect.bottom - pad * 0.9f - bodyTop) / lineHeight).toInt()).coerceIn(1, 5)
            textPaint.color = TEXT_SECONDARY
            textPaint.alpha = (245 * alpha).toInt()
            textPaint.textSize = h * 0.072f
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            val lines = wrap(msg.text.ifBlank { "（空消息）" }, textPaint, w - 2 * pad, maxLines)
            lines.forEachIndexed { index, line ->
                canvas.drawText(line, rect.left + pad, bodyTop + lineHeight * (index + 1), textPaint)
            }

            // 底部一行：现在翻到第几条。居中显示，短正文时正好把下半截填上，不至于空一大片
            val total = msgs.size
            if (total > 1) {
                val cursor = frame.cursor.coerceIn(0, total - 1)
                textPaint.color = TEXT_TERTIARY
                textPaint.alpha = (255 * alpha * 0.85f).toInt()
                textPaint.textSize = h * 0.055f
                textPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(
                    "第 ${cursor + 1} / $total 条",
                    rect.centerX(),
                    rect.bottom - pad * 0.85f,
                    textPaint,
                )
                textPaint.textAlign = Paint.Align.LEFT
            }
        }

        /** 微信图标：直接取系统里那个 App 的图标，比自己画一个像得多；取不到就画个绿圆角块。 */
        private fun drawWechatIcon(canvas: Canvas, dst: RectF, alpha: Float, context: Context) {
            val icon = wechatIcon(context)
            if (icon != null) {
                canvas.save()
                clipPath.set(dst)
                canvas.clipRect(dst)
                cropCenter(icon, dst)
                bitmapPaint.alpha = (255 * alpha).toInt()
                canvas.drawBitmap(icon, srcRect, dstRect, bitmapPaint)
                canvas.restore()
                return
            }
            fillPaint.color = 0xFF07C160.toInt()
            fillPaint.alpha = (255 * alpha).toInt()
            canvas.drawRoundRect(dst, dst.width() * 0.28f, dst.width() * 0.28f, fillPaint)
        }

        /** 等比铺满目标框（相当于 centerCrop）。 */
        private fun cropCenter(src: Bitmap, dst: RectF) {
            val srcRatio = src.width.toFloat() / src.height
            val dstRatio = dst.width() / dst.height()
            if (srcRatio > dstRatio) {
                val cropW = (src.height * dstRatio).toInt().coerceAtMost(src.width).coerceAtLeast(1)
                val left = (src.width - cropW) / 2
                srcRect.set(left, 0, left + cropW, src.height)
            } else {
                val cropH = (src.width / dstRatio).toInt().coerceAtMost(src.height).coerceAtLeast(1)
                val top = (src.height - cropH) / 2
                srcRect.set(0, top, src.width, top + cropH)
            }
            dstRect.set(dst)
        }

        // ------------------------------------------------------------------ 文字工具

        private fun drawEllipsized(
            canvas: Canvas,
            text: String,
            x: Float,
            baseline: Float,
            maxWidth: Float,
            textSize: Float,
            color: Int,
            alpha: Float,
            medium: Boolean,
            align: Paint.Align = Paint.Align.LEFT,
        ) {
            if (maxWidth <= 0f) return
            textPaint.color = color
            textPaint.alpha = (255 * alpha).toInt()
            textPaint.textSize = textSize
            textPaint.textAlign = align
            textPaint.typeface = Typeface.create(
                if (medium) "sans-serif-medium" else "sans-serif",
                Typeface.NORMAL,
            )
            canvas.drawText(ellipsize(text, textPaint, maxWidth), x, baseline, textPaint)
        }

        private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
            if (paint.measureText(text) <= maxWidth) return text
            val suffix = "…"
            val limit = maxWidth - paint.measureText(suffix)
            if (limit <= 0f) return ""
            var end = 1
            while (end < text.length && paint.measureText(text.substring(0, end + 1)) <= limit) end++
            return text.substring(0, end) + suffix
        }

        /** 按像素宽度折行，`maxLines` 行放不下时最后一行加省略号。 */
        private fun wrap(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
            val out = ArrayList<String>(maxLines)
            for (paragraph in text.split('\n')) {
                var line = StringBuilder()
                for (ch in paragraph) {
                    val candidate = line.toString() + ch
                    if (paint.measureText(candidate) > maxWidth && line.isNotEmpty()) {
                        out.add(line.toString())
                        line = StringBuilder().append(ch)
                        if (out.size == maxLines) break
                    } else {
                        line.append(ch)
                    }
                }
                if (out.size == maxLines) break
                if (line.isNotEmpty()) out.add(line.toString())
                if (out.size == maxLines) break
            }
            if (out.isEmpty()) return listOf("")
            if (out.size > maxLines) {
                out.subList(maxLines, out.size).clear()
            }
            // 超长：把最后一行截断补省略号
            val joined = out.joinToString("")
            if (joined.length < text.replace("\n", "").length && out.isNotEmpty()) {
                out[out.size - 1] = ellipsize(out[out.size - 1] + "…", paint, maxWidth)
            }
            return out
        }
    }
}
