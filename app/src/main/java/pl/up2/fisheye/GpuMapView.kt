package pl.up2.fisheye

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Tryb GPU: odcinki każdego wczytanego kafelka leżą w pamięci GPU (osobny VBO na kafelek),
 * a przekształcenie Focus+Glue+Context liczy vertex shader dla każdej klatki.
 * CPU ustawia tylko uniformy (środek, skala, parametry rybiego oka).
 */
@SuppressLint("ViewConstructor")
class GpuMapView(
    ctx: Context,
    state: MapState,
    store: TileStore,
    stats: FrameStats,
) : GLSurfaceView(ctx), MapSurface {

    private val renderer = Renderer(state, store, stats, resources.displayMetrics.density) {
        if (state.benchmark) requestRender()
    }

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun requestRedraw() = requestRender()

    private class Renderer(
        private val state: MapState,
        store: TileStore,
        private val stats: FrameStats,
        private val density: Float,
        private val afterFrame: () -> Unit,
    ) : GLSurfaceView.Renderer {
        private val planner = Planner(store)
        private var w = 1; private var h = 1

        private var road = 0; private var bg = 0
        private val vao = IntArray(2)
        private val cornerVbo = IntArray(1)
        /** VBO kafelków; usuwane, gdy TileStore wyrzuci kafelek z pamięci podręcznej */
        private val vbos = HashMap<TileStore.Tile, Int>()

        private var rTile = 0; private var rScale = 0; private var rHalfRes = 0; private var rHalfW = 0
        private var rColor = 0; private var rFish = 0; private var rFishOn = 0
        private var bHalfRes = 0; private var bMpp = 0; private var bStep = 0; private var bGridMod = 0
        private var bFish = 0; private var bFishOn = 0

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            vbos.clear()
            road = program(Shaders.ROAD_VS, Shaders.ROAD_FS)
            bg = program(Shaders.BG_VS, Shaders.BG_FS)
            rTile = glGetUniformLocation(road, "uTileOffset")
            rScale = glGetUniformLocation(road, "uScale")
            rHalfRes = glGetUniformLocation(road, "uHalfRes")
            rHalfW = glGetUniformLocation(road, "uHalfWidth")
            rColor = glGetUniformLocation(road, "uColor")
            rFish = glGetUniformLocation(road, "uFish")
            rFishOn = glGetUniformLocation(road, "uFishOn")
            bHalfRes = glGetUniformLocation(bg, "uHalfRes")
            bMpp = glGetUniformLocation(bg, "uMpp")
            bStep = glGetUniformLocation(bg, "uStep")
            bGridMod = glGetUniformLocation(bg, "uGridMod")
            bFish = glGetUniformLocation(bg, "uFish")
            bFishOn = glGetUniformLocation(bg, "uFishOn")

            glGenBuffers(1, cornerVbo, 0)
            glGenVertexArrays(2, vao, 0)

            // rogi prostokąta odcinka (triangle strip)
            val corners = floatArrayOf(0f, -1f, 0f, 1f, 1f, -1f, 1f, 1f)
            val cb = ByteBuffer.allocateDirect(corners.size * 4).order(ByteOrder.nativeOrder())
            cb.asFloatBuffer().put(corners)

            glBindVertexArray(vao[0])
            glBindBuffer(GL_ARRAY_BUFFER, cornerVbo[0])
            glBufferData(GL_ARRAY_BUFFER, corners.size * 4, cb, GL_STATIC_DRAW)
            glEnableVertexAttribArray(0)
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 8, 0)
            glEnableVertexAttribArray(1)
            glVertexAttribDivisor(1, 1)
            glBindVertexArray(0)

            glDisable(GL_DEPTH_TEST)
            glEnable(GL_BLEND)
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)   // kolory premultiplied
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            w = width; h = height
            glViewport(0, 0, w, h)
        }

        private fun vboFor(tile: TileStore.Tile): Int {
            vbos[tile]?.let { return it }
            val id = IntArray(1)
            glGenBuffers(1, id, 0)
            glBindBuffer(GL_ARRAY_BUFFER, id[0])
            glBufferData(GL_ARRAY_BUFFER, tile.buf.capacity(), tile.buf.duplicate().rewind(), GL_STATIC_DRAW)
            vbos[tile] = id[0]
            return id[0]
        }

        override fun onDrawFrame(gl: GL10?) {
            val t0 = System.nanoTime()
            // zwolnij VBO kafelków wyrzuconych z pamięci podręcznej
            val it = vbos.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key.evicted) { glDeleteBuffers(1, intArrayOf(e.value), 0); it.remove() }
            }

            val fish = state.fisheye(w, h)
            val fishOn = if (fish.enabled) 1f else 0f
            val mpp = state.metersPerPixel()
            val k = Geo.cosLat(state.cy)

            // tło + siatka metryczna (shader fragmentów, DT⁻¹ na piksel)
            glUseProgram(bg)
            glBindVertexArray(vao[1])
            val step = Geo.niceStep(mpp * 140)
            glUniform2f(bHalfRes, w / 2f, h / 2f)
            glUniform1f(bMpp, mpp.toFloat())
            glUniform1f(bStep, step.toFloat())
            glUniform2f(bGridMod, mod(state.cx * k, step).toFloat(), mod(state.cy * k, step).toFloat())
            glUniform4f(bFish, fish.lb, fish.la, fish.m, fish.h)
            glUniform1f(bFishOn, fishOn)
            glDrawArrays(GL_TRIANGLES, 0, 3)

            // drogi (vertex shader, DT na wierzchołek)
            glUseProgram(road)
            glBindVertexArray(vao[0])
            glUniform1f(rScale, state.scale.toFloat())
            glUniform2f(rHalfRes, w / 2f, h / 2f)
            glUniform4f(rFish, fish.lb, fish.la, fish.m, fish.h)
            glUniform1f(rFishOn, fishOn)
            var lastCls = -1
            var drawn = 0
            planner.plan(state, w, h, fish) { tile, cls, first, count, offX, offY ->
                if (cls != lastCls) {
                    val c = Style.color[cls]
                    glUniform4f(rColor, ((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f, 1f)
                    glUniform1f(rHalfW, Style.widthDp[cls] * density / 2f)
                    lastCls = cls
                }
                glBindBuffer(GL_ARRAY_BUFFER, vboFor(tile))
                glUniform2f(rTile, offX, offY)
                glVertexAttribPointer(1, 4, GL_FLOAT, false, 16, first * 16)
                glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, count)
                drawn += count
            }
            glBindVertexArray(0)

            // glFinish, żeby czas klatki obejmował pracę GPU (uczciwe porównanie z CPU)
            glFinish()
            stats.tiles = planner.tilesDrawn
            stats.record(System.nanoTime() - t0, drawn)
            afterFrame()
        }

        private fun mod(a: Double, b: Double): Double { val r = a % b; return if (r < 0) r + b else r }

        private fun program(vs: String, fs: String): Int {
            val p = glCreateProgram()
            glAttachShader(p, shader(GL_VERTEX_SHADER, vs))
            glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
            glLinkProgram(p)
            val ok = IntArray(1)
            glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "link: " + glGetProgramInfoLog(p) }
            return p
        }

        private fun shader(type: Int, src: String): Int {
            val s = glCreateShader(type)
            glShaderSource(s, src)
            glCompileShader(s)
            val ok = IntArray(1)
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + glGetShaderInfoLog(s) }
            return s
        }
    }
}
