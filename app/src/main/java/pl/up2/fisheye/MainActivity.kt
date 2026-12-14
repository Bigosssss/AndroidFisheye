package pl.up2.fisheye

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {
    private val state = MapState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = Color(Style.BG)) {
                    App(state)
                }
            }
        }
    }
}

@Composable
private fun App(state: MapState) {
    val ctx = LocalContext.current
    var data by remember { mutableStateOf<TileStore?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try { data = withContext(Dispatchers.IO) { TileStore.open(ctx) } } catch (e: Exception) { error = e.toString() }
    }
    GpsUpdates(state)

    val d = data
    if (d == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(error ?: "Ładowanie mapy…", color = Color.White)
        }
        return
    }
    MapScreen(state, d)
}

@Composable
private fun MapScreen(state: MapState, store: TileStore) {
    val stats = remember { FrameStats() }
    var surface by remember { mutableStateOf<MapSurface?>(null) }
    var size by remember { mutableStateOf(IntArraySize(1, 1)) }

    Box(Modifier.fillMaxSize()) {
        key(state.mode) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    stats.reset()
                    val v: View = when (state.mode) {
                        RenderMode.CPU -> CpuMapView(c, state, store, stats)
                        RenderMode.GPU -> GpuMapView(c, state, store, stats)
                    }
                    v.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> size = IntArraySize(view.width, view.height) }
                    surface = v as MapSurface
                    store.onLoaded = { (v as MapSurface).requestRedraw() }
                    v
                },
                update = {
                    // odczyt stanu = subskrypcja; każda zmiana przerysowuje mapę
                    state.cx; state.cy; state.scale; state.magnification; state.focusFrac
                    state.glueFrac; state.fisheyeOn; state.benchmark
                    (it as MapSurface).requestRedraw()
                },
            )
        }

        // gesty: przesuwanie (wyłącza śledzenie GPS) i zoom dwoma palcami
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    if (zoom != 1f) state.scale = (state.scale * zoom).coerceIn(0.00002, 3.0)
                    if (pan != Offset.Zero) {
                        val k = if (state.fisheyeOn) state.magnification else 1f
                        state.follow = false
                        state.cx -= pan.x / (state.scale * k)
                        state.cy += pan.y / (state.scale * k)
                    }
                }
            }
        )

        Overlay(state, size)
        Controls(state, stats, store, Modifier.align(Alignment.TopCenter))
        BottomControls(state, Modifier.align(Alignment.BottomCenter))
    }

    // tryb benchmark: środek krąży po okręgu ~3 km wokół Gdańska, klatka za klatką
    LaunchedEffect(state.benchmark) {
        if (!state.benchmark) return@LaunchedEffect
        state.follow = false
        val ox = state.cx; val oy = state.cy
        val rad = 3000.0 / Geo.cosLat(oy)
        val start = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                val a = (now - start) / 1e9 * 0.4
                state.cx = ox + rad * (cos(a) - 1)
                state.cy = oy + rad * sin(a)
            }
        }
    }
}

private data class IntArraySize(val w: Int, val h: Int)

/** Znacznik GPS (przekształcony jak mapa) i podziałki Focus / Context. */
@Composable
private fun Overlay(state: MapState, size: IntArraySize) {
    Canvas(Modifier.fillMaxSize()) {
        val fish = state.fisheye(size.w, size.h)
        val c = Offset(this.size.width / 2f, this.size.height / 2f)
        val lat = state.gpsLat; val lon = state.gpsLon
        if (lat != null && lon != null) {
            val dx = ((Geo.mercX(lon) - state.cx) * state.scale).toFloat()
            val dy = ((Geo.mercY(lat) - state.cy) * state.scale).toFloat()
            val r = sqrt(dx * dx + dy * dy)
            val f = if (r > 1e-3f) fish.forward(r) / r else fish.m
            val p = Offset(c.x + dx * f, c.y - dy * f)
            val accPx = (state.gpsAcc / state.metersPerPixel() * fish.angularScale(r)).toFloat()
            drawCircle(Color(0x332E9BFF), radius = accPx.coerceAtLeast(10f), center = p)
            drawCircle(Color.White, radius = 11f, center = p)
            drawCircle(Color(0xFF2E9BFF), radius = 8f, center = p)
        }
        drawLine(Color(0x88FFFFFF), c - Offset(14f, 0f), c + Offset(14f, 0f), 2f)
        drawLine(Color(0x88FFFFFF), c - Offset(0f, 14f), c + Offset(0f, 14f), 2f)
    }
}

/** Podziałki metryczne (zad. 3): osobna dla Focus (skala ×M) i dla Context. */
@Composable
private fun ScaleBars(state: MapState) {
    val mpp = state.metersPerPixel()
    val m = if (state.fisheyeOn) state.magnification.toDouble() else 1.0
    val density = LocalDensity.current
    @Composable
    fun bar(label: String, mppLocal: Double) {
        val meters = Geo.niceStep(mppLocal * 200)
        val px = (meters / mppLocal).toFloat()
        Column(Modifier.padding(end = 20.dp)) {
            Text("$label ${Geo.fmtMeters(meters)}", color = Color.White, fontSize = 11.sp)
            Canvas(Modifier.size(width = with(density) { px.toDp() }, height = 8.dp)) {
                drawLine(Color.White, Offset(0f, 6f), Offset(px, 6f), 3f)
                drawLine(Color.White, Offset(0f, 0f), Offset(0f, 8f), 3f)
                drawLine(Color.White, Offset(px, 0f), Offset(px, 8f), 3f)
            }
        }
    }
    Row(Modifier.padding(vertical = 4.dp)) {
        if (state.fisheyeOn) bar("Focus", mpp / m)
        bar("Context", mpp)
    }
}
@Composable
private fun Controls(state: MapState, stats: FrameStats, store: TileStore, modifier: Modifier) {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(300); tick++ } }
    Column(
        modifier.statusBarsPadding().padding(8.dp)
            .background(Color(0xCC10141C), RoundedCornerShape(12.dp)).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SingleChoiceSegmentedButtonRow {
            RenderMode.entries.forEachIndexed { i, mode ->
                SegmentedButton(
                    selected = state.mode == mode,
                    onClick = { state.mode = mode },
                    shape = SegmentedButtonDefaults.itemShape(i, RenderMode.entries.size),
                ) { Text(if (mode == RenderMode.CPU) "CPU (Canvas)" else "GPU (shader)") }
            }
        }
        tick.let {
            Text(
                "klatka %.1f ms   %.0f FPS   odcinki %,d".format(stats.frameMs, stats.fps, stats.segments),
                color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                "${store.name}  kafelki ${stats.tiles}  wczytuję ${store.loading}  cache ${store.cachedMb} MB",
                color = Color(0xFFB0B8C8), fontFamily = FontFamily.Monospace, fontSize = 10.sp,
            )
        }
        val lat = state.gpsLat
        Text(
            if (lat != null) "GPS %.5f, %.5f ±%.0f m".format(lat, state.gpsLon, state.gpsAcc) else "GPS: czekam na sygnał…",
            color = Color(0xFFB0B8C8), fontSize = 11.sp,
        )
    }
}

@Composable
private fun BottomControls(state: MapState, modifier: Modifier) {
    Column(
        modifier.navigationBarsPadding().padding(8.dp).fillMaxWidth()
            .background(Color(0xCC10141C), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        ScaleBars(state)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Powiększenie M = %.1f".format(state.magnification), color = Color.White, fontSize = 12.sp, modifier = Modifier.width(140.dp))
            Slider(state.magnification, { state.magnification = it }, valueRange = 1f..10f)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Focus %.0f%%".format(state.focusFrac * 100), color = Color.White, fontSize = 12.sp, modifier = Modifier.width(140.dp))
            Slider(state.focusFrac, {
                state.focusFrac = it
                if (state.glueFrac < it + 0.05f) state.glueFrac = it + 0.05f
            }, valueRange = 0.08f..0.45f)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Glue %.0f%%".format(state.glueFrac * 100), color = Color.White, fontSize = 12.sp, modifier = Modifier.width(140.dp))
            Slider(state.glueFrac, { state.glueFrac = it.coerceAtLeast(state.focusFrac + 0.05f) }, valueRange = 0.13f..0.7f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(state.fisheyeOn, { state.fisheyeOn = !state.fisheyeOn }, label = { Text("Rybie oko") })
            FilterChip(state.follow, {
                state.follow = !state.follow
                val lat = state.gpsLat; val lon = state.gpsLon
                if (state.follow && lat != null && lon != null) state.setCenterLatLon(lat, lon)
            }, label = { Text("Śledź GPS") })
            FilterChip(state.benchmark, { state.benchmark = !state.benchmark }, label = { Text("Test FPS") })
        }
    }
}

/** Pozycja z modułu GPS telefonu -> gpsCoords (środek przekształcenia). */
@SuppressLint("MissingPermission")
@Composable
private fun GpsUpdates(state: MapState) {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        granted = res[Manifest.permission.ACCESS_FINE_LOCATION] == true || res[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    }
    LaunchedEffect(Unit) {
        if (!granted) launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    DisposableEffect(granted) {
        if (!granted) return@DisposableEffect onDispose { }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val listener = LocationListener { loc: Location ->
            state.gpsLat = loc.latitude
            state.gpsLon = loc.longitude
            state.gpsAcc = loc.accuracy
            if (state.follow && !state.benchmark) state.setCenterLatLon(loc.latitude, loc.longitude)
        }
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { lm.isProviderEnabled(it) }
        providers.forEach { lm.requestLocationUpdates(it, 500L, 0f, listener, Looper.getMainLooper()) }
        providers.firstNotNullOfOrNull { lm.getLastKnownLocation(it) }?.let { listener.onLocationChanged(it) }
        onDispose { lm.removeUpdates(listener) }
    }
}

