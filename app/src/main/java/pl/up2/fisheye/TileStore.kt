package pl.up2.fisheye

import android.content.Context
import android.content.res.AssetFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Kafelkowy plik mapy .fgc (narzedzia/pbf_do_fgc.py) z poziomami szczegółowości.
 * Indeks kafelków jest w pamięci, a same kafelki doczytywane są w tle z dysku
 * i trzymane w pamięci podręcznej LRU - dzięki temu działa nawet cała Europa (kilka GB).
 */
class TileStore private constructor(
    private val ch: FileChannel,
    private val base: Long,
    val name: String,
    private val keepAlive: Any?,
) {
    val numLevels: Int
    val numClasses: Int
    val baseTile: Double
    val fan: Int
    val levels: Array<Level>

    class Level(val tileSize: Double, n: Int, ncls: Int) {
        val tx = IntArray(n)
        val ty = IntArray(n)
        val offset = LongArray(n)
        val counts = IntArray(n * ncls)
        val map = HashMap<Long, Int>(n * 2)
        fun find(x: Int, y: Int): Int = map[pack(x, y)] ?: -1
    }

    /** Wczytany kafelek. Odcinki: 4 floaty na odcinek, klasami po kolei. */
    class Tile(val level: Int, val idx: Int, val tx: Int, val ty: Int, val buf: ByteBuffer, val first: IntArray, val count: IntArray) {
        val segments = buf.capacity() / 16
        @Volatile var evicted = false
        val floats: FloatArray by lazy { FloatArray(segments * 4).also { (buf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer() as FloatBuffer).get(it) } }
    }

    private val cache = LinkedHashMap<Long, Tile>(256, 0.75f, true)
    private var cachedBytes = 0L
    private val pending = ConcurrentHashMap.newKeySet<Long>()
    private val loader = Executors.newFixedThreadPool(3) { r -> Thread(r, "tile-loader").apply { isDaemon = true } }
    private val pendingCount = AtomicInteger()
    var budgetBytes = 768L shl 20
    @Volatile var onLoaded: () -> Unit = {}

    val loading: Int get() = pendingCount.get()
    val cachedMb: Int get() = synchronized(cache) { (cachedBytes shr 20).toInt() }

    init {
        val h = read(0, 4 + 4 * 3 + 8 + 4 + 32)
        val magic = ByteArray(4).also { h.get(it) }
        require(String(magic) == "FGC2") { "To nie jest plik .fgc" }
        require(h.int == 2) { "Nieobsługiwana wersja pliku" }
        numLevels = h.int
        numClasses = h.int
        baseTile = h.double
        fan = h.int
        val lv = read(h.capacity().toLong(), numLevels * 20)
        levels = Array(numLevels) {
            val ts = lv.double; val n = lv.int; val io = lv.long
            val level = Level(ts, n, numClasses)
            val ib = read(io, n * (16 + 4 * numClasses))
            for (i in 0 until n) {
                level.tx[i] = ib.int; level.ty[i] = ib.int; level.offset[i] = ib.long
                for (k in 0 until numClasses) level.counts[i * numClasses + k] = ib.int
                level.map[pack(level.tx[i], level.ty[i])] = i
            }
            level
        }
    }

    private fun read(pos: Long, len: Int): ByteBuffer {
        val b = ByteBuffer.allocateDirect(len).order(ByteOrder.LITTLE_ENDIAN)
        var p = base + pos
        while (b.hasRemaining()) {
            val n = ch.read(b, p)
            require(n >= 0) { "Nieoczekiwany koniec pliku" }
            p += n
        }
        b.flip()
        return b
    }

    private fun key(level: Int, idx: Int) = (level.toLong() shl 40) or idx.toLong()

    /** Kafelek z pamięci podręcznej albo null - wtedy zlecane jest wczytanie w tle. */
    fun get(level: Int, idx: Int): Tile? {
        val k = key(level, idx)
        synchronized(cache) { cache[k]?.let { return it } }
        if (pending.add(k)) {
            pendingCount.incrementAndGet()
            loader.execute {
                try { load(level, idx, k) } finally { pending.remove(k); pendingCount.decrementAndGet() }
                onLoaded()
            }
        }
        return null
    }

    fun peek(level: Int, idx: Int): Tile? = synchronized(cache) { cache[key(level, idx)] }

    private fun load(level: Int, idx: Int, k: Long) {
        val lv = levels[level]
        val first = IntArray(numClasses)
        val count = IntArray(numClasses)
        var total = 0
        for (c in 0 until numClasses) {
            first[c] = total
            count[c] = lv.counts[idx * numClasses + c]
            total += count[c]
        }
        val buf = read(lv.offset[idx], total * 16)
        val tile = Tile(level, idx, lv.tx[idx], lv.ty[idx], buf, first, count)
        synchronized(cache) {
            cache[k] = tile
            cachedBytes += buf.capacity()
            val it = cache.entries.iterator()
            while (cachedBytes > budgetBytes && cache.size > 1 && it.hasNext()) {
                val e = it.next()
                if (e.key == k) continue
                cachedBytes -= e.value.buf.capacity()
                e.value.evicted = true
                it.remove()
            }
        }
    }

    companion object {
        const val EXTERNAL_NAME = "europa.fgc"

        fun pack(x: Int, y: Int) = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)

        /** Duży plik z pamięci telefonu (adb push), a gdy go brak - pomorskie z APK. */
        fun open(ctx: Context): TileStore {
            val ext = ctx.getExternalFilesDir(null)?.let { File(it, EXTERNAL_NAME) }
            if (ext != null && ext.isFile && ext.length() > 0) {
                val raf = RandomAccessFile(ext, "r")
                return TileStore(raf.channel, 0, "${ext.name} (${ext.length() shr 20} MB)", raf)
            }
            val fd: AssetFileDescriptor = ctx.assets.openFd("mapa.fgc")
            val ch = FileInputStream(fd.fileDescriptor).channel
            return TileStore(ch, fd.startOffset, "pomorskie (APK)", fd)
        }
    }
}
