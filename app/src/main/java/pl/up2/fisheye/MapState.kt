package pl.up2.fisheye

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

enum class RenderMode { CPU, GPU }

/** Stan mapy współdzielony przez UI (Compose), widok CPU i wątek OpenGL. */
class MapState {
    var mode by mutableStateOf(RenderMode.GPU)

    /** środek widoku = środek rybiego oka, Web Mercator [m] */
    var cx by mutableDoubleStateOf(Geo.mercX(18.6466))
    var cy by mutableDoubleStateOf(Geo.mercY(54.3520))
    /** piksele na jednostkę Mercatora w strefie Context */
    var scale by mutableDoubleStateOf(0.03)

    var magnification by mutableFloatStateOf(4f)
    var focusFrac by mutableFloatStateOf(0.26f)   // promień Focus / min(szer, wys)
    var glueFrac by mutableFloatStateOf(0.44f)    // promień Glue / min(szer, wys)
    var fisheyeOn by mutableStateOf(true)

    var follow by mutableStateOf(true)
    var gpsLat by mutableStateOf<Double?>(null)
    var gpsLon by mutableStateOf<Double?>(null)
    var gpsAcc by mutableFloatStateOf(0f)

    var benchmark by mutableStateOf(false)

    fun fisheye(w: Int, h: Int): Fisheye {
        val d = min(w, h).toFloat()
        val focus = focusFrac * d
        val glue = max(glueFrac * d, focus + 8f)
        return Fisheye(magnification, focus, glue, fisheyeOn)
    }

    /** metry w terenie na piksel w strefie Context */
    fun metersPerPixel(): Double = Geo.cosLat(cy) / scale

    fun setCenterLatLon(lat: Double, lon: Double) {
        cx = Geo.mercX(lon); cy = Geo.mercY(lat)
    }
}

object Geo {
    const val R = 6378137.0
    fun mercX(lon: Double) = R * lon * PI / 180.0
    fun mercY(lat: Double) = R * ln(tan(PI / 4 + lat * PI / 360.0))
    fun lat(y: Double) = (2.0 * atan(exp(y / R)) - PI / 2) * 180.0 / PI
    fun cosLat(y: Double) = cos(lat(y) * PI / 180.0)

    /** "ładny" krok podziałki: 1, 2, 5 · 10^n */
    fun niceStep(v: Double): Double {
        val e = 10.0.pow(floor(log10(v)))
        val f = v / e
        return e * when {
            f < 1.5 -> 1.0
            f < 3.5 -> 2.0
            f < 7.5 -> 5.0
            else -> 10.0
        }
    }

    fun fmtMeters(m: Double) = if (m >= 1000) "${(m / 1000).let { if (it % 1.0 == 0.0) it.toInt().toString() else "%.1f".format(it) }} km" else "${m.toInt()} m"
}

/** Wygląd klas obiektów (indeksy jak w pbf_do_fgc.py). */
object Style {
    const val BG = 0xFF0B0E14.toInt()
    /** kolejność rysowania: woda na spodzie, autostrady na wierzchu */
    val order = intArrayOf(8, 7, 5, 4, 3, 2, 6, 1, 0)
    /** klasa jest rysowana, gdy lokalna skala (m/px) jest mniejsza niż próg */
    val maxMpp = floatArrayOf(Float.MAX_VALUE, 400f, 150f, 60f, 15f, 5f, 200f, Float.MAX_VALUE, 8f)
    /** szerokość linii w dp */
    val widthDp = floatArrayOf(2.6f, 2.2f, 1.8f, 1.4f, 1.1f, 0.8f, 1.1f, 1.0f, 0.7f)
    val color = intArrayOf(
        0xFFF0A040.toInt(), // autostrady, ekspresowe
        0xFFF2D16B.toInt(), // główne
        0xFFE0E0A8.toInt(), // wojewódzkie
        0xFFC8C8C8.toInt(), // powiatowe
        0xFF8E92A3.toInt(), // lokalne
        0xFF555A68.toInt(), // dojazdowe
        0xFFB57CF0.toInt(), // kolej
        0xFF3FA7F5.toInt(), // woda: wybrzeże, rzeki, duże jeziora
        0xFF2A6CA6.toInt(), // strumienie, małe zbiorniki
    )

    /** poziom szczegółowości (LOD) potrzebny dla lokalnej skali m/px */
    fun lodFor(mpp: Float): Int = when {
        mpp < 25f -> 0
        mpp < 200f -> 1
        mpp < 1600f -> 2
        else -> 3
    }
}

/**
 * Wybór kafelków do narysowania - wspólny dla CPU i GPU, żeby oba tryby rysowały
 * dokładnie te same odcinki.
 *
 * Hierarchia kafelków (8×8 dzieci na poziom) przechodzona jest od najgrubszego LOD.
 * Lokalna skala zależy od rybiego oka: w Focus mapa jest M razy większa, więc tam
 * schodzimy do drobniejszych kafelków i klas; w Glue skala kątowa maleje od M do 1
 * (uproszczona generalizacja z rozdz. 4.3 artykułu); w Context zostają grube LOD.
 * Brakujący (jeszcze wczytywany) kafelek zastępowany jest wczytanym przodkiem.
 */
class Planner(private val store: TileStore) {
    private class Item(var tile: TileStore.Tile, var mpp: Float, var offX: Float, var offY: Float)

    private val items = ArrayList<Item>()
    private val used = HashSet<TileStore.Tile>()
    var tilesDrawn = 0; private set

    fun interface Visitor {
        /** offX/offY: narożnik kafelka minus środek widoku, w pikselach Context (oś Y w górę) */
        fun draw(tile: TileStore.Tile, cls: Int, first: Int, count: Int, offX: Float, offY: Float)
    }

    private var cx = 0.0; private var cy = 0.0; private var s = 0.0
    private var vx0 = 0.0; private var vx1 = 0.0; private var vy0 = 0.0; private var vy1 = 0.0
    private var mppContext = 0f
    private lateinit var fish: Fisheye

    fun plan(state: MapState, w: Int, h: Int, fish: Fisheye, visitor: Visitor) {
        this.fish = fish
        s = state.scale; cx = state.cx; cy = state.cy
        val halfW = w / 2.0 / s; val halfH = h / 2.0 / s
        vx0 = cx - halfW; vx1 = cx + halfW; vy0 = cy - halfH; vy1 = cy + halfH
        mppContext = state.metersPerPixel().toFloat()
        items.clear(); used.clear()

        val top = store.numLevels - 1
        val T = store.levels[top].tileSize
        val m = margin(top)
        for (tx in floor((vx0 - m) / T).toInt()..floor((vx1 + m) / T).toInt())
            for (ty in floor((vy0 - m) / T).toInt()..floor((vy1 + m) / T).toInt())
                visit(top, tx, ty)
        tilesDrawn = items.size

        for (cls in Style.order) {
            val lim = Style.maxMpp[cls]
            for (it in items) {
                val t = it.tile
                if (it.mpp > lim || t.count[cls] == 0) continue
                visitor.draw(t, cls, t.first[cls], t.count[cls], it.offX, it.offY)
            }
        }
    }

    /** odcinki przypisane są do kafelka po środku, więc mogą wystawać o pół długości */
    private fun margin(level: Int) = 125.0 * Math.pow(store.fan.toDouble(), level.toDouble()) + 5.0

    private fun visit(level: Int, tx: Int, ty: Int) {
        val T = store.levels[level].tileSize
        val mg = margin(level)
        val x0 = tx * T - mg; val x1 = (tx + 1) * T + mg
        val y0 = ty * T - mg; val y1 = (ty + 1) * T + mg
        // DT(r) >= r, więc widoczne są tylko punkty z prostokąta ekranu w skali Context
        if (x1 <= vx0 || x0 >= vx1 || y1 <= vy0 || y0 >= vy1) return
        val dx = max(max(x0 - cx, cx - x1), 0.0)
        val dy = max(max(y0 - cy, cy - y1), 0.0)
        val rPx = (sqrt(dx * dx + dy * dy) * s).toFloat()
        val mpp = mppContext / fish.angularScale(rPx)
        if (level > 0 && Style.lodFor(mpp) < level) {
            val f = store.fan
            for (i in 0 until f) for (j in 0 until f) visit(level - 1, tx * f + i, ty * f + j)
            return
        }
        val idx = store.levels[level].find(tx, ty)
        if (idx < 0) return
        val tile = store.get(level, idx) ?: fallback(level, tx, ty) ?: return
        if (!used.add(tile)) return
        val tl = store.levels[tile.level].tileSize
        items += Item(tile, mpp, ((tile.tx * tl - cx) * s).toFloat(), ((tile.ty * tl - cy) * s).toFloat())
    }

    /** najbliższy wczytany przodek - pokazywany, dopóki właściwy kafelek się nie wczyta */
    private fun fallback(level: Int, tx: Int, ty: Int): TileStore.Tile? {
        var x = tx; var y = ty
        for (l in level + 1 until store.numLevels) {
            x = Math.floorDiv(x, store.fan); y = Math.floorDiv(y, store.fan)
            val i = store.levels[l].find(x, y)
            if (i >= 0) store.peek(l, i)?.let { return it }
        }
        return null
    }
}
/** Pomiar czasu klatki - zapisywany z wątku rysującego, czytany przez UI. */
class FrameStats {
    @Volatile var frameMs = 0f; private set
    @Volatile var fps = 0f; private set
    @Volatile var segments = 0; private set
    @Volatile var tiles = 0
    private var lastNs = 0L

    fun record(workNs: Long, segs: Int) {
        val now = System.nanoTime()
        frameMs = if (frameMs == 0f) workNs / 1e6f else frameMs * 0.85f + workNs / 1e6f * 0.15f
        if (lastNs != 0L) {
            val dt = (now - lastNs) / 1e9f
            if (dt in 0.0001f..1f) fps = if (fps == 0f) 1f / dt else fps * 0.85f + 0.15f / dt
            else fps = 0f
        }
        lastNs = now
        segments = segs
    }

    fun reset() { frameMs = 0f; fps = 0f; lastNs = 0L }
}
