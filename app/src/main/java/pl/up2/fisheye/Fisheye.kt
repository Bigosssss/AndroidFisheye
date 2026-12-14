package pl.up2.fisheye

import kotlin.math.min

/**
 * Funkcja relokacji DT(r) mapy Focus+Glue+Context
 * (D. Yamamoto, M. Murase, N. Takahashi, "Fisheye Map Using Stroke-Based
 * Generalization for Web Map Services", IEICE Trans. Inf.&Syst. E101-D(1), 2018, rys. 4).
 *
 *   r  - odległość punktu od środka (GPS) w pikselach mapy Context (przed przekształceniem)
 *   DT - odległość od środka po przekształceniu (na ekranie)
 *
 *   Focus   r <  lb      : DT(r) = M·r                     (powiększenie bez zniekształceń)
 *   Glue    lb <= r < la : krzywa Béziera B0..B3           (pochłania różnicę skal)
 *   Context r >= la      : DT(r) = r                       (zwykła mapa)
 *
 *   B0 = (lb, M·lb), B3 = (la, la); styczne w B0 i B3 mają nachylenie M i 1,
 *   więc przejście między strefami jest gładkie (klasa C1).
 *
 * Punkt przesuwa się wzdłuż promienia: p' = c + (p - c) · DT(r) / r.
 * Ten sam algorytm jest w shaderze GLSL (Shaders.FISHEYE_GLSL) - tryb GPU.
 */
class Fisheye(
    val m: Float,
    /** promień Focus na ekranie (= M·lb), px */
    val focusR: Float,
    /** zewnętrzny promień Glue (= la), px */
    glueR: Float,
    val enabled: Boolean,
) {
    val la: Float = glueR
    val lb: Float = focusR / m
    /** długość ramion punktów kontrolnych; dobrana tak, by x(t) i y(t) były monotoniczne */
    val h: Float = min((la - lb) / 3f, (la - focusR) / (m + 1f))

    private val x0 = lb;            private val x1 = lb + h;          private val x2 = la - h; private val x3 = la
    private val y0 = focusR;        private val y1 = focusR + m * h;  private val y2 = la - h; private val y3 = la

    private fun bez(t: Float, a: Float, b: Float, c: Float, d: Float): Float {
        val u = 1f - t
        return u * u * u * a + 3f * u * u * t * b + 3f * u * t * t * c + t * t * t * d
    }

    /** DT(r): odległość źródłowa -> ekranowa */
    fun forward(r: Float): Float {
        if (!enabled) return r
        if (r < lb) return m * r
        if (r >= la) return r
        var lo = 0f; var hi = 1f
        repeat(ITER) {
            val t = 0.5f * (lo + hi)
            if (bez(t, x0, x1, x2, x3) < r) lo = t else hi = t
        }
        return bez(0.5f * (lo + hi), y0, y1, y2, y3)
    }

    /** DT⁻¹(r'): odległość ekranowa -> źródłowa (potrzebna dla tła/siatki i dotyku) */
    fun inverse(rp: Float): Float {
        if (!enabled) return rp
        if (rp < focusR) return rp / m
        if (rp >= la) return rp
        var lo = 0f; var hi = 1f
        repeat(ITER) {
            val t = 0.5f * (lo + hi)
            if (bez(t, y0, y1, y2, y3) < rp) lo = t else hi = t
        }
        return bez(0.5f * (lo + hi), x0, x1, x2, x3)
    }

    /** lokalna skala styczna (kątowa) w odległości r - używana do doboru gęstości dróg */
    fun angularScale(r: Float): Float = if (r < 1e-3f) (if (enabled) m else 1f) else forward(r) / r

    companion object {
        const val ITER = 14
    }
}
