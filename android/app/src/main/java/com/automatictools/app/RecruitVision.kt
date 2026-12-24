package com.automatictools.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

// ImageReader may pad each row. Keep the physical width for both recognition and gestures.
internal fun readRgbaFrame(w: Int, h: Int, pixels: ByteBuffer, rowStride: Int, pixelStride: Int): RecruitFrame {
    require(w > 0 && h > 0 && pixelStride >= 4 && rowStride >= w * pixelStride)
    val rgba = pixels.slice().order(ByteOrder.BIG_ENDIAN)
    require(rgba.remaining() >= (h - 1) * rowStride + (w - 1) * pixelStride + 4)
    return readRecruitFrame(w, h) { x, y -> rgba.getInt(y * rowStride + x * pixelStride) ushr 8 }
}

/** Keep the same coordinate transform for sampling and gestures, including black borders. */
internal data class RecruitArea(val left: Int, val top: Int, val width: Int, val height: Int) {
    // On tall phones the game keeps a 720-unit wide playfield. The 764-unit
    // reference includes extra edges. Keep the original 16:9 mapping pixel exact.
    val tall = height > width * 1.8
    private val scale = minOf(width / 720.0, height.toDouble() / RecruitVision.HEIGHT)
    private val space = (height - scale * RecruitVision.HEIGHT).coerceAtLeast(0.0)

    fun x(value: Int): Int {
        if (!tall) return left + value * width / RecruitVision.WIDTH
        val local = width / 2.0 + (value - RecruitVision.WIDTH / 2) * scale
        return left + local.toInt().coerceIn(0, width - 1)
    }

    // Cards and modal dialogs stay centered, including the buttons inside dialogs.
    fun y(value: Int): Int = top + if (tall) (space / 2 + value * scale).toInt()
        else value * height / RecruitVision.HEIGHT

    fun boardY(value: Int): Int = when {
        !tall -> y(value)
        value < 250 -> top + (value * scale).toInt() // title
        value >= 900 -> top + (space + value * scale).toInt() // luck bar and controls
        else -> y(value)
    }
}

internal data class RecruitFrame(val area: RecruitArea, val scene: Scene, val issue: String?, val black: Boolean = false) {
    fun tapY(move: Move) = if (scene is Scene.Board) area.boardY(move.y) else area.y(move.y)
}

internal fun readRecruitFrame(w: Int, h: Int, pixel: (Int, Int) -> Int): RecruitFrame {
    val full = RecruitArea(0, 0, w, h)
    fun scan(area: RecruitArea): RecruitFrame {
        val modal = RecruitVision { x, y -> pixel(area.x(x), area.y(y)) }
        modal.readOverlay()?.let { return RecruitFrame(area, it, modal.issue) }
        val board = RecruitVision { x, y -> pixel(area.x(x), area.boardY(y)) }
        return RecruitFrame(area, board.readBoard(area.tall), board.issue)
    }
    fun dark(x: Int, y: Int) = pixel(x, y) and 0x00f0f0f0 == 0
    // Exclude the floating controls when checking for a blank capture.
    if ((3..9).all { row -> (1..9).all { col -> dark(w * col / 10, h * row / 10) } }) {
        return RecruitFrame(full, Scene.Unknown, "截图黑屏", black = true)
    }
    fun margin(size: Int, blank: (Int) -> Boolean): Int {
        val edge = (0..size / 8).firstOrNull { !blank(it) } ?: return 0
        return if (edge >= 4) edge else 0
    }
    fun row(y: Int) = (1..9).count { dark(w * it / 10, y) } >= 8
    fun col(x: Int) = (1..9).count { dark(x, h * it / 10) } >= 8
    val left = margin(w, ::col)
    val right = margin(w) { col(w - 1 - it) }
    val top = margin(h, ::row)
    val bottom = margin(h) { row(h - 1 - it) }
    val area = RecruitArea(left, top, w - left - right, h - top - bottom)
    if (area.width.toDouble() / area.height !in 0.40..0.60) return scan(full)
    return scan(area)
}

/** Coordinates refer to the game viewport, excluding emulator chrome. */
internal class RecruitVision(private val pixel: (Int, Int) -> Int) {
    var issue: String? = null
        private set

    private fun reject(reason: String): Scene {
        issue = reason
        return Scene.Unknown
    }

    private inline fun count(x: Int, y: Int, w: Int, h: Int, match: (Int, Int, Int) -> Boolean): Int {
        var n = 0
        for (j in y until y + h step 2) for (i in x until x + w step 2) {
            val c = pixel(i, j)
            if (match(c shr 16 and 255, c shr 8 and 255, c and 255)) n++
        }
        return n
    }

    private fun red(r: Int, g: Int, b: Int) = r > 45 && g * 2 < r && b * 3 < r * 2
    private fun amber(r: Int, g: Int, b: Int) = r > 45 && g * 2 > r && g < .94 * r && b < .6 * g
    private fun orange(r: Int, g: Int, b: Int) = r > 200 && g > .34 * r && g < .94 * r && b < .35 * r
    private fun white(r: Int, g: Int, b: Int) = minOf(r, g, b) > 185 && maxOf(r, g, b) - minOf(r, g, b) < 55
    private fun green(r: Int, g: Int, b: Int) = g > 160 && g > 1.6 * r && g > 1.5 * b

    fun read(): Scene = readOverlay() ?: readBoard()

    fun readOverlay(): Scene? {
        issue = null
        if (count(10, 420, 70, 220, ::red) > 2200 && count(684, 420, 70, 220, ::red) > 2200)
            return Scene.Curtain
        if (count(151, 778, 212, 75) { r, g, b -> r > 170 && g < .46 * r && b < .42 * r } > 2100 &&
            count(401, 778, 212, 75, ::orange) > 2100 &&
            count(126, 504, 500, 62, ::paper) > 6500 && count(126, 666, 500, 62, ::paper) > 6500) {
            return readWarning() ?: reject("未识别的确认提示")
        }
        if (count(274, 910, 212, 75, ::orange) > 1700 &&
            count(274, 910, 212, 75, ::white) > 140) return dialog()
        return null
    }

    // A scrolling announcement can cover the title. Require the strip across the
    // screen and the two distinct tab states before trusting the remaining banner.
    private fun announcementOverTitle(): Boolean {
        for (x in listOf(10, 292, 572)) {
            val strip = count(x, 103, 180, 32) { r, g, b ->
                b in 85..190 && b > r + 30 && b > g + 12 && g in 53..130
            }
            if (strip < 440) return false
        }
        val active = count(437, 1140, 137, 56) { r, g, b ->
            r > 200 && g > .45 * r && g < .94 * r && b < .52 * r
        }
        val inactive = count(188, 1140, 137, 56) { r, g, b ->
            b > 140 && b >= r && b >= g && b - g < 60
        }
        return active > 520 && inactive > 670 && count(437, 1140, 137, 56, ::white) > 240
    }

    fun readBoard(tall: Boolean = false): Scene {
        // Reject other screens, dimmed popups, and incomplete animation frames.
        // The phone samples have less saturated controls. Still require the text,
        // orange button, green disk and white arrows at their separate anchors.
        val banner = count(210, 85, 330, 60) { r, g, b ->
            r > 185 && g < (if (tall) .62 else .48) * r && b < .4 * r
        }
        val title = count(210, 85, 330, 60) { r, g, b -> r > 180 && g > .74 * r && b > .47 * r }
        if ((banner < 1300 || title < 240) && (banner < 400 || !announcementOverTitle())) {
            return reject("标题未匹配 $banner/$title")
        }
        val draw = count(260, 990, 242, 85) { r, g, b ->
            orange(r, g, b) || (tall && r > 200 && g > .45 * r && g < .94 * r && b < .49 * r)
        }
        if (draw < 2300) return reject("招募按钮未匹配 $draw")
        val refresh = count(591, 997, 60, 55) { r, g, b ->
            green(r, g, b) || (tall && g > 160 && g > 1.28 * r && g > 1.32 * b)
        }
        val arrows = count(591, 997, 60, 55, ::white)
        if (refresh < 110 || arrows < 55) return reject("刷新未匹配 $refresh/$arrows")

        val cards = mutableListOf<Quality>()
        val checked = mutableSetOf<Int>()
        for ((x, y) in positions) {
            // The shard under the pedestal keeps its hue even when the hero hides the glow.
            val slot = slotNames[cards.size]
            val quality = shard(x - 40, y + 62) ?: return reject("${slot}碎片颜色不明")
            val bright = count(x - 40, y + 62, 25, 30) { r, g, b -> maxOf(r, g, b) > 135 }
            val check = count(x - 30, y - 44, 60, 51, ::green)
            val tick = check > 135 && count(x + 8, y - 32, 14, 14, ::green) > 22 &&
                count(x - 14, y - 10, 14, 12, ::green) > 18
            if (tick && bright < 35) {
                checked.add(cards.size)
            } else if (bright < 90 || tick) {
                return reject("${slot}勾选不明 $bright/$check")
            } else if (!matchesGlow(x, y, quality)) {
                return reject("${slot}底座颜色冲突")
            }
            cards.add(quality)
        }
        val cross = count(118, 1001, 58, 55, ::white) > 90 && count(118, 1001, 58, 55, ::red) > 160
        if (checked.size == 4 || cross != checked.isNotEmpty()) return reject("红叉与勾选不符")
        val payment = payment(cross) ?: return reject("消耗图标不明")
        if ((payment == Payment.GOLD) != cross) return reject("消耗与轮次不符")
        return Scene.Board(cards, checked, payment, luck())
    }

    // The fill runs from x ≈ 152 to 670. The orange /60 and pink /80 bars have
    // different step widths. Sample halfway between steps, above the slanted reward icon.
    private fun luck(): Luck {
        fun filled(x: Int): Boolean? {
            var light = 0
            var dark = 0
            for (y in 928..931) {
                val c = pixel(x, y)
                val r = c shr 16 and 255
                val g = c shr 8 and 255
                val b = c and 255
                if (r > 165 && g in 73..195 && b in 70..180) light++
                if (r in 65..130 && g in 32..87 && b in 16..55) dark++
            }
            return when {
                light >= 3 -> true
                dark >= 3 -> false
                else -> null
            }
        }
        if (filled(649) == false && filled(654) == false) return Luck.NORMAL
        // On the lower half of the fill the green and blue channels swap order.
        val orange = count(632, 936, 8, 5) { r, g, b -> r > 185 && g > b + 22 && g < .62 * r }
        // On the scaled MuMu /80 bar the blue channel is only 7–10 above green.
        val pink = count(632, 936, 8, 5) { r, g, b -> r > 185 && b >= g + 7 && b < .47 * r }
        val threshold = when {
            orange >= 9 -> 649 // 57/60 ends at 644, 58/60 at 653
            pink >= 9 -> 654   // 77/80 ends at 651, 78/80 at 657
            else -> return Luck.UNKNOWN
        }
        val near = filled(threshold) ?: return Luck.UNKNOWN
        val last = filled(if (threshold == 649) 657 else 660) ?: return Luck.UNKNOWN
        return when {
            last && !near -> Luck.UNKNOWN
            last -> Luck.ONE_LEFT
            near -> Luck.TWO_LEFT
            else -> Luck.NORMAL
        }
    }

    // The two warnings have identical buttons and differ only in the final verb.
    private fun readWarning(): Scene? {
        fun match(dx: Int, dy: Int): Scene? {
            var total = 0
            var verb: Scene? = null
            for ((index, glyph) in warningGlyphs.withIndex()) {
                val button = index >= 16
                val left = dx + when {
                    index < 10 -> 139 + index * 30
                    index < 16 -> 445 + (index - 10) * 30 // comma after 招募
                    index < 18 -> 229 + (index - 16) * 30
                    else -> 477 + (index - 18) * 30
                }
                val top = dy + if (button) 798 else 601
                var error = 0
                val alternative = refreshVerb.getOrNull(index - 14)
                var refreshError = 0
                for (cell in glyph.indices) {
                    val x = left + cell % 5 * 6
                    val y = top + cell / 5 * 6
                    var ink = 0
                    for (j in y until y + 6) for (i in x until x + 6) {
                        val c = pixel(i, j)
                        val r = c shr 16 and 255
                        val g = c shr 8 and 255
                        val b = c and 255
                        val stroke = if (button) minOf(r, g, b) > 175
                            else r in 95..214 && g < .735 * r && b < .55 * r
                        if (stroke) ink++
                    }
                    val density = (ink + 2) / 4
                    error += kotlin.math.abs(density - (glyph[cell] - '0'))
                    if (alternative != null) refreshError += kotlin.math.abs(density - (alternative[cell] - '0'))
                }
                if (alternative != null) {
                    // Both characters must favor the same verb. Reject ambiguous or mixed text.
                    if (kotlin.math.abs(error - refreshError) < 6) return null
                    val candidate = if (error < refreshError) Scene.AbandonWarning else Scene.RefreshWarning
                    if (verb != null && candidate != verb) return null
                    verb = candidate
                    error = minOf(error, refreshError)
                }
                if (error > 41) return null
                total += error
            }
            return if (total <= 520) verb else null
        }
        // Allow subpixel rounding when the emulator scales the reference viewport.
        for (dy in listOf(0, 1, -1, 2)) for (dx in listOf(0, 1, -1, 2)) {
            match(dx, dy)?.let { return it }
        }
        return null
    }

    // Look at both sides of the pedestal. A weapon can hide one or both sides.
    private fun matchesGlow(x: Int, y: Int, quality: Quality): Boolean {
        fun glow(match: (Int, Int, Int) -> Boolean) =
            count(x - 61, y - 9, 24, 25, match) + count(x + 37, y - 9, 24, 25, match)
        val visible = when {
            glow { r, g, b -> b > 180 && r < 100 && g > 115 } > 80 -> Quality.BLUE
            glow { r, g, b -> b > 180 && r > 140 && g < 145 } > 80 -> Quality.PURPLE
            glow { r, g, b -> r > 240 && g > 100 && b < 80 } > 75 -> Quality.ORANGE
            glow { r, g, b -> r > 170 && g < 75 && b < 90 } > 80 -> Quality.RED
            else -> return true
        }
        return quality == visible
    }

    private fun shard(x: Int, y: Int): Quality? {
        fun votes(match: (Int, Int, Int) -> Boolean) = count(x, y, 25, 30, match)
        return when {
            votes(::red) > 110 -> Quality.RED
            votes(::amber) > 110 -> Quality.ORANGE
            votes { r, g, b -> b > 45 && r * 1.7 < b && g > .25 * b } > 110 -> Quality.BLUE
            votes { r, g, b -> minOf(r, b) > 45 && g < .55 * minOf(r, b) && r > .6 * b && r < 1.6 * b } > 110 -> Quality.PURPLE
            else -> null
        }
    }

    private fun payment(hasCross: Boolean): Payment? {
        val blue = count(310, 1005, 80, 52) { r, _, b -> b > 120 && r * 1.8 < b }
        val pale = count(342, 1008, 47, 48) { r, g, b -> b > 148 && g > 125 && r > 116 }
        val deepBlue = count(310, 1005, 80, 52) { r, g, b -> r < 100 && b > 140 && g < .61 * b }
        return when {
            blue > 55 && pale > 95 && deepBlue < 42 -> Payment.BLUE
            blue > 100 && pale < 80 && deepBlue > 55 -> Payment.DIAMOND
            blue < 10 && hasCross -> {
                val outline = count(327, 1005, 65, 52, ::red)
                // Downsampling softens the red outline. Also verify the light gold emblem.
                if (outline > 85 || (outline >= 60 && count(327, 1005, 65, 52) { r, g, b ->
                    r > 215 && g > 175 && b in 111..194
                } >= 50)) Payment.GOLD else null
            }
            else -> null
        }
    }

    private fun paper(r: Int, g: Int, b: Int) = r > 170 && g > 140 && b in 91..204 && r > 1.25 * b

    private fun singlePreview(): Quality? {
        // The two-currency refresh also has an orange question mark in the middle.
        // Both adjacent cards must have disappeared before confirming a guaranteed refresh.
        if (count(181, 575, 82, 80, ::paper) < 1400 || count(501, 575, 82, 80, ::paper) < 1400) return null
        val question = count(348, 582, 68, 72, ::white) in 42..145 &&
            count(362, 594, 40, 14, ::white) >= 22 &&
            count(378, 608, 21, 16, ::white) >= 15 &&
            count(353, 605, 15, 45, ::white) < 8 && count(400, 605, 15, 45, ::white) < 8
        if (!question) return null
        fun rim(match: (Int, Int, Int) -> Boolean) =
            count(322, 580, 10, 72, match) + count(432, 580, 10, 72, match)
        return when {
            rim { r, g, b -> r > 145 && g < .2 * r && b < .4 * r } > 160 -> Quality.RED
            rim { r, g, b -> r > 145 && g > .25 * r && g < .7 * r && b < .2 * r } > 160 -> Quality.ORANGE
            else -> null
        }
    }

    // Locate each whole icon by the gaps in the paper background. The game centers short rows.
    private fun itemCenters(): List<Int> {
        val spans = mutableListOf<IntRange>()
        for (x in 148..620 step 2) {
            if (count(x, 820, 1, 44, ::paper) >= 12) continue
            val last = spans.lastOrNull()
            if (last == null || x - last.last > 6) spans.add(x..x)
            else spans[spans.lastIndex] = last.first..x
        }
        val visible = spans.filter { it.last - it.first in 68..84 }
        if (visible.isEmpty()) return emptyList()
        val first = if (visible.first().first in 160..168) 202 else 382 - 48 * (visible.size - 1)
        return visible.mapIndexed { i, span ->
            val center = first + 96 * i
            if (kotlin.math.abs((span.first + span.last) / 2 - center) > 4) return emptyList()
            center
        }
    }

    private fun ink(x: Int, y: Int): Boolean {
        val c = pixel(x, y)
        val r = c shr 16 and 255
        val g = c shr 8 and 255
        val b = c and 255
        return minOf(r, g, b) > 145 && maxOf(r, g, b) - minOf(r, g, b) < 55
    }

    // Read the right-aligned "/1" independently of the inventory count and icon hue.
    // Require the slash and a continuous vertical stem with no lower-left foot (as in 2).
    private fun unitCost(cx: Int): Boolean {
        for (stem in cx + 27..cx + 32) {
            if ((871..880).count { ink(stem, it) } < 8) continue
            if ((877..880).count { ink(stem - 4, it) || ink(stem - 3, it) } > 1) continue
            val upper = (871..874).count { y -> (stem - 9..stem - 5).any { ink(it, y) } }
            val lower = (877..880).count { y -> (stem - 12..stem - 8).any { ink(it, y) } }
            if (upper >= 3 && lower >= 3) return true
        }
        return false
    }

    // Only the numerator matters here. A trailing zero in e.g. 40/1 is not an empty stack.
    private fun stock(cx: Int): Stock {
        fun column(dx: Int, rows: IntRange = 870..881) = rows.count { ink(cx + dx, it) }
        val leading = (-18..6).sumOf { column(it) }
        val digit = (8..17).filter { column(it) >= 3 }
        if (digit.sumOf { column(it) } < 16) return Stock.UNKNOWN
        if (leading >= 15) return Stock.MULTIPLE
        if (leading > 3) return Stock.UNKNOWN

        // The single 1 has a narrow upright stem. Zero has two sides and a hollow center.
        val stems = digit.filter { column(it) >= 9 }
        if (digit.size <= 5 && stems.any { it in 12..17 } &&
            (8..11).sumOf { column(it, 874..880) } <= 2) return Stock.LAST
        val hollow = (10..15).any { mid ->
            column(mid, 873..878) <= 1 &&
                (8 until mid).any { column(it, 873..878) >= 5 } &&
                (mid + 1..17).any { column(it, 873..878) >= 5 } &&
                column(mid, 870..872) > 0 && column(mid, 879..881) > 0
        }
        if (hollow) return Stock.EMPTY
        if (digit.size < 6 || (11..14).sumOf { column(it, 874..877) } < 3) return Stock.UNKNOWN
        return Stock.MULTIPLE
    }

    private fun tokenQuality(cx: Int, checked: Boolean): Quality? {
        if (!unitCost(cx)) return null
        // Named tokens also cost one. Exclude the vertical 指定 ribbon.
        if (count(cx - 34, 817, 22, 46) { r, g, b -> minOf(r, g, b) > 62 && minOf(g, b) > .60 * r } > 10) return null
        // The check covers the small question mark once selected.
        if (!checked) {
            fun light(x: Int, y: Int, w: Int, h: Int) = count(cx + x, y, w, h) { _, g, _ -> g > 125 }
            if (light(-3, 843, 10, 4) < 4 || light(4, 846, 6, 6) < 4 ||
                light(-3, 853, 8, 4) < 3 || light(-10, 842, 6, 14) > 9) return null
            // A faction glyph can match all three bright strokes after scaling. The
            // question mark has a dark gap just inside the curve, even at 432 px.
            val gap = (847..851).sumOf { y -> (cx - 1..cx + 2).sumOf { x -> pixel(x, y) shr 8 and 255 } }
            if (gap > 125 * 20) return null
        }
        fun edges(match: (Int, Int, Int) -> Boolean) =
            count(cx - 32, 817, 10, 42, match) + count(cx + 24, 817, 10, 42, match)
        return when {
            edges { r, g, b -> r > 50 && g < .32 * r && b > .1 * r && b < .5 * r } > 110 -> Quality.RED
            edges { r, g, b -> r > 50 && g > .29 * r && g < .68 * r && b < .18 * r } > 110 -> Quality.ORANGE
            else -> null
        }
    }

    private fun dialog(): Scene {
        val tokens = mutableMapOf<Int, RefreshToken>()
        var selected: Int? = null
        val centers = itemCenters()
        if (centers.isEmpty()) return reject("刷新道具位置不明")
        for (center in centers) {
            val checked = count(center - 30, 812, 60, 70, ::green) > 105
            if (checked) {
                if (selected != null) return reject("刷新令勾选不明")
                selected = center
            }
            if (center == centers.first()) continue
            tokenQuality(center, checked)?.let { tokens[center] = RefreshToken(it, stock(center)) }
        }
        return Scene.Dialog(tokens, selected, singlePreview())
    }

    companion object {
        const val WIDTH = 764
        const val HEIGHT = 1358
        // Ink density (0..9) in a 5 × 5 grid per character, sampled from the dialog.
        private val warningGlyphs = listOf(
            "1666052551625253430525063", // 仍
            "2453217542586720746204061", // 有
            "4464418882299934666643344", // 高
            "0667006470343435262445554", // 品
            "2565236754486645554445234", // 质
            "4646315661446542585244044", // 英
            "2446056974566736777423644", // 雄
            "1252023631579742566230403", // 未
            "2266565525566744252451643", // 招
            "4646339992476736878524240", // 募
            "1645228673477660654343644", // 是
            "3465404852346340623306452", // 否
            "3545234875676764767623344", // 确
            "1405023060161700856204404", // 认
            "1524046667266734438145625", // 放
            "3464428582284732737342040", // 弃
            "3442136466363544656212544", // 取
            "2334321665128660474531424", // 消
            "2425204676377771676604546", // 确
            "0404012040260600537304614", // 认
        )
        private val refreshVerb = listOf(
            "3452545646487465872634334", // 刷
            "3645446653587665783414414", // 新
        )
        private val slotNames = listOf("左上", "右上", "左下", "右下")
        private val positions = listOf(245 to 421, 516 to 421, 200 to 691, 575 to 691)
    }
}
