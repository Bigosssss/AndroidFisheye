package pl.up2.fisheye

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Tryb CPU: każdy wierzchołek każdej drogi przekształcany jest funkcją DT(r)
 * w Kotlinie na głównym wątku, a wynik rysowany przez Canvas.drawLines.
 */
@SuppressLint("ViewConstructor")
class CpuMapView(
    ctx: Context,
    private val state: MapState,
    store: TileStore,
    private val stats: FrameStats,
) : View(ctx), MapSurface {

    private val planner = Planner(store)
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var pts = FloatArray(1 shl 16)

    override fun requestRedraw() = postInvalidateOnAnimation()   // wywoływane też z wątku wczytywania

    override fun onDraw(canvas: Canvas) {
        val t0 = System.nanoTime()
        val w = width; val h = height
        val fish = state.fisheye(w, h)
        val ccx = w / 2f; val ccy = h / 2f
        val s = state.scale.toFloat()

        canvas.drawColor(Style.BG)
        if (fish.enabled) {
            fill.color = 0xFF121826.toInt(); canvas.drawCircle(ccx, ccy, fish.la, fill)
            fill.color = 0xFF0F1420.toInt(); canvas.drawCircle(ccx, ccy, fish.focusR, fill)
        }
        drawGrid(canvas, fish, w, h)

        var drawn = 0
        planner.plan(state, w, h, fish) { tile, cls, first, count, offX, offY ->
            val segs = tile.floats
            val need = count * 4
            if (pts.size < need) pts = FloatArray(need + need / 2)
            var j = 0
            var k = first * 4
            for (i in 0 until count) {
                // punkt A
                var dx = offX + segs[k] * s
                var dy = offY + segs[k + 1] * s
                var r = sqrt(dx * dx + dy * dy)
                var f = if (r > 1e-3f) fish.forward(r) / r else fish.m
                pts[j] = ccx + dx * f; pts[j + 1] = ccy - dy * f
                // punkt B
                dx = offX + segs[k + 2] * s
                dy = offY + segs[k + 3] * s
                r = sqrt(dx * dx + dy * dy)
                f = if (r > 1e-3f) fish.forward(r) / r else fish.m
                pts[j + 2] = ccx + dx * f; pts[j + 3] = ccy - dy * f
                j += 4; k += 4
            }
            line.color = Style.color[cls]
            line.strokeWidth = Style.widthDp[cls] * density
            canvas.drawLines(pts, 0, j, line)
            drawn += count
        }

        if (fish.enabled) {
            line.strokeWidth = 1.2f * density
            line.color = 0x66FFFFFF; canvas.drawCircle(ccx, ccy, fish.focusR, line)
            line.color = 0x44FFFFFF; canvas.drawCircle(ccx, ccy, fish.la, line)
        }
        stats.tiles = planner.tilesDrawn
        stats.record(System.nanoTime() - t0, drawn)
        if (state.benchmark) postInvalidateOnAnimation()
    }

    /** Siatka metryczna w terenie - linie próbkowane co ~12 px i przekształcane jak drogi. */
    private fun drawGrid(canvas: Canvas, fish: Fisheye, w: Int, h: Int) {
        val mpp = state.metersPerPixel()
        val step = Geo.niceStep(mpp * 140)                 // krok w metrach w terenie
        val k = Geo.cosLat(state.cy)
        val s = state.scale
        val ccx = w / 2f; val ccy = h / 2f
        val half = maxOf(w, h) / 2.0 / s * k              // pół ekranu w metrach
        val gx = state.cx * k; val gy = state.cy * k
        val n0x = floor((gx - half) / step); val n1x = ceil((gx + half) / step)
        val n0y = floor((gy - half) / step); val n1y = ceil((gy + half) / step)
        val samples = 1 + (2 * half / (mpp * 12)).toInt()
        val need = ((n1x - n0x + n1y - n0y + 2) * samples * 4).toInt()
        if (pts.size < need) pts = FloatArray(need)
        var j = 0
        fun add(ax: Double, ay: Double, bx: Double, by: Double) {
            var dx = ((ax - gx) / mpp).toFloat(); var dy = ((ay - gy) / mpp).toFloat()
            var r = sqrt(dx * dx + dy * dy); var f = if (r > 1e-3f) fish.forward(r) / r else fish.m
            pts[j++] = ccx + dx * f; pts[j++] = ccy - dy * f
            dx = ((bx - gx) / mpp).toFloat(); dy = ((by - gy) / mpp).toFloat()
            r = sqrt(dx * dx + dy * dy); f = if (r > 1e-3f) fish.forward(r) / r else fish.m
            pts[j++] = ccx + dx * f; pts[j++] = ccy - dy * f
        }
        val ds = 2 * half / (samples - 1)
        var n = n0x
        while (n <= n1x) {
            val x = n * step
            for (i in 0 until samples - 1) add(x, gy - half + i * ds, x, gy - half + (i + 1) * ds)
            n += 1
        }
        n = n0y
        while (n <= n1y) {
            val y = n * step
            for (i in 0 until samples - 1) add(gx - half + i * ds, y, gx - half + (i + 1) * ds, y)
            n += 1
        }
        line.color = 0x2E7FD8FF
        line.strokeWidth = 1f * density
        canvas.drawLines(pts, 0, j, line)
    }
}

/** Wspólny interfejs obu widoków mapy. */
interface MapSurface {
    fun requestRedraw()
}
