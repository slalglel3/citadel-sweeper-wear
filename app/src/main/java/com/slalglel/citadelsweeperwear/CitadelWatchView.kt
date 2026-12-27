package com.slalglel.citadelsweeperwear

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Circular-native hardware-accelerated Canvas UI for Galaxy Watch 8 (Wear OS).
 * Zero WebView overhead, zero per-frame allocations, rotary bezel zoom & drag pan.
 */
class CitadelWatchView(context: Context) : View(context) {
    private enum class Overlay { NONE, MENU, RESULT, STATS }

    private val prefs = WatchPrefs(context)
    private val sfx = SoundEffects().apply { enabled = prefs.soundEnabled }
    private val engine = CitadelEngine(prefs.difficulty, prefs.mode)
    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private var toolMode: ToolMode = ToolMode.REVEAL
    private var overlay: Overlay = Overlay.NONE
    private var isNewBest: Boolean = false
    private var toastText: String? = null
    private var toastIsShield: Boolean = false
    private var shakeOffsetPx: Float = 0f
    private var shakeRemainingFrames: Int = 0

    // Circular layout & zoom/pan state
    private var metrics = WatchGeometry.computeBoardMetrics(438, 438, engine.difficulty.cols)
    private var zoom: Float = 1.0f
    private var panX: Float = 0f
    private var panY: Float = 0f

    // Gesture tracking
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var longPressFired = false
    private var longPressPending = false
    private var holdStartEventTime = 0L
    private var downCell: Pair<Int, Int>? = null

    // Pre-allocated drawing objects (Zero per-frame allocation)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
    }
    private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val tmpRect = RectF()
    private val tmpPath = Path()
    private val clipPath = Path()
    private var bgGradient: RadialGradient? = null

    // Interactive button hit-boxes
    private val hudPillRect = RectF()
    private val boardFrameRect = RectF()
    private val toolBtnRect = RectF()
    private val menuBtnRect = RectF()
    private val overlayBtnRects = ArrayList<Pair<RectF, () -> Unit>>(8)

    private val numberColors = intArrayOf(
        Color.TRANSPARENT,
        Color.parseColor("#1F4F9E"),
        Color.parseColor("#246835"),
        Color.parseColor("#B52420"),
        Color.parseColor("#542882"),
        Color.parseColor("#7C3511"),
        Color.parseColor("#166A6E"),
        Color.parseColor("#2D2621"),
        Color.parseColor("#685B51")
    )

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (engine.phase == GamePhase.PLAYING && overlay == Overlay.NONE) {
                engine.tickSecond()
                invalidate()
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val longPressRunnable = Runnable {
        val target = downCell
        if (longPressPending && !dragging && overlay == Overlay.NONE && target != null) {
            longPressPending = false
            longPressFired = true
            handleFlag(target.first, target.second)
        }
    }

    private val toastClearRunnable = Runnable {
        toastText = null
        invalidate()
    }

    private val shakeRunnable = object : Runnable {
        override fun run() {
            if (shakeRemainingFrames > 0) {
                val amp = 8f * (shakeRemainingFrames / 10f)
                shakeOffsetPx = if (shakeRemainingFrames % 2 == 0) amp else -amp
                shakeRemainingFrames--
                invalidate()
                handler.postDelayed(this, 32L)
            } else {
                shakeOffsetPx = 0f
                invalidate()
            }
        }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setBackgroundColor(Color.parseColor("#18120E"))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeLayout(w, h)
        bgGradient = RadialGradient(
            w / 2f, h * 0.36f, min(w, h) * 0.62f,
            intArrayOf(Color.parseColor("#332316"), Color.parseColor("#1A120D"), Color.parseColor("#0D0906")),
            floatArrayOf(0f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        clipPath.reset()
        clipPath.addCircle(w / 2f, h / 2f, min(w, h) / 2f, Path.Direction.CW)
    }

    private fun recomputeLayout(w: Int, h: Int) {
        val d = min(w, h).toFloat()
        metrics = WatchGeometry.computeBoardMetrics(
            screenWidth = w,
            screenHeight = h,
            gridCount = engine.difficulty.cols,
            topReserveRatio = 0.205f,
            bottomReserveRatio = 0.225f,
            safeRadiusFactor = 0.94f
        )

        val hudW = d * 0.54f
        val hudH = d * 0.11f
        val hudTop = h * 0.076f
        hudPillRect.set(w / 2f - hudW / 2f, hudTop, w / 2f + hudW / 2f, hudTop + hudH)

        val pad = max(4f, d * 0.012f)
        boardFrameRect.set(
            metrics.boardLeft - pad,
            metrics.boardTop - pad,
            metrics.boardLeft + metrics.boardSize + pad,
            metrics.boardTop + metrics.boardSize + pad
        )

        val bottomY = h * 0.785f
        val btnH = d * 0.115f
        val btnGap = d * 0.022f
        val totalBottomW = d * 0.56f
        val toolW = totalBottomW * 0.58f
        val menuW = totalBottomW - toolW - btnGap
        val startX = w / 2f - totalBottomW / 2f
        toolBtnRect.set(startX, bottomY, startX + toolW, bottomY + btnH)
        menuBtnRect.set(startX + toolW + btnGap, bottomY, startX + totalBottomW, bottomY + btnH)
        clampPan()
    }

    private fun clampPan() {
        val contentSize = metrics.boardSize * zoom
        val maxPan = ((contentSize - metrics.boardSize) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPan, maxPan)
        panY = panY.coerceIn(-maxPan, maxPan)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(timerRunnable)
        handler.postDelayed(timerRunnable, 1000L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    fun onHostResume() {
        handler.removeCallbacks(timerRunnable)
        handler.postDelayed(timerRunnable, 1000L)
        invalidate()
    }

    fun onHostPause() {
        handler.removeCallbacks(timerRunnable)
        cancelPendingLongPress()
    }

    fun onHostDestroy() {
        handler.removeCallbacksAndMessages(null)
        sfx.release()
    }

    fun handleBack(): Boolean {
        if (overlay != Overlay.NONE) {
            overlay = Overlay.NONE
            invalidate()
            return true
        }
        return false
    }

    // Galaxy Watch 8 digital rotary bezel / crown support for smooth zoom
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL &&
            event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
        ) {
            val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (overlay == Overlay.NONE) {
                val nextZoom = (zoom + delta * 0.14f).coerceIn(1.0f, 1.85f)
                if (nextZoom != zoom) {
                    zoom = nextZoom
                    clampPan()
                    hapticTick()
                    invalidate()
                }
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    private fun cancelPendingLongPress() {
        handler.removeCallbacks(longPressRunnable)
        if (longPressPending) {
            longPressPending = false
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y

        if (overlay != Overlay.NONE) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                handleOverlayTap(x, y)
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = x
                downY = y
                lastX = x
                lastY = y
                dragging = false
                longPressFired = false
                longPressPending = false
                holdStartEventTime = event.downTime
                downCell = hitTestCell(x, y)
                val target = downCell
                if (target != null && engine.phase != GamePhase.WON && engine.phase != GamePhase.LOST) {
                    val state = engine.board[target.first][target.second].state
                    if (state != CellState.REVEALED) {
                        longPressPending = true
                        handler.postDelayed(longPressRunnable, WatchTouchPolicy.LONG_PRESS_MS)
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelPendingLongPress()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dist = hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
                val target = downCell
                if (longPressPending && target != null) {
                    val current = hitTestCell(x, y)
                    if (WatchTouchPolicy.shouldCancelLongPress(
                            moveDistPx = dist,
                            touchSlopPx = touchSlop,
                            cellSizePx = metrics.cellSize * zoom,
                            zoom = zoom,
                            downRow = target.first,
                            downCol = target.second,
                            currentRow = current?.first,
                            currentCol = current?.second
                        )
                    ) {
                        cancelPendingLongPress()
                    }
                }
                if (!dragging && WatchTouchPolicy.shouldStartPan(dist, touchSlop, zoom)) {
                    dragging = true
                    cancelPendingLongPress()
                }
                if (dragging && zoom > 1.01f) {
                    panX += (x - lastX)
                    panY += (y - lastY)
                    clampPan()
                    invalidate()
                }
                lastX = x
                lastY = y
                return true
            }

            MotionEvent.ACTION_UP -> {
                val target = downCell
                val heldMs = event.eventTime - holdStartEventTime
                val wasPending = longPressPending
                handler.removeCallbacks(longPressRunnable)
                longPressPending = false

                if (longPressFired) {
                    longPressFired = false
                    downCell = null
                    invalidate()
                    return true
                }
                // Hardware-timestamp fallback: even if Wear OS delayed Handler.postDelayed,
                // a hold >= LONG_PRESS_MS on a non-revealed cell still plants/removes a flag.
                if (wasPending && !dragging && target != null && heldMs >= WatchTouchPolicy.LONG_PRESS_MS) {
                    downCell = null
                    handleFlag(target.first, target.second)
                    return true
                }
                if (!dragging) {
                    handlePlayTap(x, y)
                }
                downCell = null
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelPendingLongPress()
                downCell = null
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handlePlayTap(x: Float, y: Float) {
        if (toolBtnRect.contains(x, y)) {
            toolMode = if (toolMode == ToolMode.REVEAL) ToolMode.FLAG else ToolMode.REVEAL
            sfx.playClick()
            hapticTick()
            invalidate()
            return
        }
        if (menuBtnRect.contains(x, y)) {
            sfx.playClick()
            hapticTick()
            overlay = Overlay.MENU
            invalidate()
            return
        }
        if (hudPillRect.contains(x, y)) {
            sfx.playClick()
            hapticTick()
            startNewGame()
            return
        }

        val cellPos = hitTestCell(x, y) ?: return
        val (r, c) = cellPos
        val cell = engine.board[r][c]

        if (engine.phase == GamePhase.WON || engine.phase == GamePhase.LOST) {
            overlay = Overlay.RESULT
            invalidate()
            return
        }

        if (cell.state == CellState.REVEALED) {
            if (cell.adjacentMines > 0) {
                applyMoveResult(engine.chord(r, c))
            }
            return
        }

        if (toolMode == ToolMode.FLAG) {
            handleFlag(r, c)
        } else {
            if (cell.state == CellState.FLAGGED) {
                showToast("깃발 봉인 중", false)
                hapticTick()
            } else {
                applyMoveResult(engine.reveal(r, c))
            }
        }
    }

    private fun handleFlag(row: Int, col: Int) {
        val res = engine.toggleFlag(row, col)
        if (res.changed) {
            sfx.playFlag(res.flagged)
            hapticFlag()
            invalidate()
        }
    }

    private fun applyMoveResult(res: MoveResult) {
        if (!res.changed) return
        when {
            res.shieldTriggered -> {
                sfx.playShield()
                hapticHeavy()
                showToast("수호 방패 발동!", true)
            }
            res.detonated -> {
                sfx.playExplosion()
                hapticExplosion()
                startShake()
                recordOutcomeAndOpenResult(false)
            }
            res.won -> {
                sfx.playVictory()
                hapticVictory()
                recordOutcomeAndOpenResult(true)
            }
            else -> {
                sfx.playReveal(res.clearedCount)
                hapticTick()
            }
        }
        invalidate()
    }

    private fun recordOutcomeAndOpenResult(won: Boolean) {
        isNewBest = prefs.recordOutcome(engine.difficulty, engine.mode, won, engine.elapsedSeconds)
        handler.postDelayed({
            if (engine.phase == GamePhase.WON || engine.phase == GamePhase.LOST) {
                overlay = Overlay.RESULT
                invalidate()
            }
        }, if (won) 360L else 520L)
    }

    private fun startNewGame(
        diff: Difficulty = engine.difficulty,
        mode: GameMode = engine.mode
    ) {
        engine.reset(diff, mode)
        prefs.difficulty = diff
        prefs.mode = mode
        toolMode = ToolMode.REVEAL
        zoom = if (diff == Difficulty.CRYPT) 1.22f else 1.0f
        panX = 0f
        panY = 0f
        isNewBest = false
        overlay = Overlay.NONE
        recomputeLayout(width, height)
        invalidate()
    }

    private fun showToast(msg: String, isShield: Boolean) {
        toastText = msg
        toastIsShield = isShield
        handler.removeCallbacks(toastClearRunnable)
        handler.postDelayed(toastClearRunnable, 1500L)
        invalidate()
    }

    private fun startShake() {
        shakeRemainingFrames = 10
        handler.removeCallbacks(shakeRunnable)
        handler.post(shakeRunnable)
    }

    private fun hitTestCell(x: Float, y: Float): Pair<Int, Int>? {
        val bx = x - shakeOffsetPx
        val by = y
        if (!boardFrameRect.contains(bx, by)) return null

        val boardCenterX = metrics.boardLeft + metrics.boardSize / 2f + panX
        val boardCenterY = metrics.boardTop + metrics.boardSize / 2f + panY
        val cellPx = metrics.cellSize * zoom
        val gapPx = metrics.gapSize * zoom
        val totalPx = cellPx * engine.difficulty.cols + gapPx * (engine.difficulty.cols - 1)
        val originX = boardCenterX - totalPx / 2f
        val originY = boardCenterY - totalPx / 2f
        val step = cellPx + gapPx

        val col = ((bx - originX) / step).toInt()
        val row = ((by - originY) / step).toInt()
        if (row !in 0 until engine.difficulty.rows || col !in 0 until engine.difficulty.cols) return null
        return row to col
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val d = min(w, h)
        val cx = w / 2f
        val cy = h / 2f

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.translate(shakeOffsetPx, 0f)

        // 1. Deep obsidian stone background clipped cleanly to watch circle
        fillPaint.shader = bgGradient
        fillPaint.style = Paint.Style.FILL
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null

        // Subtle outer gilded bezel ring
        strokePaint.color = Color.parseColor("#8D6A32")
        strokePaint.strokeWidth = max(2.5f, d * 0.011f)
        canvas.drawCircle(cx, cy, d / 2f - strokePaint.strokeWidth * 0.65f, strokePaint)

        // 2. Top Arc HUD Pill (Mine count · Timer · Shield)
        drawHudPill(canvas, d)

        // 3. Carved Stone / Parchment Board (clipped strictly to frame so zoom pans smoothly)
        drawBoard(canvas, d)

        // 4. Bottom Arc Ergonomic Controls
        drawBottomControls(canvas, d)

        // 5. Toast Banner
        val msg = toastText
        if (msg != null && overlay == Overlay.NONE) {
            drawToast(canvas, w, h, d, msg)
        }

        // 6. Full-circle Overlays
        overlayBtnRects.clear()
        when (overlay) {
            Overlay.MENU -> drawMenuOverlay(canvas, w, h, d)
            Overlay.RESULT -> drawResultOverlay(canvas, w, h, d)
            Overlay.STATS -> drawStatsOverlay(canvas, w, h, d)
            Overlay.NONE -> {}
        }

        canvas.restore()
    }

    private fun drawHudPill(canvas: Canvas, d: Float) {
        val r = hudPillRect.height() / 2f
        fillPaint.color = Color.parseColor("#140E0A")
        canvas.drawRoundRect(hudPillRect, r, r, fillPaint)

        strokePaint.color = when (engine.phase) {
            GamePhase.WON -> Color.parseColor("#F5D378")
            GamePhase.LOST -> Color.parseColor("#D94A3E")
            else -> Color.parseColor("#A57A34")
        }
        strokePaint.strokeWidth = max(1.8f, d * 0.006f)
        canvas.drawRoundRect(hudPillRect, r, r, strokePaint)

        val midY = hudPillRect.centerY()
        val fontSize = d * 0.056f
        monoPaint.textSize = fontSize
        val textOff = (monoPaint.descent() + monoPaint.ascent()) / 2f

        // Left: Mine icon + remaining
        val leftX = hudPillRect.left + hudPillRect.width() * 0.17f
        drawMiniMine(canvas, leftX, midY, d * 0.025f)
        monoPaint.color = Color.parseColor("#FFD67A")
        val mineStr = if (engine.minesRemaining < 0) "${engine.minesRemaining}" else engine.minesRemaining.toString().padStart(2, '0')
        canvas.drawText(mineStr, leftX + d * 0.068f, midY - textOff, monoPaint)

        // Center: Paladin shield badge OR Crown/Skull status
        if (engine.phase == GamePhase.WON) {
            drawMiniCrown(canvas, hudPillRect.centerX(), midY, d * 0.032f)
        } else if (engine.phase == GamePhase.LOST) {
            drawMiniSkull(canvas, hudPillRect.centerX(), midY, d * 0.030f)
        } else if (engine.mode == GameMode.PALADIN) {
            drawMiniShield(canvas, hudPillRect.centerX(), midY, d * 0.028f, engine.shieldsRemaining > 0)
        } else {
            fillPaint.color = Color.parseColor("#6E5431")
            canvas.drawCircle(hudPillRect.centerX(), midY, d * 0.009f, fillPaint)
        }

        // Right: Timer
        val rightX = hudPillRect.right - hudPillRect.width() * 0.20f
        monoPaint.color = Color.parseColor("#F5E2B8")
        canvas.drawText("${engine.elapsedSeconds.toString().padStart(3, '0')}s", rightX, midY - textOff, monoPaint)
    }

    private fun drawBoard(canvas: Canvas, d: Float) {
        val frameRadius = max(8f, d * 0.035f)
        fillPaint.color = Color.parseColor("#2E2218")
        canvas.drawRoundRect(boardFrameRect, frameRadius, frameRadius, fillPaint)
        strokePaint.color = Color.parseColor("#B5893D")
        strokePaint.strokeWidth = max(2f, d * 0.007f)
        canvas.drawRoundRect(boardFrameRect, frameRadius, frameRadius, strokePaint)

        // Clip inside board frame for zoomed panning
        canvas.save()
        tmpPath.reset()
        val innerPad = max(2f, d * 0.008f)
        tmpRect.set(
            boardFrameRect.left + innerPad,
            boardFrameRect.top + innerPad,
            boardFrameRect.right - innerPad,
            boardFrameRect.bottom - innerPad
        )
        tmpPath.addRoundRect(tmpRect, max(5f, frameRadius - 3f), max(5f, frameRadius - 3f), Path.Direction.CW)
        canvas.clipPath(tmpPath)

        // Dark mortar backdrop
        fillPaint.color = Color.parseColor("#140E0A")
        canvas.drawRect(tmpRect, fillPaint)

        val cellPx = metrics.cellSize * zoom
        val gapPx = metrics.gapSize * zoom
        val totalPx = cellPx * engine.difficulty.cols + gapPx * (engine.difficulty.cols - 1)
        val originX = metrics.boardLeft + metrics.boardSize / 2f + panX - totalPx / 2f
        val originY = metrics.boardTop + metrics.boardSize / 2f + panY - totalPx / 2f
        val tileRadius = max(3f, cellPx * 0.14f)

        textPaint.textSize = cellPx * 0.58f
        val textOff = (textPaint.descent() + textPaint.ascent()) / 2f

        for (r in 0 until engine.difficulty.rows) {
            for (c in 0 until engine.difficulty.cols) {
                val cell = engine.board[r][c]
                val tx = originX + c * (cellPx + gapPx)
                val ty = originY + r * (cellPx + gapPx)
                tmpRect.set(tx, ty, tx + cellPx, ty + cellPx)

                if (tmpRect.right < boardFrameRect.left || tmpRect.left > boardFrameRect.right ||
                    tmpRect.bottom < boardFrameRect.top || tmpRect.top > boardFrameRect.bottom
                ) continue

                when {
                    cell.state == CellState.REVEALED && cell.exploded -> {
                        fillPaint.color = Color.parseColor("#C92A21")
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, fillPaint)
                        drawMiniMine(canvas, tmpRect.centerX(), tmpRect.centerY(), cellPx * 0.34f)
                    }
                    cell.state == CellState.REVEALED && cell.isMine -> {
                        fillPaint.color = Color.parseColor("#B59876")
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, fillPaint)
                        drawMiniMine(canvas, tmpRect.centerX(), tmpRect.centerY(), cellPx * 0.32f)
                    }
                    cell.state == CellState.REVEALED -> {
                        fillPaint.color = if (cell.adjacentMines == 0) {
                            Color.parseColor("#C1A982")
                        } else {
                            Color.parseColor("#E3D0AE")
                        }
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, fillPaint)
                        if (cell.adjacentMines > 0) {
                            textPaint.color = numberColors[cell.adjacentMines.coerceIn(1, 8)]
                            canvas.drawText(
                                cell.adjacentMines.toString(),
                                tmpRect.centerX(),
                                tmpRect.centerY() - textOff,
                                textPaint
                            )
                        }
                    }
                    cell.shieldDefused -> {
                        fillPaint.color = Color.parseColor("#244E78")
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, fillPaint)
                        strokePaint.color = Color.parseColor("#7FC2FF")
                        strokePaint.strokeWidth = 1.5f
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, strokePaint)
                        drawMiniFlag(canvas, tmpRect.centerX(), tmpRect.centerY(), cellPx * 0.36f, true)
                    }
                    cell.wrongFlag -> {
                        fillPaint.color = Color.parseColor("#5C2621")
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, fillPaint)
                        strokePaint.color = Color.parseColor("#FF4A3D")
                        strokePaint.strokeWidth = max(2.2f, cellPx * 0.09f)
                        val m = cellPx * 0.25f
                        canvas.drawLine(tx + m, ty + m, tx + cellPx - m, ty + cellPx - m, strokePaint)
                        canvas.drawLine(tx + cellPx - m, ty + m, tx + m, ty + cellPx - m, strokePaint)
                    }
                    else -> {
                        // Carved castle stone bevel tile
                        fillPaint.color = Color.parseColor("#5D4E40")
                        canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, fillPaint)
                        // Top-left bevel highlight
                        strokePaint.color = Color.parseColor("#8A7662")
                        strokePaint.strokeWidth = max(1.2f, cellPx * 0.045f)
                        canvas.drawLine(tx + tileRadius, ty + 1.5f, tx + cellPx - tileRadius, ty + 1.5f, strokePaint)
                        canvas.drawLine(tx + 1.5f, ty + tileRadius, tx + 1.5f, ty + cellPx - tileRadius, strokePaint)
                        // Bottom-right shadow
                        strokePaint.color = Color.parseColor("#2B211A")
                        canvas.drawLine(tx + tileRadius, ty + cellPx - 1.5f, tx + cellPx - tileRadius, ty + cellPx - 1.5f, strokePaint)
                        canvas.drawLine(tx + cellPx - 1.5f, ty + tileRadius, tx + cellPx - 1.5f, ty + cellPx - tileRadius, strokePaint)

                        if (cell.state == CellState.FLAGGED) {
                            drawMiniFlag(canvas, tmpRect.centerX(), tmpRect.centerY(), cellPx * 0.36f, false)
                        }
                        if (longPressPending && downCell?.first == r && downCell?.second == c) {
                            strokePaint.color = if (cell.state == CellState.FLAGGED) {
                                Color.parseColor("#F5D378")
                            } else {
                                Color.parseColor("#FF6B5E")
                            }
                            strokePaint.strokeWidth = max(2.2f, cellPx * 0.085f)
                            canvas.drawRoundRect(tmpRect, tileRadius, tileRadius, strokePaint)
                        }
                    }
                }
            }
        }
        canvas.restore()
    }

    private fun drawBottomControls(canvas: Canvas, d: Float) {
        val btnR = toolBtnRect.height() / 2f
        val isFlag = toolMode == ToolMode.FLAG

        // Left: Reveal / Flag mode toggle pill
        fillPaint.color = if (isFlag) Color.parseColor("#6E241E") else Color.parseColor("#4F3A20")
        canvas.drawRoundRect(toolBtnRect, btnR, btnR, fillPaint)
        strokePaint.color = if (isFlag) Color.parseColor("#F06D61") else Color.parseColor("#F2CD72")
        strokePaint.strokeWidth = max(2f, d * 0.006f)
        canvas.drawRoundRect(toolBtnRect, btnR, btnR, strokePaint)

        val tMidY = toolBtnRect.centerY()
        val iconX = toolBtnRect.left + toolBtnRect.height() * 0.56f
        if (isFlag) {
            drawMiniFlag(canvas, iconX, tMidY, d * 0.032f, false)
        } else {
            drawMiniPickaxe(canvas, iconX, tMidY, d * 0.032f)
        }
        textPaint.textSize = d * 0.049f
        textPaint.color = if (isFlag) Color.parseColor("#FFE4DE") else Color.parseColor("#FFF0C9")
        val off = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(
            if (isFlag) "깃발" else "탐색",
            toolBtnRect.centerX() + d * 0.032f,
            tMidY - off,
            textPaint
        )

        // Right: Menu pill
        fillPaint.color = Color.parseColor("#32261D")
        canvas.drawRoundRect(menuBtnRect, btnR, btnR, fillPaint)
        strokePaint.color = Color.parseColor("#9C7636")
        strokePaint.strokeWidth = max(1.6f, d * 0.0055f)
        canvas.drawRoundRect(menuBtnRect, btnR, btnR, strokePaint)

        textPaint.color = Color.parseColor("#F0DEC0")
        textPaint.textSize = d * 0.046f
        canvas.drawText("메뉴", menuBtnRect.centerX(), menuBtnRect.centerY() - off, textPaint)
    }

    private fun drawToast(canvas: Canvas, w: Float, h: Float, d: Float, msg: String) {
        textPaint.textSize = d * 0.044f
        val tw = textPaint.measureText(msg)
        val pw = tw + d * 0.09f
        val ph = d * 0.095f
        val top = h * 0.21f
        tmpRect.set(w / 2f - pw / 2f, top, w / 2f + pw / 2f, top + ph)
        fillPaint.color = Color.parseColor("#EA1A120C")
        canvas.drawRoundRect(tmpRect, ph / 2f, ph / 2f, fillPaint)
        strokePaint.color = if (toastIsShield) Color.parseColor("#73BDFF") else Color.parseColor("#E3B451")
        strokePaint.strokeWidth = 2f
        canvas.drawRoundRect(tmpRect, ph / 2f, ph / 2f, strokePaint)
        textPaint.color = if (toastIsShield) Color.parseColor("#D8EEFF") else Color.parseColor("#FFE8B0")
        val off = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(msg, tmpRect.centerX(), tmpRect.centerY() - off, textPaint)
    }

    private fun drawOverlayBase(canvas: Canvas, w: Float, h: Float, d: Float, title: String) {
        fillPaint.color = Color.parseColor("#EE140E0A")
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        strokePaint.color = Color.parseColor("#C7983E")
        strokePaint.strokeWidth = max(2.5f, d * 0.01f)
        canvas.drawCircle(w / 2f, h / 2f, d / 2f - strokePaint.strokeWidth * 0.7f, strokePaint)

        textPaint.textSize = d * 0.062f
        textPaint.color = Color.parseColor("#F4D078")
        canvas.drawText(title, w / 2f, h * 0.145f, textPaint)
    }

    private fun addOverlayButton(
        canvas: Canvas,
        rect: RectF,
        label: String,
        primary: Boolean = false,
        textSize: Float,
        onClick: () -> Unit
    ) {
        val r = rect.height() / 2f
        fillPaint.color = if (primary) Color.parseColor("#A67521") else Color.parseColor("#2F231B")
        canvas.drawRoundRect(rect, r, r, fillPaint)
        strokePaint.color = if (primary) Color.parseColor("#FFE399") else Color.parseColor("#8A6832")
        strokePaint.strokeWidth = 2f
        canvas.drawRoundRect(rect, r, r, strokePaint)
        textPaint.textSize = textSize
        textPaint.color = if (primary) Color.parseColor("#1D1206") else Color.parseColor("#F2E1C2")
        val off = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, rect.centerX(), rect.centerY() - off, textPaint)
        overlayBtnRects.add(RectF(rect) to onClick)
    }

    private fun drawMenuOverlay(canvas: Canvas, w: Float, h: Float, d: Float) {
        drawOverlayBase(canvas, w, h, d, "성채 메뉴")
        val btnW = d * 0.66f
        val btnH = d * 0.098f
        val gap = d * 0.018f
        val x0 = w / 2f - btnW / 2f
        var y = h * 0.19f
        val ts = d * 0.043f

        // Next difficulty cycle button
        val diff = engine.difficulty
        addOverlayButton(canvas, RectF(x0, y, x0 + btnW, y + btnH), "난이도: ${diff.label} (${diff.tier})", false, ts) {
            val entries = Difficulty.entries
            val next = entries[(entries.indexOf(engine.difficulty) + 1) % entries.size]
            sfx.playClick()
            startNewGame(next, engine.mode)
        }
        y += btnH + gap

        // Mode toggle button
        addOverlayButton(
            canvas,
            RectF(x0, y, x0 + btnW, y + btnH),
            "모드: ${engine.mode.label}${if (engine.mode == GameMode.PALADIN) " (방패)" else ""}",
            false,
            ts
        ) {
            val next = if (engine.mode == GameMode.PALADIN) GameMode.CLASSIC else GameMode.PALADIN
            sfx.playClick()
            startNewGame(engine.difficulty, next)
        }
        y += btnH + gap

        // Sound & Haptics side-by-side
        val halfW = (btnW - gap) / 2f
        addOverlayButton(canvas, RectF(x0, y, x0 + halfW, y + btnH), "소리 ${if (prefs.soundEnabled) "ON" else "OFF"}", false, ts * 0.92f) {
            val next = !prefs.soundEnabled
            prefs.soundEnabled = next
            sfx.enabled = next
            if (next) sfx.playClick()
            invalidate()
        }
        addOverlayButton(canvas, RectF(x0 + halfW + gap, y, x0 + btnW, y + btnH), "진동 ${if (prefs.hapticsEnabled) "ON" else "OFF"}", false, ts * 0.92f) {
            prefs.hapticsEnabled = !prefs.hapticsEnabled
            hapticTick()
            invalidate()
        }
        y += btnH + gap

        // Zoom cycle + Stats side-by-side
        val zoomPct = (zoom * 100).toInt()
        addOverlayButton(canvas, RectF(x0, y, x0 + halfW, y + btnH), "배율 ${zoomPct}%", false, ts * 0.92f) {
            zoom = when {
                zoom < 1.15f -> 1.35f
                zoom < 1.5f -> 1.65f
                else -> 1.0f
            }
            clampPan()
            sfx.playClick()
            invalidate()
        }
        addOverlayButton(canvas, RectF(x0 + halfW + gap, y, x0 + btnW, y + btnH), "전적", false, ts * 0.92f) {
            sfx.playClick()
            overlay = Overlay.STATS
            invalidate()
        }
        y += btnH + gap

        // New game & Close side-by-side
        val smallW = d * 0.56f
        val sx = w / 2f - smallW / 2f
        val sh = (smallW - gap) / 2f
        addOverlayButton(canvas, RectF(sx, y, sx + sh, y + btnH), "새 판", true, ts) {
            sfx.playClick()
            startNewGame()
        }
        addOverlayButton(canvas, RectF(sx + sh + gap, y, sx + smallW, y + btnH), "닫기", false, ts) {
            sfx.playClick()
            overlay = Overlay.NONE
            invalidate()
        }
    }

    private fun drawResultOverlay(canvas: Canvas, w: Float, h: Float, d: Float) {
        val won = engine.phase == GamePhase.WON
        drawOverlayBase(canvas, w, h, d, if (won) "성채 탈환!" else "성채 함락")

        if (won) drawMiniCrown(canvas, w / 2f, h * 0.28f, d * 0.08f)
        else drawMiniSkull(canvas, w / 2f, h * 0.28f, d * 0.075f)

        textPaint.textSize = d * 0.05f
        textPaint.color = if (won && isNewBest) Color.parseColor("#FFE484") else Color.parseColor("#F0DFC2")
        val sub = if (won && isNewBest) "신기록 ${engine.elapsedSeconds}초!" else "시간 ${engine.elapsedSeconds}초 · 개척 ${engine.progressPercent}%"
        canvas.drawText(sub, w / 2f, h * 0.43f, textPaint)

        textPaint.textSize = d * 0.04f
        textPaint.color = Color.parseColor("#C2AE90")
        canvas.drawText("${engine.difficulty.label} (${engine.difficulty.tier}) · ${engine.mode.label}", w / 2f, h * 0.50f, textPaint)

        val btnW = d * 0.58f
        val btnH = d * 0.115f
        val gap = d * 0.025f
        val x0 = w / 2f - btnW / 2f
        val y1 = h * 0.56f
        addOverlayButton(canvas, RectF(x0, y1, x0 + btnW, y1 + btnH), "다시 출정", true, d * 0.048f) {
            sfx.playClick()
            startNewGame()
        }
        addOverlayButton(canvas, RectF(x0, y1 + btnH + gap, x0 + btnW, y1 + btnH * 2 + gap), "전장 보기", false, d * 0.045f) {
            sfx.playClick()
            overlay = Overlay.NONE
            invalidate()
        }
    }

    private fun drawStatsOverlay(canvas: Canvas, w: Float, h: Float, d: Float) {
        drawOverlayBase(canvas, w, h, d, "왕실 연대기")

        textPaint.textSize = d * 0.04f
        textPaint.color = Color.parseColor("#E3C070")
        canvas.drawText("연승 ${prefs.currentStreak} · 최고 ${prefs.bestStreak} · ${engine.mode.label}", w / 2f, h * 0.22f, textPaint)

        var y = h * 0.30f
        val rowStep = d * 0.105f
        for (diff in Difficulty.entries) {
            val wins = prefs.getWins(diff, engine.mode)
            val played = prefs.getPlayed(diff, engine.mode)
            val best = prefs.getBestTime(diff, engine.mode)
            val bestStr = if (best != null) "${best}s" else "--"

            textPaint.textSize = d * 0.04f
            textPaint.color = Color.parseColor("#F5E3BE")
            canvas.drawText("${diff.tier}  ${wins}/${played}승  ·  최고 $bestStr", w / 2f, y, textPaint)
            y += rowStep
        }

        val btnW = d * 0.50f
        val btnH = d * 0.11f
        val x0 = w / 2f - btnW / 2f
        val by = h * 0.75f
        addOverlayButton(canvas, RectF(x0, by, x0 + btnW, by + btnH), "돌아가기", true, d * 0.045f) {
            sfx.playClick()
            overlay = Overlay.MENU
            invalidate()
        }
    }

    private fun handleOverlayTap(x: Float, y: Float) {
        for ((rect, action) in overlayBtnRects) {
            if (rect.contains(x, y)) {
                action()
                return
            }
        }
    }

    // --- Minimal Crisp Vector Medieval Icons (Canvas, Zero Bitmaps) ---

    private fun drawMiniMine(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        // Fuse
        strokePaint.color = Color.parseColor("#D4A156")
        strokePaint.strokeWidth = max(1.5f, r * 0.22f)
        canvas.drawLine(cx + r * 0.18f, cy - r * 0.85f, cx + r * 0.78f, cy - r * 1.1f, strokePaint)
        // Ember spark
        fillPaint.color = Color.parseColor("#FF9E2C")
        canvas.drawCircle(cx + r * 0.82f, cy - r * 1.1f, r * 0.28f, fillPaint)
        fillPaint.color = Color.parseColor("#FFF0A6")
        canvas.drawCircle(cx + r * 0.82f, cy - r * 1.1f, r * 0.13f, fillPaint)
        // Iron sphere
        fillPaint.color = Color.parseColor("#241D1B")
        canvas.drawCircle(cx, cy + r * 0.08f, r * 0.88f, fillPaint)
        fillPaint.color = Color.parseColor("#544A43")
        canvas.drawCircle(cx - r * 0.28f, cy - r * 0.22f, r * 0.24f, fillPaint)
        // Glowing rune core
        fillPaint.color = Color.parseColor("#D13A2E")
        canvas.drawCircle(cx, cy + r * 0.08f, r * 0.30f, fillPaint)
        fillPaint.color = Color.parseColor("#FFC454")
        canvas.drawCircle(cx, cy + r * 0.08f, r * 0.14f, fillPaint)
    }

    private fun drawMiniFlag(canvas: Canvas, cx: Float, cy: Float, r: Float, warded: Boolean) {
        // Pedestal
        fillPaint.color = Color.parseColor("#3E322A")
        canvas.drawRect(cx - r * 0.55f, cy + r * 0.62f, cx + r * 0.35f, cy + r * 0.88f, fillPaint)
        // Pole
        fillPaint.color = Color.parseColor("#D7AF5A")
        canvas.drawRect(cx - r * 0.35f, cy - r * 0.82f, cx - r * 0.12f, cy + r * 0.72f, fillPaint)
        // Pennant triangle
        tmpPath.reset()
        tmpPath.moveTo(cx - r * 0.15f, cy - r * 0.78f)
        tmpPath.lineTo(cx + r * 0.82f, cy - r * 0.32f)
        tmpPath.lineTo(cx - r * 0.15f, cy + r * 0.18f)
        tmpPath.close()
        fillPaint.color = if (warded) Color.parseColor("#3B8EE0") else Color.parseColor("#CF3028")
        canvas.drawPath(tmpPath, fillPaint)
        // Gold emblem dot
        fillPaint.color = Color.parseColor("#F8DC8C")
        canvas.drawCircle(cx + r * 0.18f, cy - r * 0.30f, r * 0.16f, fillPaint)
    }

    private fun drawMiniPickaxe(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        strokePaint.color = Color.parseColor("#A3703B")
        strokePaint.strokeWidth = max(2f, r * 0.28f)
        canvas.drawLine(cx - r * 0.65f, cy + r * 0.65f, cx + r * 0.48f, cy - r * 0.48f, strokePaint)

        tmpPath.reset()
        tmpPath.moveTo(cx - r * 0.28f, cy - r * 0.78f)
        tmpPath.quadTo(cx + r * 0.52f, cy - r * 0.68f, cx + r * 0.78f, cy + r * 0.15f)
        tmpPath.lineTo(cx + r * 0.48f, cy + r * 0.20f)
        tmpPath.quadTo(cx + r * 0.28f, cy - r * 0.36f, cx - r * 0.30f, cy - r * 0.46f)
        tmpPath.close()
        fillPaint.color = Color.parseColor("#D5DCE2")
        canvas.drawPath(tmpPath, fillPaint)
    }

    private fun drawMiniShield(canvas: Canvas, cx: Float, cy: Float, r: Float, active: Boolean) {
        tmpPath.reset()
        tmpPath.moveTo(cx, cy - r)
        tmpPath.lineTo(cx + r * 0.85f, cy - r * 0.65f)
        tmpPath.lineTo(cx + r * 0.72f, cy + r * 0.18f)
        tmpPath.quadTo(cx + r * 0.4f, cy + r * 0.75f, cx, cy + r)
        tmpPath.quadTo(cx - r * 0.4f, cy + r * 0.75f, cx - r * 0.72f, cy + r * 0.18f)
        tmpPath.lineTo(cx - r * 0.85f, cy - r * 0.65f)
        tmpPath.close()
        fillPaint.color = if (active) Color.parseColor("#2E7AC7") else Color.parseColor("#4B4540")
        canvas.drawPath(tmpPath, fillPaint)
        strokePaint.color = if (active) Color.parseColor("#F5D378") else Color.parseColor("#756B63")
        strokePaint.strokeWidth = max(1.4f, r * 0.14f)
        canvas.drawPath(tmpPath, strokePaint)
    }

    private fun drawMiniCrown(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        tmpPath.reset()
        tmpPath.moveTo(cx - r * 0.9f, cy + r * 0.55f)
        tmpPath.lineTo(cx - r * 0.95f, cy - r * 0.45f)
        tmpPath.lineTo(cx - r * 0.38f, cy + r * 0.05f)
        tmpPath.lineTo(cx, cy - r * 0.75f)
        tmpPath.lineTo(cx + r * 0.38f, cy + r * 0.05f)
        tmpPath.lineTo(cx + r * 0.95f, cy - r * 0.45f)
        tmpPath.lineTo(cx + r * 0.9f, cy + r * 0.55f)
        tmpPath.close()
        fillPaint.color = Color.parseColor("#F4C44E")
        canvas.drawPath(tmpPath, fillPaint)
        fillPaint.color = Color.parseColor("#D9372C")
        canvas.drawCircle(cx, cy + r * 0.30f, r * 0.15f, fillPaint)
    }

    private fun drawMiniSkull(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        fillPaint.color = Color.parseColor("#DCD0C0")
        canvas.drawCircle(cx, cy - r * 0.1f, r * 0.72f, fillPaint)
        canvas.drawRect(cx - r * 0.42f, cy + r * 0.2f, cx + r * 0.42f, cy + r * 0.72f, fillPaint)
        fillPaint.color = Color.parseColor("#221714")
        canvas.drawCircle(cx - r * 0.28f, cy - r * 0.08f, r * 0.18f, fillPaint)
        canvas.drawCircle(cx + r * 0.28f, cy - r * 0.08f, r * 0.18f, fillPaint)
    }

    // --- Watch-tuned Haptic Feedback ---

    private fun hapticTick() {
        if (!prefs.hapticsEnabled) return
        try {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        } catch (_: Throwable) {}
    }

    private fun hapticFlag() {
        if (!prefs.hapticsEnabled) return
        try {
            val vib = vibrator
            if (vib != null && vib.hasVibrator()) {
                vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        } catch (_: Throwable) {
            try {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            } catch (_: Throwable) {}
        }
    }

    private fun hapticHeavy() {
        if (!prefs.hapticsEnabled) return
        try {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
        } catch (_: Throwable) {}
    }

    private fun hapticExplosion() {
        if (!prefs.hapticsEnabled) return
        try {
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 40, 180), -1))
        } catch (_: Throwable) {}
    }

    private fun hapticVictory() {
        if (!prefs.hapticsEnabled) return
        try {
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 50, 70), -1))
        } catch (_: Throwable) {}
    }
}
