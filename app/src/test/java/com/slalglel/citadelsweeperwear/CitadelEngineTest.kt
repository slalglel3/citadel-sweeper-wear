package com.slalglel.citadelsweeperwear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.random.Random

class CitadelEngineTest {
    private fun countMines(engine: CitadelEngine): Int =
        engine.board.sumOf { row -> row.count { it.isMine } }

    @Test
    fun firstClickIsSafeAndPlacesExactMines() {
        for (diff in Difficulty.entries) {
            val engine = CitadelEngine(diff, GameMode.CLASSIC)
            val midR = diff.rows / 2
            val midC = diff.cols / 2
            val res = engine.reveal(midR, midC, Random(42))

            assertTrue(res.changed)
            assertEquals(GamePhase.PLAYING, engine.phase)
            assertEquals(diff.mines, countMines(engine))
            assertFalse(engine.board[midR][midC].isMine)
            assertEquals(CellState.REVEALED, engine.board[midR][midC].state)
            for ((nr, nc) in engine.neighbors(midR, midC)) {
                assertFalse("Neighbor should be safe in ${diff.id}", engine.board[nr][nc].isMine)
                assertEquals(CellState.REVEALED, engine.board[nr][nc].state)
            }
        }
    }

    @Test
    fun flaggingBlocksRevealAndUpdatesMineCount() {
        val engine = CitadelEngine(Difficulty.OUTPOST, GameMode.CLASSIC)
        val f1 = engine.toggleFlag(0, 0)
        assertTrue(f1.changed && f1.flagged)
        assertEquals(Difficulty.OUTPOST.mines - 1, engine.minesRemaining)

        val blocked = engine.reveal(0, 0, Random(7))
        assertFalse(blocked.changed)
        assertEquals(CellState.FLAGGED, engine.board[0][0].state)

        val f2 = engine.toggleFlag(0, 0)
        assertTrue(f2.changed && f2.unflagged)
        assertEquals(Difficulty.OUTPOST.mines, engine.minesRemaining)
    }

    @Test
    fun paladinShieldAbsorbsFirstMineAndLosesOnSecond() {
        val engine = CitadelEngine(Difficulty.WATCHTOWER, GameMode.PALADIN)
        engine.reveal(3, 3, Random(12))
        val mines = engine.board.flatMap { it.toList() }.filter { it.isMine }
        assertTrue(mines.size >= 2)

        val r1 = engine.reveal(mines[0].row, mines[0].col)
        assertTrue(r1.shieldTriggered)
        assertFalse(r1.detonated)
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals(0, engine.shieldsRemaining)
        assertEquals(1, engine.shieldsUsed)
        assertTrue(engine.board[mines[0].row][mines[0].col].shieldDefused)
        assertEquals(CellState.FLAGGED, engine.board[mines[0].row][mines[0].col].state)

        val r2 = engine.reveal(mines[1].row, mines[1].col)
        assertTrue(r2.detonated)
        assertEquals(GamePhase.LOST, engine.phase)
        assertTrue(engine.board[mines[1].row][mines[1].col].exploded)
    }

    @Test
    fun classicDefeatMarksWrongFlagsAndRevealsMines() {
        val engine = CitadelEngine(Difficulty.OUTPOST, GameMode.CLASSIC)
        engine.reveal(2, 2, Random(55))
        val mine = engine.board.flatMap { it.toList() }.first { it.isMine }
        val wrongSafe = engine.board.flatMap { it.toList() }.first { !it.isMine && it.state == CellState.HIDDEN }
        engine.toggleFlag(wrongSafe.row, wrongSafe.col)

        val res = engine.reveal(mine.row, mine.col)
        assertTrue(res.detonated)
        assertEquals(GamePhase.LOST, engine.phase)
        assertTrue(engine.board[wrongSafe.row][wrongSafe.col].wrongFlag)
        assertEquals(
            Difficulty.OUTPOST.mines,
            engine.board.sumOf { row -> row.count { it.isMine && it.state == CellState.REVEALED } }
        )
    }

    @Test
    fun chordOpensNeighborsWhenFlagCountMatches() {
        val engine = CitadelEngine(Difficulty.OUTPOST, GameMode.CLASSIC)
        engine.reveal(2, 2, Random(9))
        val frontier = engine.board.flatMap { it.toList() }
            .first { it.state == CellState.REVEALED && it.adjacentMines > 0 }

        for ((nr, nc) in engine.neighbors(frontier.row, frontier.col)) {
            if (engine.board[nr][nc].isMine && engine.board[nr][nc].state == CellState.HIDDEN) {
                engine.toggleFlag(nr, nc)
            }
        }
        val chordRes = engine.chord(frontier.row, frontier.col)
        assertTrue(chordRes.changed)
        assertFalse(chordRes.detonated)
        for ((nr, nc) in engine.neighbors(frontier.row, frontier.col)) {
            if (!engine.board[nr][nc].isMine) {
                assertEquals(CellState.REVEALED, engine.board[nr][nc].state)
            }
        }
    }

    @Test
    fun victoryAutoFlagsAllMines() {
        val engine = CitadelEngine(Difficulty.OUTPOST, GameMode.CLASSIC)
        engine.reveal(2, 2, Random(3))
        for (r in 0 until engine.difficulty.rows) {
            for (c in 0 until engine.difficulty.cols) {
                val cell = engine.board[r][c]
                if (!cell.isMine && cell.state == CellState.HIDDEN) {
                    engine.reveal(r, c)
                }
            }
        }
        assertEquals(GamePhase.WON, engine.phase)
        assertEquals(0, engine.minesRemaining)
        assertEquals(
            Difficulty.OUTPOST.mines,
            engine.board.sumOf { row -> row.count { it.isMine && it.state == CellState.FLAGGED } }
        )
    }

    @Test
    fun allBoardCornersStayInsideGalaxyWatch8RoundDisplay() {
        // Test both Galaxy Watch 8 40mm (438x438) and 44mm (480x480)
        for (diameter in listOf(438, 480)) {
            val radius = diameter / 2f
            val cx = radius
            val cy = radius
            for (diff in Difficulty.entries) {
                val m = WatchGeometry.computeBoardMetrics(diameter, diameter, diff.cols)
                val corners = listOf(
                    m.boardLeft to m.boardTop,
                    (m.boardLeft + m.boardSize) to m.boardTop,
                    m.boardLeft to (m.boardTop + m.boardSize),
                    (m.boardLeft + m.boardSize) to (m.boardTop + m.boardSize)
                )
                for ((x, y) in corners) {
                    val dist = hypot((x - cx).toDouble(), (y - cy).toDouble()).toFloat()
                    assertTrue(
                        "Corner ($x,$y) exceeded watch radius $radius for ${diff.id} on ${diameter}px",
                        dist <= radius
                    )
                }
            }
        }
    }

    @Test
    fun longPressToleratesFingertipWobbleOnWatchScreen() {
        // Unzoomed 5x5 tile (~47px, touchSlop ~16px): 22px wobble staying in same cell must NOT cancel
        assertFalse(
            WatchTouchPolicy.shouldCancelLongPress(
                moveDistPx = 22f,
                touchSlopPx = 16,
                cellSizePx = 47f,
                zoom = 1.0f,
                downRow = 2,
                downCol = 2,
                currentRow = 2,
                currentCol = 2
            )
        )
        assertFalse(WatchTouchPolicy.shouldStartPan(moveDistPx = 22f, touchSlopPx = 16, zoom = 1.0f))
        assertFalse(WatchTouchPolicy.shouldStartPan(moveDistPx = 60f, touchSlopPx = 16, zoom = 1.0f))

        // Deliberately sliding onto a neighboring cell beyond slop SHOULD cancel long-press
        assertTrue(
            WatchTouchPolicy.shouldCancelLongPress(
                moveDistPx = 32f,
                touchSlopPx = 16,
                cellSizePx = 47f,
                zoom = 1.0f,
                downRow = 2,
                downCol = 2,
                currentRow = 2,
                currentCol = 3
            )
        )

        // Zoomed 8x8 board (1.22x): small 20px wobble must NOT cancel long-press, 42px drag MUST pan & cancel
        assertFalse(
            WatchTouchPolicy.shouldCancelLongPress(
                moveDistPx = 20f,
                touchSlopPx = 16,
                cellSizePx = 36f,
                zoom = 1.22f,
                downRow = 3,
                downCol = 3,
                currentRow = 3,
                currentCol = 3
            )
        )
        assertFalse(WatchTouchPolicy.shouldStartPan(moveDistPx = 20f, touchSlopPx = 16, zoom = 1.22f))
        assertTrue(
            WatchTouchPolicy.shouldCancelLongPress(
                moveDistPx = 42f,
                touchSlopPx = 16,
                cellSizePx = 36f,
                zoom = 1.22f,
                downRow = 3,
                downCol = 3,
                currentRow = 3,
                currentCol = 4
            )
        )
        assertTrue(WatchTouchPolicy.shouldStartPan(moveDistPx = 42f, touchSlopPx = 16, zoom = 1.22f))
    }
}
