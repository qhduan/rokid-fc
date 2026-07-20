package com.risenav.rokid.fc

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * 游戏列表首页：ROM 列表 + 手柄服务器地址显示。
 * 单色屏优化：纯黑背景白字，选中白色描边框。
 */
class RomListView(
    context: Context,
    private val roms: List<RomStore.Rom>,
    private val serverAddress: String,
    private val onStart: (RomStore.Rom) -> Unit
) : View(context) {

    private var selected = 0
    private var windowTop = 0

    private val bgPaint = Paint().apply { color = Color.BLACK }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 34f; isFakeBoldText = true
    }
    private val itemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 32f
    }
    private val selectedItemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 32f; isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 22f
    }
    private val addrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 24f; isFakeBoldText = true
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3f
    }

    private val paddingX = 40f
    private val listStartY = 128f
    private val rowHeight = 76f
    private val visibleRows = 5

    fun moveUp() = move(-1)
    fun moveDown() = move(1)

    private fun move(dir: Int) {
        if (roms.isEmpty()) return
        selected = (selected + dir).coerceIn(0, roms.size - 1)
        if (selected < windowTop) windowTop = selected
        if (selected > windowTop + visibleRows - 1) windowTop = selected - visibleRows + 1
        windowTop = windowTop.coerceIn(0, maxOf(0, roms.size - visibleRows))
        invalidate()
    }

    fun confirm() {
        roms.getOrNull(selected)?.let(onStart)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        canvas.drawText("眼镜FC", paddingX, 76f, titlePaint)

        if (roms.isEmpty()) {
            canvas.drawText("暂无游戏，请用手机打开下方地址上传 .nes", paddingX, listStartY + 40f, subPaint)
        }

        val end = minOf(windowTop + visibleRows, roms.size)
        for (i in windowTop until end) {
            val y = listStartY + (i - windowTop) * rowHeight
            val isSel = i == selected
            if (isSel) {
                val rect = RectF(paddingX - 16f, y - 46f, w - paddingX + 16f, y + rowHeight - 54f)
                canvas.drawRoundRect(rect, 10f, 10f, borderPaint)
            }
            val paint = if (isSel) selectedItemPaint else itemPaint
            canvas.drawText(ellipsize(roms[i].title, paint, w - paddingX * 2), paddingX, y, paint)
        }

        // 底部：手柄服务器地址
        if (serverAddress.isNotEmpty()) {
            canvas.drawText("手机打开手柄:", paddingX, h - 64f, subPaint)
            canvas.drawText(serverAddress, paddingX, h - 28f, addrPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val index = hitTest(event.y)
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                if (index >= 0 && index != selected) { selected = index; invalidate() }
            }
            MotionEvent.ACTION_UP -> {
                if (index >= 0) { selected = index; confirm() }
            }
        }
        return true
    }

    private fun hitTest(y: Float): Int {
        if (y < listStartY - 46f) return -1
        val index = windowTop + ((y - listStartY + 46f) / rowHeight).toInt()
        return if (index in roms.indices && index < windowTop + visibleRows) index else -1
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0 || paint.measureText(text) <= maxWidth) return text
        var t = text
        while (t.length > 1 && paint.measureText("$t…") > maxWidth) t = t.dropLast(1)
        return "$t…"
    }
}
