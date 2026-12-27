package com.slalglel.citadelsweeperwear

import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

enum class Difficulty(
    val id: String,
    val label: String,
    val tier: String,
    val rows: Int,
    val cols: Int,
    val mines: Int
) {
    OUTPOST("outpost", "마을 초소", "5×5", 5, 5, 4),
    WATCHTOWER("watchtower", "기사단 망루", "6×6", 6, 6, 6),
    CITADEL("citadel", "용의 성채", "7×7", 7, 7, 9),
    CRYPT("crypt", "마왕 지하성", "8×8", 8, 8, 13);

    companion object {
        fun fromId(id: String?): Difficulty = entries.firstOrNull { it.id == id } ?: OUTPOST
    }
}

enum class GameMode(val id: String, val label: String) {
    PALADIN("paladin", "성기사"),
    CLASSIC("classic", "클래식");

    companion object {
        fun fromId(id: String?): GameMode = entries.firstOrNull { it.id == id } ?: PALADIN
    }
}

enum class CellState { HIDDEN, REVEALED, FLAGGED }
enum class GamePhase { READY, PLAYING, WON, LOST }
enum class ToolMode { REVEAL, FLAG }

data class Cell(
    val row: Int,
    val col: Int,
    var isMine: Boolean = false,
    var adjacentMines: Int = 0,
    var state: CellState = CellState.HIDDEN,
    var exploded: Boolean = false,
    var shieldDefused: Boolean = false,
    var wrongFlag: Boolean = false
)

data class MoveResult(
    val changed: Boolean = false,
    val clearedCount: Int = 0,
    val shieldTriggered: Boolean = false,
    val detonated: Boolean = false,
    val won: Boolean = false,
    val flagged: Boolean = false,
    val unflagged: Boolean = false
)

/**
 * Circular viewport geometry helper guaranteeing a square board fits inside a round watch screen.
 */
data class CircularBoardMetrics(
    val boardLeft: Float,
    val boardTop: Float,
    val boardSize: Float,
    val cellSize: Float,
    val gapSize: Float
)

object WatchGeometry {
    /**
     * Computes maximum centered board square inside the chord left between top HUD and bottom controls.
     * Ensures all four corners stay strictly inside circle radius * safeRadiusFactor.
     */
    fun computeBoardMetrics(
        screenWidth: Int,
        screenHeight: Int,
        gridCount: Int,
        topReserveRatio: Float = 0.20f,
        bottomReserveRatio: Float = 0.20f,
        safeRadiusFactor: Float = 0.94f
    ): CircularBoardMetrics {
        val diameter = min(screenWidth, screenHeight).toFloat()
        val radius = (diameter / 2f) * safeRadiusFactor
        val centerX = screenWidth / 2f
        val centerY = screenHeight / 2f

        val topY = screenHeight * topReserveRatio
        val bottomY = screenHeight * (1f - bottomReserveRatio)
        val availableHeight = (bottomY - topY).coerceAtLeast(1f)
        val boardCenterY = (topY + bottomY) / 2f

        // Max half-height from circle center to top/bottom edge of board
        val maxDy = maxOf(
            kotlin.math.abs(boardCenterY - availableHeight / 2f - centerY),
            kotlin.math.abs(boardCenterY + availableHeight / 2f - centerY)
        )

        // Exact chord constraint: (halfSide)^2 + (dy)^2 <= radius^2
        val halfWidthByTop = chordHalfWidth(radius, topY - centerY)
        val halfWidthByBottom = chordHalfWidth(radius, bottomY - centerY)
        val maxWidth = min(halfWidthByTop, halfWidthByBottom) * 2f
        val squareInCircle = radius * sqrt(2f)

        val rawBoardSize = min(min(availableHeight, maxWidth), min(squareInCircle * 1.06f, diameter * 0.72f))
        // Clamp against circle radius directly at the actual board corners
        val actualMaxDy = kotlin.math.abs(boardCenterY - centerY) + rawBoardSize / 2f
        val cornerSafeHalf = if (actualMaxDy < radius) {
            sqrt((radius * radius - actualMaxDy * actualMaxDy).coerceAtLeast(0f))
        } else {
            0f
        }
        val safeBoardSize = min(rawBoardSize, cornerSafeHalf * 2f).coerceAtLeast(60f)

        val gapSize = if (gridCount >= 7) 2f else 3f
        val cellSize = floor((safeBoardSize - gapSize * (gridCount - 1)) / gridCount).coerceAtLeast(8f)
        val fittedSize = cellSize * gridCount + gapSize * (gridCount - 1)

        return CircularBoardMetrics(
            boardLeft = centerX - fittedSize / 2f,
            boardTop = boardCenterY - fittedSize / 2f,
            boardSize = fittedSize,
            cellSize = cellSize,
            gapSize = gapSize
        )
    }

    private fun chordHalfWidth(radius: Float, dy: Float): Float {
        val sq = radius * radius - dy * dy
        return if (sq <= 0f) 0f else sqrt(sq)
    }
}

/**
 * Pure gesture threshold policy tuned for curved round watch screens (Galaxy Watch 8).
 * Prevents slight fingertip flattening during a hold from canceling long-press flagging.
 */
object WatchTouchPolicy {
    const val LONG_PRESS_MS = 280L

    fun shouldCancelLongPress(
        moveDistPx: Float,
        touchSlopPx: Int,
        cellSizePx: Float,
        zoom: Float,
        downRow: Int,
        downCol: Int,
        currentRow: Int?,
        currentCol: Int?
    ): Boolean {
        return if (zoom > 1.01f) {
            val panCancelRadius = maxOf(touchSlopPx * 1.8f, cellSizePx * 0.42f, 22f)
            moveDistPx > panCancelRadius
        } else {
            val holdWobbleRadius = maxOf(touchSlopPx * 2.5f, cellSizePx * 0.75f, 32f)
            val leftCell = currentRow != null && currentCol != null &&
                (currentRow != downRow || currentCol != downCol)
            moveDistPx > holdWobbleRadius || (leftCell && moveDistPx > touchSlopPx * 1.8f)
        }
    }

    /**
     * Only enter drag-pan mode when zoom allows panning; never swallow holds/taps at 1.0x.
     */
    fun shouldStartPan(moveDistPx: Float, touchSlopPx: Int, zoom: Float): Boolean {
        return zoom > 1.01f && moveDistPx > maxOf(touchSlopPx * 1.8f, 22f)
    }
}

class CitadelEngine(
    difficulty: Difficulty = Difficulty.OUTPOST,
    mode: GameMode = GameMode.PALADIN
) {
    var difficulty: Difficulty = difficulty
        private set
    var mode: GameMode = mode
        private set
    var phase: GamePhase = GamePhase.READY
        private set
    var minesPlaced: Boolean = false
        private set
    var shieldsRemaining: Int = if (mode == GameMode.PALADIN) 1 else 0
        private set
    var shieldsUsed: Int = 0
        private set
    var elapsedSeconds: Int = 0
        private set
    var revealedSafeCount: Int = 0
        private set
    var minesRemaining: Int = difficulty.mines
        private set
    var board: Array<Array<Cell>> = createEmptyBoard(difficulty.rows, difficulty.cols)
        private set

    val totalSafeCount: Int
        get() = difficulty.rows * difficulty.cols - difficulty.mines

    val progressPercent: Int
        get() = if (totalSafeCount <= 0) 0 else ((revealedSafeCount * 100f) / totalSafeCount).toInt()

    fun reset(newDifficulty: Difficulty = difficulty, newMode: GameMode = mode) {
        difficulty = newDifficulty
        mode = newMode
        phase = GamePhase.READY
        minesPlaced = false
        shieldsRemaining = if (newMode == GameMode.PALADIN) 1 else 0
        shieldsUsed = 0
        elapsedSeconds = 0
        revealedSafeCount = 0
        minesRemaining = newDifficulty.mines
        board = createEmptyBoard(newDifficulty.rows, newDifficulty.cols)
    }

    fun tickSecond() {
        if (phase == GamePhase.PLAYING && elapsedSeconds < 999) {
            elapsedSeconds++
        }
    }

    fun neighbors(row: Int, col: Int): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>(8)
        for (dr in -1..1) {
            for (dc in -1..1) {
                if (dr == 0 && dc == 0) continue
                val nr = row + dr
                val nc = col + dc
                if (nr in 0 until difficulty.rows && nc in 0 until difficulty.cols) {
                    out.add(nr to nc)
                }
            }
        }
        return out
    }

    fun reveal(row: Int, col: Int, rng: Random = Random.Default): MoveResult {
        if (phase == GamePhase.WON || phase == GamePhase.LOST) return MoveResult()
        if (row !in 0 until difficulty.rows || col !in 0 until difficulty.cols) return MoveResult()

        val target = board[row][col]
        if (target.state != CellState.HIDDEN) return MoveResult()

        if (!minesPlaced) {
            placeMines(row, col, rng)
            minesPlaced = true
            phase = GamePhase.PLAYING
        }

        var cleared = 0
        var shieldTriggered = false
        var detonated = false

        if (target.isMine) {
            if (shieldsRemaining > 0) {
                target.state = CellState.FLAGGED
                target.shieldDefused = true
                shieldsRemaining--
                shieldsUsed++
                shieldTriggered = true
            } else {
                target.exploded = true
                target.state = CellState.REVEALED
                finalizeDefeat()
                phase = GamePhase.LOST
                detonated = true
            }
        } else {
            cleared = floodReveal(row, col)
        }

        recount()
        val won = checkVictory()
        return MoveResult(
            changed = true,
            clearedCount = cleared,
            shieldTriggered = shieldTriggered,
            detonated = detonated,
            won = won
        )
    }

    fun toggleFlag(row: Int, col: Int): MoveResult {
        if (phase == GamePhase.WON || phase == GamePhase.LOST) return MoveResult()
        if (row !in 0 until difficulty.rows || col !in 0 until difficulty.cols) return MoveResult()

        val cell = board[row][col]
        if (cell.state == CellState.REVEALED) return MoveResult()

        val nowFlagged = if (cell.state == CellState.HIDDEN) {
            cell.state = CellState.FLAGGED
            true
        } else {
            cell.state = CellState.HIDDEN
            false
        }

        recount()
        return MoveResult(changed = true, flagged = nowFlagged, unflagged = !nowFlagged)
    }

    fun chord(row: Int, col: Int): MoveResult {
        if (phase != GamePhase.PLAYING) return MoveResult()
        if (row !in 0 until difficulty.rows || col !in 0 until difficulty.cols) return MoveResult()

        val origin = board[row][col]
        if (origin.state != CellState.REVEALED || origin.adjacentMines == 0) return MoveResult()

        val adj = neighbors(row, col)
        var flags = 0
        val hiddenTargets = ArrayList<Cell>(8)
        for ((nr, nc) in adj) {
            val n = board[nr][nc]
            if (n.state == CellState.FLAGGED) flags++
            else if (n.state == CellState.HIDDEN) hiddenTargets.add(n)
        }

        if (flags != origin.adjacentMines || hiddenTargets.isEmpty()) return MoveResult()

        var cleared = 0
        var shieldTriggered = false
        var detonated = false

        for (cell in hiddenTargets) {
            if (cell.state != CellState.HIDDEN) continue
            if (cell.isMine) {
                if (shieldsRemaining > 0) {
                    cell.state = CellState.FLAGGED
                    cell.shieldDefused = true
                    shieldsRemaining--
                    shieldsUsed++
                    shieldTriggered = true
                } else {
                    cell.exploded = true
                    cell.state = CellState.REVEALED
                    detonated = true
                }
            } else {
                cleared += floodReveal(cell.row, cell.col)
            }
        }

        if (detonated) {
            finalizeDefeat()
            phase = GamePhase.LOST
        }

        recount()
        val won = if (!detonated) checkVictory() else false
        return MoveResult(
            changed = true,
            clearedCount = cleared,
            shieldTriggered = shieldTriggered,
            detonated = detonated,
            won = won
        )
    }

    private fun placeMines(safeRow: Int, safeCol: Int, rng: Random) {
        val safeSet = HashSet<Int>()
        safeSet.add(safeRow * difficulty.cols + safeCol)
        val adj = neighbors(safeRow, safeCol)
        val totalCells = difficulty.rows * difficulty.cols
        if (totalCells - (1 + adj.size) >= difficulty.mines) {
            for ((nr, nc) in adj) {
                safeSet.add(nr * difficulty.cols + nc)
            }
        }

        val candidates = ArrayList<Int>(totalCells)
        for (r in 0 until difficulty.rows) {
            for (c in 0 until difficulty.cols) {
                val idx = r * difficulty.cols + c
                if (!safeSet.contains(idx)) candidates.add(idx)
            }
        }
        candidates.shuffle(rng)

        val actualMines = min(difficulty.mines, candidates.size)
        for (i in 0 until actualMines) {
            val idx = candidates[i]
            board[idx / difficulty.cols][idx % difficulty.cols].isMine = true
        }

        for (r in 0 until difficulty.rows) {
            for (c in 0 until difficulty.cols) {
                if (board[r][c].isMine) continue
                var cnt = 0
                for ((nr, nc) in neighbors(r, c)) {
                    if (board[nr][nc].isMine) cnt++
                }
                board[r][c].adjacentMines = cnt
            }
        }
    }

    private fun floodReveal(startRow: Int, startCol: Int): Int {
        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.add(startRow to startCol)
        var cleared = 0
        while (queue.isNotEmpty()) {
            val (r, c) = queue.removeFirst()
            val cell = board[r][c]
            if (cell.state != CellState.HIDDEN || cell.isMine) continue
            cell.state = CellState.REVEALED
            cleared++
            if (cell.adjacentMines == 0) {
                for ((nr, nc) in neighbors(r, c)) {
                    val n = board[nr][nc]
                    if (!n.isMine && n.state == CellState.HIDDEN) {
                        queue.add(nr to nc)
                    }
                }
            }
        }
        return cleared
    }

    private fun finalizeDefeat() {
        for (r in 0 until difficulty.rows) {
            for (c in 0 until difficulty.cols) {
                val cell = board[r][c]
                if (cell.isMine && cell.state == CellState.HIDDEN) {
                    cell.state = CellState.REVEALED
                } else if (!cell.isMine && cell.state == CellState.FLAGGED) {
                    cell.wrongFlag = true
                }
            }
        }
    }

    private fun checkVictory(): Boolean {
        if (phase != GamePhase.PLAYING) return false
        if (revealedSafeCount >= totalSafeCount) {
            phase = GamePhase.WON
            for (r in 0 until difficulty.rows) {
                for (c in 0 until difficulty.cols) {
                    val cell = board[r][c]
                    if (cell.isMine && cell.state != CellState.FLAGGED) {
                        cell.state = CellState.FLAGGED
                    }
                }
            }
            recount()
            return true
        }
        return false
    }

    private fun recount() {
        var flags = 0
        var revealed = 0
        for (r in 0 until difficulty.rows) {
            for (c in 0 until difficulty.cols) {
                val cell = board[r][c]
                if (cell.state == CellState.FLAGGED) flags++
                else if (cell.state == CellState.REVEALED && !cell.isMine) revealed++
            }
        }
        revealedSafeCount = revealed
        minesRemaining = difficulty.mines - flags
    }

    private fun createEmptyBoard(rows: Int, cols: Int): Array<Array<Cell>> {
        return Array(rows) { r -> Array(cols) { c -> Cell(r, c) } }
    }
}
