package com.automatictools.app

internal const val RECRUIT_CODE = "smart_recruit"

internal fun isRecruitGame(packageName: String?) =
    packageName == "cn.yijwrk.zongheng" || packageName == "com.yd.webshell"

internal enum class Quality(val label: String) {
    BLUE("蓝"), PURPLE("紫"), ORANGE("橙"), RED("红")
}

internal enum class Payment(val label: String) { BLUE("蓝令"), GOLD("高级令"), DIAMOND("钻石") }

internal enum class Luck { NORMAL, TWO_LEFT, ONE_LEFT, UNKNOWN }

internal enum class Stock { EMPTY, LAST, MULTIPLE, UNKNOWN }
internal data class RefreshToken(val quality: Quality, val stock: Stock)

internal data class RecruitOptions(
    val target: Quality,
    val refresh: Quality,
    val diamonds: Boolean,
) {
    val modeLabel get() = if (target == Quality.RED) "只抽红色" else "红橙全抽"
    val summary get() = "$modeLabel · ${refresh.label}令刷新"

    fun wants(q: Quality) = q == Quality.RED || (target == Quality.ORANGE && q == Quality.ORANGE)
}

internal sealed interface Scene {
    data class Board(val cards: List<Quality>, val checked: Set<Int>, val payment: Payment, val luck: Luck) : Scene
    // Only ordinary, fully visible tokens are included. Never select advanced or named tokens.
    data class Dialog(val tokens: Map<Int, RefreshToken>, val selected: Int?, val preview: Quality?) : Scene
    object AbandonWarning : Scene
    object RefreshWarning : Scene
    object Curtain : Scene
    object Unknown : Scene
}

internal sealed class Move(val label: String, val x: Int, val y: Int) {
    class Draw(payment: Payment, single: Boolean = false, val forLuck: Boolean = false) :
        Move(when {
            forLuck -> "${payment.label}攒保底"
            single -> "${payment.label}只抽一次"
            else -> "用${payment.label}招募"
        }, 380, 1032)
    object Abandon : Move("放弃本轮", 146, 1030)
    object ConfirmAbandon : Move("确认放弃剩余橙卡", 506, 816)
    object Open : Move("打开刷新", 620, 1028)
    class Select(val slot: Int) : Move("选择刷新令", slot, 846)
    object Confirm : Move("立即刷新", 380, 946)
}

internal sealed interface Decision {
    data class Tap(val move: Move) : Decision
    data class Pause(val reason: String) : Decision
    data class Wait(val reason: String) : Decision
}

/** One outstanding gesture at a time. Repeated frames can never trigger a retry. */
internal class RecruitSession(val options: RecruitOptions) {
    private var previous: Scene? = null
    private var matches = 0
    private var pending: Move? = null
    private var before: Scene? = null
    private var lastLuckDraw: Luck? = null
    var draws = 0
        private set
    var rounds = 0
        private set

    // Require fresh frames after a pause, but keep pending gestures and confirmed totals.
    fun resetObservations() {
        previous = null
        matches = 0
    }

    fun observe(scene: Scene): Decision {
        matches = if (scene == previous) matches + 1 else 1
        previous = scene
        if (scene == Scene.Curtain) return Decision.Wait("等待帘幕拉开")
        if (scene == Scene.Unknown) return Decision.Wait("等待限时招募画面")
        if (matches < 3) return Decision.Wait("确认画面")
        if (scene == Scene.RefreshWarning) return Decision.Pause("刷新需手动确认")
        if (scene == Scene.AbandonWarning) {
            if (pending == Move.ConfirmAbandon) return Decision.Wait("等待换轮")
            val board = before as? Scene.Board
            if (pending != Move.Abandon || options.target != Quality.RED || board == null) {
                return Decision.Pause("请手动核对放弃提示")
            }
            val remaining = board.cards.filterIndexed { i, _ -> i !in board.checked }
            if (Quality.RED in remaining || Quality.ORANGE !in remaining) {
                return Decision.Pause("提示与剩余卡牌不符")
            }
            // The red cross only opened a prompt. Count the round once a fresh board arrives.
            pending = null
            return Decision.Tap(Move.ConfirmAbandon)
        }
        if (scene is Scene.Dialog && (pending == Move.Abandon || pending == Move.ConfirmAbandon)) {
            return Decision.Pause("出现道具弹窗，请核对")
        }
        if (pending == null && scene is Scene.Dialog) return Decision.Pause("请先退出刷新弹窗")
        if (pending is Move.Select && scene is Scene.Dialog &&
            scene.tokens.values.any { it.quality == options.refresh && it.stock == Stock.EMPTY }) {
            return exhausted()
        }
        if (!transitionComplete(scene)) return Decision.Wait("等待操作结果")

        val last = pending
        if (last is Move.Draw) draws++
        if (last == Move.Abandon || last == Move.ConfirmAbandon ||
            (last is Move.Draw && (before as Scene.Board).checked.size == 3)) rounds++
        pending = null
        if (last == Move.Confirm) {
            val dialog = before as Scene.Dialog
            if (dialog.tokens[dialog.selected]?.stock == Stock.LAST) return exhausted()
        }
        return when (scene) {
            is Scene.Board -> boardDecision(scene)
            is Scene.Dialog -> dialogDecision(scene, last)
            else -> Decision.Wait("等待画面")
        }
    }

    private fun transitionComplete(scene: Scene): Boolean {
        return when (val action = pending) {
            null -> scene is Scene.Board
            Move.Open -> scene is Scene.Dialog
            is Move.Select -> scene is Scene.Dialog && scene.selected == action.slot
            Move.Abandon, Move.ConfirmAbandon, Move.Confirm -> scene is Scene.Board && scene.checked.isEmpty()
            is Move.Draw -> {
                val old = before as Scene.Board
                if (scene !is Scene.Board) return false
                if (old.checked.size == 3) scene.checked.isEmpty()
                else scene.cards == old.cards && scene.checked.containsAll(old.checked) &&
                    scene.checked.size == old.checked.size + 1
            }
        }
    }

    private fun boardDecision(board: Scene.Board): Decision {
        val remaining = board.cards.indices.any { it !in board.checked && options.wants(board.cards[it]) }
        // With no red on the board, take one opening chance at orange, never a paid follow-up.
        val single = options.target == Quality.RED && board.checked.isEmpty() &&
            Quality.RED !in board.cards && Quality.ORANGE in board.cards
        val forLuck = !remaining && !single
        if (forLuck) {
            if (board.checked.isNotEmpty()) return Decision.Tap(Move.Abandon)
            if (before is Scene.Dialog) return Decision.Pause("刷新后无目标，请核对")
            // Re-evaluate each new board. Never spend a second draw in the same round for luck.
            if (board.luck == Luck.UNKNOWN) return Decision.Pause("幸运值不明，请核对")
            if (lastLuckDraw == Luck.ONE_LEFT || lastLuckDraw == Luck.TWO_LEFT && board.luck != Luck.ONE_LEFT) {
                return Decision.Pause("保底进度异常，请核对")
            }
            if (board.luck == Luck.NORMAL) return Decision.Tap(Move.Open)
        }
        if ((single || forLuck) && board.payment == Payment.GOLD) return Decision.Pause("首抽消耗不符")
        if (board.payment == Payment.DIAMOND && !options.diamonds) return Decision.Pause("未允许使用钻石")
        return Decision.Tap(Move.Draw(board.payment, single, forLuck))
    }

    private fun exhausted() = Decision.Pause("${options.refresh.label}色刷新令已耗尽")

    private fun dialogDecision(dialog: Scene.Dialog, last: Move?): Decision {
        val (slot, token) = dialog.tokens.entries.singleOrNull { it.value.quality == options.refresh }
            ?: return Decision.Pause("${options.refresh.label}令已用完或未识别")
        when (token.stock) {
            Stock.EMPTY -> return exhausted()
            Stock.UNKNOWN -> return Decision.Pause("无法确认${options.refresh.label}令余量")
            Stock.LAST, Stock.MULTIPLE -> Unit
        }
        if (dialog.selected != slot && last == Move.Open) return Decision.Tap(Move.Select(slot))
        if (dialog.selected != slot || dialog.preview != options.refresh) return Decision.Pause("请核对刷新令及预览")
        return Decision.Tap(Move.Confirm)
    }

    fun sent(action: Move) {
        check(pending == null)
        before = previous
        if (action is Move.Draw) lastLuckDraw = if (action.forLuck) (before as Scene.Board).luck else null
        pending = action
        matches = 0
    }
}
