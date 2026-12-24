package com.automatictools.app

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.ByteBuffer
import javax.imageio.ImageIO

private val red = RecruitOptions(Quality.RED, Quality.RED, false)
private val orange = red.copy(target = Quality.ORANGE)
private val mixed = listOf(Quality.RED, Quality.ORANGE, Quality.ORANGE, Quality.BLUE)
private val redToken = RefreshToken(Quality.RED, Stock.MULTIPLE)
private val orangeToken = RefreshToken(Quality.ORANGE, Stock.MULTIPLE)

private fun board(vararg checks: Int) = Scene.Board(mixed, checks.toSet(),
    if (checks.isEmpty()) Payment.BLUE else Payment.GOLD, Luck.NORMAL)

private fun RecruitSession.stable(scene: Scene): Decision {
    repeat(2) { check(observe(scene) is Decision.Wait) }
    return observe(scene)
}

private fun RecruitSession.act(scene: Scene): Move {
    val action = (stable(scene) as Decision.Tap).move
    sent(action)
    repeat(5) { check(observe(scene) is Decision.Wait) }
    return action
}

private fun warnings() {
    val warning = Scene.AbandonWarning
    // Mixed board, red first. Repeated warning frames never repeat the confirm.
    val session = RecruitSession(red)
    check(session.act(board()) is Move.Draw)
    check(session.act(board(0)) == Move.Abandon)
    check(session.act(warning) == Move.ConfirmAbandon)
    check(session.draws == 1 && session.rounds == 0)
    session.resetObservations()
    check(session.stable(warning) is Decision.Wait)
    check(session.stable(Scene.Curtain) is Decision.Wait)
    check(session.act(board()) is Move.Draw)
    check(session.rounds == 1)

    // Missed the single orange chance. The same warning is expected after the cross.
    val missed = board(3).copy(cards = listOf(Quality.BLUE, Quality.ORANGE, Quality.BLUE, Quality.PURPLE))
    val single = RecruitSession(red)
    check(single.act(missed) == Move.Abandon)
    check(single.act(warning) == Move.ConfirmAbandon)
    check(RecruitSession(red).stable(warning) is Decision.Pause)
    val redLeft = RecruitSession(red)
    check(redLeft.act(board(1)) is Move.Draw)
    check(redLeft.stable(warning) is Decision.Pause)
    for (options in listOf(red, orange)) {
        val allTaken = RecruitSession(options)
        check(allTaken.act(board(0, 1, 2)) == Move.Abandon)
        check(allTaken.stable(warning) is Decision.Pause)
    }
    val refresh = RecruitSession(red)
    check(refresh.act(board().copy(cards = List(4) { Quality.BLUE })) == Move.Open)
    check(refresh.act(Scene.Dialog(mapOf(298 to redToken), 298, Quality.RED)) == Move.Confirm)
    check(refresh.stable(warning) is Decision.Pause)
}

private fun luckRules() {
    val empty = board().copy(cards = List(4) { Quality.PURPLE })
    val two = empty.copy(luck = Luck.TWO_LEFT)
    val one = empty.copy(luck = Luck.ONE_LEFT)
    val after = empty.copy(checked = setOf(1), payment = Payment.GOLD)
    for (options in listOf(orange.copy(refresh = Quality.ORANGE), red)) {
        for (start in listOf(two, one)) {
            val s = RecruitSession(options)
            if (start == two) {
                check((s.act(two) as Move.Draw).forLuck)
                s.resetObservations()
                check(s.stable(two) is Decision.Wait)
                check(s.act(after.copy(luck = Luck.ONE_LEFT)) == Move.Abandon)
                check(s.stable(Scene.Curtain) is Decision.Wait)
            }
            check((s.act(one) as Move.Draw).forLuck)
            check(s.act(after) == Move.Abandon)
            check(s.stable(Scene.Curtain) is Decision.Wait)
            check(!(s.act(board()) as Move.Draw).forLuck)
            check(s.draws == (if (start == two) 2 else 1) && s.rounds == s.draws)
        }
        val early = RecruitSession(options)
        check(early.act(two) is Move.Draw)
        check(early.act(after) == Move.Abandon)
        check(!(early.act(board().copy(luck = Luck.ONE_LEFT)) as Move.Draw).forLuck)
        check(early.act(board(1)) is Move.Draw)
        for (start in listOf(one, two)) {
            val stuck = RecruitSession(options)
            check(stuck.act(start) is Move.Draw)
            check(stuck.act(after) == Move.Abandon)
            check(stuck.stable(start) is Decision.Pause)
            check(RecruitSession(options).stable(start.copy(payment = Payment.GOLD)) is Decision.Pause)
            val diamond = start.copy(payment = Payment.DIAMOND)
            check(RecruitSession(options).stable(diamond) is Decision.Pause)
            check((RecruitSession(options.copy(diamonds = true)).act(diamond) as Move.Draw).forLuck)
        }
        check(RecruitSession(options).stable(empty.copy(luck = Luck.UNKNOWN)) is Decision.Pause)
        check(RecruitSession(options).act(empty) == Move.Open)
    }
}

private fun rules() {
    luckRules()
    warnings()
    val orangeOnly = board().copy(cards = listOf(Quality.ORANGE, Quality.BLUE, Quality.PURPLE, Quality.BLUE))
    val both = RecruitSession(orange.copy(refresh = Quality.ORANGE))
    check(both.options.summary == "红橙全抽 · 橙令刷新")
    check(both.act(orangeOnly) is Move.Draw)
    val redOnly = RecruitSession(both.options.copy(target = Quality.RED))
    check(redOnly.options.summary == "只抽红色 · 橙令刷新")
    for (hit in 0..3) {
        val oneShot = RecruitSession(red)
        check(oneShot.act(orangeOnly) is Move.Draw)
        check(oneShot.act(orangeOnly.copy(checked = setOf(hit), payment = Payment.GOLD)) == Move.Abandon)
        check(oneShot.act(board()) is Move.Draw)
        check(oneShot.draws == 1 && oneShot.rounds == 1)
    }
    val twoOrange = orangeOnly.copy(cards = listOf(Quality.ORANGE, Quality.ORANGE, Quality.BLUE, Quality.PURPLE))
    check(redOnly.act(twoOrange) is Move.Draw)
    val firstHit = twoOrange.copy(checked = setOf(0), payment = Payment.GOLD)
    check(redOnly.act(firstHit) == Move.Abandon)
    check(RecruitSession(orange).act(firstHit) is Move.Draw)
    val diamondOrange = orangeOnly.copy(payment = Payment.DIAMOND)
    check(RecruitSession(red).stable(diamondOrange) is Decision.Pause)
    check(RecruitSession(red.copy(diamonds = true)).act(diamondOrange) is Move.Draw)
    check(RecruitSession(red).stable(orangeOnly.copy(payment = Payment.GOLD)) is Decision.Pause)
    val chaseRed = RecruitSession(redOnly.options.copy(refresh = Quality.RED))
    check(chaseRed.options.summary == "只抽红色 · 红令刷新")
    check(chaseRed.act(board(0)) == Move.Abandon)
    check(isRecruitGame("cn.yijwrk.zongheng"))
    check(isRecruitGame("com.yd.webshell"))
    val blank = readRecruitFrame(1080, 1920) { _, _ -> 0xff000000.toInt() }
    check(blank.scene == Scene.Unknown && blank.issue?.contains("黑屏") == true)
    for (pkg in listOf(null, "cn.yijwrk.zongheng.other", "com.automatictools.app", "com.android.settings")) {
        check(!isRecruitGame(pkg))
    }
    check(RecruitSession(red).act(board(0)) == Move.Abandon)
    check(RecruitSession(red).act(board(1)) is Move.Draw)
    val paused = RecruitSession(red)
    repeat(2) { check(paused.observe(board()) is Decision.Wait) }
    paused.resetObservations()
    check(paused.act(board()) is Move.Draw)
    paused.resetObservations()
    check(paused.stable(board()) is Decision.Wait)
    repeat(2) { check(paused.observe(board(0)) is Decision.Wait) }
    paused.resetObservations()
    check(paused.act(board(0)) == Move.Abandon)
    paused.resetObservations()
    check(paused.draws == 1 && paused.rounds == 0)
    check(paused.stable(board(0)) is Decision.Wait)
    check(paused.act(board()) is Move.Draw)
    paused.resetObservations()
    check(paused.draws == 1 && paused.rounds == 1)
    for (order in listOf(listOf(0, 2, 1), listOf(2, 1, 0))) {
        val session = RecruitSession(orange)
        check(session.act(board()) is Move.Draw)
        for (i in 1..2) check(session.act(board(*order.take(i).toIntArray())) is Move.Draw)
        check(session.act(board(0, 1, 2)) == Move.Abandon)
        check(session.stable(Scene.Curtain) is Decision.Wait)
        check(session.act(board()) is Move.Draw)
        check(session.rounds == 1 && session.draws == 3)
    }
    val fourth = RecruitSession(orange)
    check(fourth.act(board(0, 1, 3)) is Move.Draw)
    check(fourth.stable(Scene.Unknown) is Decision.Wait)
    check(fourth.act(board()) is Move.Draw)
    check(fourth.rounds == 1)
    val diamond = board().copy(payment = Payment.DIAMOND)
    check(RecruitSession(red).stable(diamond) is Decision.Pause)
    check(RecruitSession(red.copy(diamonds = true)).act(diamond) is Move.Draw)

    val empty = board().copy(cards = List(4) { Quality.BLUE })
    val dialog = Scene.Dialog(mapOf(298 to redToken, 394 to orangeToken), 298, Quality.RED)
    for (stock in listOf(Stock.EMPTY, Stock.UNKNOWN)) {
        val blocked = dialog.copy(tokens = dialog.tokens + (298 to redToken.copy(stock = stock)))
        for (selected in listOf(298, 394)) {
            val s = RecruitSession(red)
            check(s.act(empty) == Move.Open)
            check(s.stable(blocked.copy(selected = selected)) is Decision.Pause)
        }
    }
    val last = RecruitSession(red)
    val selecting = RecruitSession(red)
    check(selecting.act(empty) == Move.Open)
    val otherSelected = dialog.copy(selected = 394, preview = Quality.ORANGE)
    check(selecting.act(otherSelected) is Move.Select)
    check(selecting.stable(otherSelected.copy(tokens = mapOf(298 to redToken.copy(stock = Stock.EMPTY)))) ==
        Decision.Pause("红色刷新令已耗尽"))
    check(last.act(empty) == Move.Open)
    val lastToken = dialog.copy(tokens = mapOf(298 to redToken.copy(stock = Stock.LAST)))
    check(last.act(lastToken) == Move.Confirm)
    check(last.stable(Scene.Curtain) is Decision.Wait)
    check(last.stable(board()) == Decision.Pause("红色刷新令已耗尽"))
    val orangeRefresh = RecruitSession(red.copy(refresh = Quality.ORANGE))
    check(orangeRefresh.act(empty) == Move.Open)
    check(orangeRefresh.act(otherSelected) == Move.Confirm)
    check(orangeRefresh.act(orangeOnly) is Move.Draw)
    check(orangeRefresh.act(orangeOnly.copy(checked = setOf(3), payment = Payment.GOLD)) == Move.Abandon)
    val refresh = RecruitSession(orange.copy(refresh = Quality.ORANGE))
    check(refresh.act(empty) == Move.Open)
    check(refresh.act(dialog) is Move.Select)
    refresh.resetObservations()
    check(refresh.stable(dialog) is Decision.Wait)
    check(refresh.act(dialog.copy(selected = 394, preview = Quality.ORANGE)) == Move.Confirm)
    check(refresh.stable(Scene.Curtain) is Decision.Wait)
    check(refresh.act(board()) is Move.Draw)
    check(RecruitSession(red).stable(dialog) is Decision.Pause)
    for (bad in listOf(dialog.copy(tokens = emptyMap()), dialog.copy(preview = null))) {
        val session = RecruitSession(red)
        check(session.act(empty) == Move.Open)
        check(session.stable(bad) is Decision.Pause)
    }
    val skipped = RecruitSession(red)
    check(skipped.act(board()) is Move.Draw)
    check(skipped.stable(board(0, 1)) is Decision.Wait)
    check(skipped.stable(board(1).copy(cards = mixed.reversed())) is Decision.Wait)
    println("Recruitment decisions OK")
}

// Optional PNGs in order: orange, missed orange, red dialog, red, missed red,
// red on third, curtain, rules (top and bottom), four purples, both Lü Meng frames,
// then the two-item refresh dialog before and after selecting the orange token, mode preview,
// then the "refresh" and "abandon" warnings, and the 56/60 board with a sidebar shortcut.
private fun replay(files: Array<String>) {
    val blue = Quality.BLUE
    val o = listOf(blue, blue, blue, Quality.ORANGE)
    val r = listOf(Quality.RED, Quality.PURPLE, blue, blue)
    val expected = listOf(
        board().copy(cards = o), board(0).copy(cards = o),
        Scene.Dialog(mapOf(298 to redToken), 298, Quality.RED),
        board().copy(cards = r), board(3).copy(cards = r), board(0, 2, 3).copy(cards = r),
        Scene.Curtain, Scene.Unknown, Scene.Unknown,
        board().copy(cards = List(4) { Quality.PURPLE }),
        board().copy(cards = listOf(Quality.ORANGE, Quality.PURPLE, Quality.PURPLE, Quality.PURPLE)),
        board().copy(cards = listOf(Quality.ORANGE, Quality.PURPLE, Quality.PURPLE, Quality.PURPLE)),
        Scene.Dialog(mapOf(430 to orangeToken), 334, null),
        Scene.Dialog(mapOf(430 to orangeToken), 430, Quality.ORANGE),
        board().copy(cards = List(4) { Quality.PURPLE }),
        Scene.RefreshWarning,
        Scene.AbandonWarning,
        board().copy(cards = List(4) { Quality.PURPLE }),
    )
    check(files.size in 9..expected.size)
    files.forEachIndexed { index, file ->
        val image = ImageIO.read(File(file))
        val yOffset = image.height - RecruitVision.HEIGHT
        fun pixel(x: Int, y: Int) = image.getRGB(x, yOffset + y)
        if (index == 16) {
            val refresh = ImageIO.read(File(files[15]))
            for (left in listOf(565, 595)) {
                val mixedVerb = readRecruitFrame(764, 1358) { x, y ->
                    if (x in left until left + 30 && y in 601..630) refresh.getRGB(x, y) else pixel(x, y)
                }
                check(mixedVerb.scene == Scene.Unknown) { "Mixed warning accepted: $mixedVerb" }
            }
        }
        if (index == 15 || index == 16) {
            // Same buttons and dialog shape, but missing text or a different key word.
            for (left in listOf(139, 229, 320, 450, 565)) {
                val other = readRecruitFrame(764, 1358) { x, y ->
                    if (x in left until left + 60 && y in 595..635) pixel(x, 550) else pixel(x, y)
                }
                check(other.scene == Scene.Unknown)
            }
            for (left in listOf(229, 477)) {
                val other = readRecruitFrame(764, 1358) { x, y ->
                    if (x in left until left + 60 && y in 795..830) pixel(left - 30, y) else pixel(x, y)
                }
                check(other.scene == Scene.Unknown)
            }
        }
        if (index == 13) {
            val initial = ImageIO.read(File(files[12]))
            fun dialog(itemsSelected: Boolean, singlePreview: Boolean): Scene.Dialog {
                return RecruitVision { x, y ->
                    val selected = if (y >= 800) itemsSelected else singlePreview
                    if (selected) pixel(x, y) else initial.getRGB(x, y)
                }.read() as Scene.Dialog
            }
            val noTargets = board().copy(cards = List(4) { Quality.PURPLE })
            val initialDialog = dialog(false, false)
            fun choose(): RecruitSession {
                val session = RecruitSession(orange.copy(refresh = Quality.ORANGE))
                check(session.act(noTargets) == Move.Open)
                val action = session.act(initialDialog)
                check(action is Move.Select && action.slot == 430)
                return session
            }
            check(choose().act(dialog(true, true)) == Move.Confirm)
            check(choose().stable(dialog(true, false)) is Decision.Pause)
            check(choose().stable(dialog(false, true)) is Decision.Wait)
            val redOnly = RecruitSession(red)
            check(redOnly.act(noTargets) == Move.Open)
            check(redOnly.stable(initialDialog) is Decision.Pause)
            check(RecruitSession(orange).stable(dialog(true, true)) is Decision.Pause)
        }
        if (index == 0) {
            // Simulate a diamond using the wallet icon, not an actual diamond-payment screen.
            val diamond = RecruitVision { x, y ->
                when {
                    x in 331..372 && y in 1014..1048 -> pixel(x - 331 + 348, y - 1014 + 22)
                    x in 310..390 && y in 1005..1057 -> 0xffff9900.toInt()
                    else -> pixel(x, y)
                }
            }.read()
            check(diamond == board().copy(cards = o, payment = Payment.DIAMOND)) { diamond }
            for ((left, top) in listOf(205 to 483, 535 to 753, 330 to 1005)) {
                val obscured = readRecruitFrame(764, 1358) { x, y ->
                    if (x in left..left + 70 && y in top..top + 52) 0 else pixel(x, y)
                }
                check(obscured.scene == Scene.Unknown && !obscured.issue.isNullOrBlank())
            }
        }
        if (index == 2) {
            val noPreview = RecruitVision { x, y ->
                if (x in 348..416 && y in 582..654) 0 else pixel(x, y)
            }.read()
            check(noPreview is Scene.Dialog && noPreview.preview == null)
        }
        for (width in listOf(764, 720, 1080, 540)) {
            val height = if (width == 764) 1358 else width * 16 / 9
            fun sample(sx: Int, sy: Int) = pixel(sx * 764 / width, sy * 1358 / height)
            if (index == 10 || index == 14) {
                // Extend each real bar with its own fill, leaving the adjacent reward icon in place.
                val limit = if (index == 10) 60 else 80
                for (left in 1..4) for (rounding in -1..1) for (dim in listOf(false, true)) {
                    val edge = 670 - (518 * left + limit / 2) / limit + rounding
                    val simulated = readRecruitFrame(width, height) { sx, sy ->
                        val x = sx * 764 / width
                        val y = sy * 1358 / height
                        val c = if (y in 924..941 && x in 460 until minOf(edge, 661)) pixel(270, y) else pixel(x, y)
                        fun channel(shift: Int) = ((c shr shift and 255) * 9 / 10) shl shift
                        if (dim) channel(16) or channel(8) or channel(0) else c
                    }.scene as Scene.Board
                    val luck = when (left) {
                        1 -> Luck.ONE_LEFT
                        2 -> Luck.TWO_LEFT
                        else -> Luck.NORMAL
                    }
                    check(simulated.luck == luck) { "Luck ${limit - left}/$limit edge $edge width $width dim $dim: $simulated" }
                    val action = RecruitSession(red).act(simulated.copy(cards = List(4) { Quality.PURPLE }))
                    check(if (left <= 2) action is Move.Draw && action.forLuck else action == Move.Open)
                }
                val obscured = readRecruitFrame(width, height) { x, y ->
                    if (x * 764 / width in 630..660 && y * 1358 / height in 923..942) 0 else sample(x, y)
                }.scene as Scene.Board
                check(obscured.luck == Luck.UNKNOWN)
            }
            if (index == 2) {
                // Reuse the zero in the real 40/1 and the one in /1 to simulate depleted stock.
                for (stock in listOf(Stock.EMPTY, Stock.LAST, Stock.UNKNOWN, Stock.MULTIPLE)) {
                    val altered = readRecruitFrame(width, height) { sx, sy ->
                        val x = sx * 764 / width
                        val y = sy * 1358 / height
                        val offset = x - 298
                        when {
                            y !in 868..884 || offset !in -24..16 -> pixel(x, y)
                            stock == Stock.EMPTY && offset >= 8 -> pixel(x, y)
                            stock == Stock.LAST && offset >= 10 -> pixel(x + 14, y)
                            stock == Stock.MULTIPLE -> pixel(394 + offset, y)
                            else -> 0
                        }
                    }.scene
                    check(altered is Scene.Dialog && altered.tokens[298]?.stock == stock) {
                        "Stock $stock at $width: $altered"
                    }
                }
            }
            if (index in 12..13) {
                // Keep the right icon in place but replace its price with the left "/2",
                // hide the price, or hide only the slash. None can authorize a refresh.
                for (change in listOf("two", "blank", "no slash")) {
                    val altered = readRecruitFrame(width, height) { sx, sy ->
                        val x = sx * 764 / width
                        val y = sy * 1358 / height
                        when {
                            y !in 868..884 || x !in 447..465 -> pixel(x, y)
                            change == "two" -> pixel(x - 96, y)
                            change == "no slash" && x >= 455 -> pixel(x, y)
                            else -> 0
                        }
                    }.scene
                    check(altered is Scene.Dialog && altered.tokens.isEmpty()) {
                        "Unsafe token accepted: $change at $width: $altered"
                    }
                }
            }
            val frame = readRecruitFrame(width, height, ::sample)
            val scene = frame.scene
            check(scene == expected[index]) { "image ${index + 1}, width $width: $frame" }
            val dim = readRecruitFrame(width, height) { x, y ->
                val c = sample(x, y)
                fun channel(shift: Int) = ((c shr shift and 255) * 9 / 10) shl shift
                channel(16) or channel(8) or channel(0)
            }
            check(dim.scene == expected[index]) { "dim image ${index + 1}, width $width: $dim" }
            val bordered = readRecruitFrame(width + 32, height + 60) { x, y ->
                if (x - 16 in 0 until width && y - 20 in 0 until height) sample(x - 16, y - 20) else 0
            }
            check(bordered.scene == expected[index]) { "bordered image ${index + 1}, width $width: $bordered" }
            if (scene is Scene.Board || scene is Scene.Dialog || scene == Scene.AbandonWarning) {
                check(bordered.area.x(380) == 16 + frame.area.x(380))
                check(bordered.area.y(1032) == 20 + frame.area.y(1032)) { "image $index ${bordered.area} vs ${frame.area}" }
            }
            if (index == 15) {
                val session = RecruitSession(red)
                check(session.act(board(0)) == Move.Abandon)
                check(session.stable(scene) is Decision.Pause)
            }
            if (index == 16) {
                val session = RecruitSession(red)
                check(session.act(board(0)) == Move.Abandon)
                val confirm = session.act(scene)
                check(confirm == Move.ConfirmAbandon)
                check(bordered.area.x(confirm.x) == 16 + frame.area.x(506))
                check(bordered.area.y(confirm.y) == 20 + frame.area.y(816))
                val missed = RecruitSession(red)
                check(missed.act(board(0).copy(cards = o)) == Move.Abandon)
                check(missed.act(scene) == Move.ConfirmAbandon)
                check(missed.stable(Scene.Curtain) is Decision.Wait)
                check(missed.act(board()) is Move.Draw && missed.rounds == 1)
            }
            if (index == 9 || index == 14 || index == 17) {
                check(RecruitSession(red).act(scene) == Move.Open)
                check(RecruitSession(orange).act(scene) == Move.Open)
            }
            if (index in 10..11 || index == 0) {
                check(RecruitSession(red).act(scene) is Move.Draw)
                check(RecruitSession(orange).act(scene) is Move.Draw)
            }
            if (index == 1) {
                check(RecruitSession(red).act(scene) == Move.Abandon)
                check(RecruitSession(orange).act(scene) is Move.Draw)
            }
        }
    }
    println("${files.size} screenshots × 4 resolutions × normal/dim/bordered OK")
}

private fun layoutChecks() {
    for (w in listOf(540, 720, 764, 1080)) {
        val h = if (w == 764) 1358 else w * 16 / 9
        val area = RecruitArea(16, 20, w, h)
        for (x in 0 until 764) check(area.x(x) == 16 + x * w / 764)
        for (y in 0 until 1358) {
            check(area.y(y) == 20 + y * h / 1358)
            check(area.boardY(y) == area.y(y))
        }
    }
    // A modal button can share a reference row with bottom-anchored controls.
    val screen = RecruitArea(0, 125, 1200, 2515)
    val dialog = RecruitFrame(screen, Scene.Dialog(emptyMap(), null, null), null)
    check(dialog.tapY(Move.Confirm) in 1826..1829)
    check(dialog.tapY(Move.Select(430)) in 1659..1662)
    check(dialog.copy(scene = Scene.AbandonWarning).tapY(Move.ConfirmAbandon) in 1610..1612)
    check(screen.boardY(946) == 1953)
}

// Pass the original phone screenshots without cropping the top black bar.
private fun replayPhone(files: List<String>) {
    check(files.isNotEmpty())
    val expected = board().copy(cards = List(4) { Quality.PURPLE })
    for (file in files) {
        val image = ImageIO.read(File(file))
        check(image.width == 1200 && image.height == 2640)
        for (width in listOf(1200, 1080, 720)) {
            val height = width * 2640 / 1200
            fun sample(x: Int, y: Int) = image.getRGB(x * 1200 / width, y * 2640 / height)
            val frame = readRecruitFrame(width, height, ::sample)
            check(frame.scene == expected && frame.issue == null) { "$file at $width: $frame" }
            val area = frame.area
            check(kotlin.math.abs(area.top - 125 * width / 1200) <= 2)
            check(area.height + area.top == height)
            for (options in listOf(red, orange)) {
                val session = RecruitSession(options)
                val move = session.act(frame.scene)
                check(move == Move.Open && session.draws == 0)
                check(area.x(move.x) * 1200 / width in 985..1010)
                check(frame.tapY(move) * 1200 / width in 2075..2105)
            }
            check(frame.tapY(Move.Draw(Payment.BLUE)) * 1200 / width in 2085..2110)
            check(area.boardY(930) * 1200 / width in 1915..1937)
            check(area.boardY(421) * 1200 / width in 944..966)
            check(area.boardY(691) * 1200 / width in 1390..1415)
        }
        for (rows in listOf(250..389, 1030..1120, 2020..2180)) {
            val hidden = readRecruitFrame(1200, 2640) { x, y ->
                if (y in rows) 0xff101827.toInt() else image.getRGB(x, y)
            }
            check(hidden.scene == Scene.Unknown && RecruitSession(red).stable(hidden.scene) is Decision.Wait)
        }
        val noBar = readRecruitFrame(1200, 2515) { x, y -> image.getRGB(x, y + 125) }
        check(noBar.scene == expected && noBar.area.top == 0)
    }
    println("${files.size} phone screenshots × 3 widths, occlusion and tap coordinates OK")
}

private fun scaledImage(source: BufferedImage, width: Int, height: Int): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val graphics = image.createGraphics()
    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    graphics.drawImage(source, 0, 0, width, height, null)
    graphics.dispose()
    return image
}

private fun replayAnnouncement(file: String) {
    val original = ImageIO.read(File(file))
    val options = RecruitOptions(Quality.ORANGE, Quality.RED, diamonds = true)
    val expected = board(0, 3).copy(
        cards = listOf(Quality.PURPLE, Quality.PURPLE, Quality.ORANGE, Quality.PURPLE),
        luck = Luck.TWO_LEFT,
    )
    for (w in listOf(432, 540, 720, 864, 1080, 1440)) {
        val h = w * 16 / 9
        val image = scaledImage(original, w, h)
        val frame = readRecruitFrame(w, h, image::getRGB)
        check(frame.scene == expected) { "Announcement at $w: $frame" }
        val session = RecruitSession(options)
        val move = session.act(frame.scene)
        check(move is Move.Draw && !move.forLuck && move.label == "用高级令招募")
        check(session.act(expected.copy(checked = setOf(0, 2, 3))) == Move.Abandon)
        check(RecruitSession(red).act(frame.scene) == Move.Abandon)
        // The strip alone cannot authorize a tap. Hide each independent anchor.
        for ((xs, ys) in listOf(
            0..763 to 100..138, 431..580 to 1130..1200, 180..330 to 1130..1200,
            260..500 to 990..1075, 588..658 to 990..1060, 325..395 to 1000..1060,
            150..188 to 750..790, 110..180 to 990..1060,
        )) {
            val hidden = readRecruitFrame(w, h) { x, y ->
                if (x * 764 / w in xs && y * 1358 / h in ys) 0xff101827.toInt() else image.getRGB(x, y)
            }
            check(hidden.scene == Scene.Unknown) { "Occluded $xs/$ys at $w: $hidden" }
            check(RecruitSession(options).stable(hidden.scene) is Decision.Wait)
        }
    }
    println("MuMu announcement: 6 widths, paid draw, both modes and occlusion checks OK")
}

private fun replayRecovery(frame: RecruitFrame) {
    val cards = listOf(Quality.RED, Quality.PURPLE, Quality.PURPLE, Quality.PURPLE)
    val result = board(0, 2, 3).copy(cards = cards)
    check(frame.scene == result && !frame.black) { frame }
    val start = board().copy(cards = cards)
    val second = board(2).copy(cards = cards)
    val third = board(2, 3).copy(cards = cards)
    val session = RecruitSession(orange.copy(diamonds = true))
    // 11 two-draw rounds and 32 three-draw rounds, followed by one interrupted draw.
    repeat(43) { index ->
        val early = index < 11
        check(session.act(start) is Move.Draw)
        check(session.act(second) is Move.Draw)
        if (!early) check(session.act(third) is Move.Draw)
        check(session.act(if (early) board(0, 2).copy(cards = cards) else result) == Move.Abandon)
    }
    check(session.act(start) is Move.Draw)
    check(session.rounds == 43 && session.draws == 118)
    check(session.act(second) is Move.Draw)
    check(session.act(third) is Move.Draw)
    repeat(2) { check(session.observe(result) is Decision.Wait) }
    repeat(2) {
        repeat(3) { check(session.observe(Scene.Unknown) is Decision.Wait) }
        session.resetObservations()
        // The old screen after recovery must not cause another paid tap.
        check(session.stable(third) is Decision.Wait)
        check(session.draws == 120 && session.rounds == 43)
    }
    check(session.act(frame.scene) == Move.Abandon)
    check(session.draws == 121 && session.rounds == 43)
    session.resetObservations()
    check(session.stable(frame.scene) is Decision.Wait)
    check(session.act(start) is Move.Draw)
    check(session.draws == 121 && session.rounds == 44)
}

// Pass the original MuMu four-purple board followed by the four-item refresh dialog.
private fun replayMuMu(files: List<String>) {
    check(files.size in 2..4)
    if (files.size >= 3) replayAnnouncement(files[2])
    val width = 720
    val height = 1280
    fun replay(path: String, stride: Int): RecruitFrame {
        val image = scaledImage(ImageIO.read(File(path)), width, height)
        val plane = ByteBuffer.allocateDirect(stride * height + 8)
        plane.position(8)
        for (y in 0 until height) for (x in 0 until width) {
            val rgb = image.getRGB(x, y)
            plane.putInt(8 + y * stride + x * 4, (rgb shl 8) or 255)
        }
        return readRgbaFrame(width, height, plane, stride, 4)
    }
    val black = readRgbaFrame(width, height, ByteBuffer.allocate(width * height * 4), width * 4, 4)
    check(black.black && black.scene == Scene.Unknown)
    for (stride in listOf(width * 4, width * 4 + 64)) {
        if (files.size == 4) replayRecovery(replay(files[3], stride))
        val board = replay(files[0], stride)
        val dialog = replay(files[1], stride)
        check(board.scene == board().copy(cards = List(4) { Quality.PURPLE }))
        check(dialog.scene == Scene.Dialog(mapOf(334 to orangeToken, 430 to redToken), 238, null)) { dialog }
        check(RecruitSession(red).stable(dialog.scene) is Decision.Pause)
        for ((quality, slot) in listOf(Quality.RED to 430, Quality.ORANGE to 334)) {
            val session = RecruitSession(red.copy(refresh = quality))
            check(session.act(board.scene) == Move.Open)
            repeat(2) { check(session.observe(dialog.scene) is Decision.Wait) }
            repeat(4) { check(session.observe(black.scene) is Decision.Wait) }
            check((session.act(dialog.scene) as Move.Select).slot == slot)
            check(session.draws == 0 && session.rounds == 0)
        }
    }
    println("MuMu RGBA, row padding, black frames and refresh selection OK")
}

fun main(args: Array<String>) {
    rules()
    layoutChecks()
    if (args.firstOrNull() == "--mumu") replayMuMu(args.drop(1))
    else if (args.firstOrNull() == "--phone") replayPhone(args.drop(1))
    else if (args.isNotEmpty()) replay(args)
}
