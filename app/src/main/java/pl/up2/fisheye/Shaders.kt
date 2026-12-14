package pl.up2.fisheye

/**
 * Shadery OpenGL ES 3.0 dla trybu GPU.
 *
 * Dlaczego nie tylko AGSL (RuntimeShader) z instrukcji? AGSL to wyłącznie shader
 * fragmentów - liczy kolor piksela, więc mógłby jedynie "wygiąć obraz" mapy.
 * Tu przekształcamy samą geometrię z pliku PBF: vertex shader przesuwa każdy
 * wierzchołek drogi funkcją DT(r), a fragment shader wygładza krawędzie przez fwidth.
 * Tło z siatką metryczną to shader fragmentów w stylu przykładu z instrukcji
 * (siatka liczona matematycznie + fwidth), tylko z odwrotnym przekształceniem DT⁻¹.
 */
object Shaders {

    /** DT(r) i DT⁻¹(r') - ta sama matematyka co w Fisheye.kt */
    private const val FISHEYE_GLSL = """
uniform vec4 uFish;     // lb, la, M, h
uniform float uFishOn;

float bz(float t, float a, float b, float c, float d) {
    float u = 1.0 - t;
    return u*u*u*a + 3.0*u*u*t*b + 3.0*u*t*t*c + t*t*t*d;
}

float DT(float r) {
    float lb = uFish.x, la = uFish.y, m = uFish.z, h = uFish.w;
    if (uFishOn < 0.5 || r >= la) return r;
    if (r < lb) return m * r;
    float lo = 0.0, hi = 1.0;
    for (int i = 0; i < 14; i++) {
        float t = 0.5 * (lo + hi);
        if (bz(t, lb, lb + h, la - h, la) < r) lo = t; else hi = t;
    }
    return bz(0.5 * (lo + hi), m * lb, m * lb + m * h, la - h, la);
}

float DTinv(float rp) {
    float lb = uFish.x, la = uFish.y, m = uFish.z, h = uFish.w;
    if (uFishOn < 0.5 || rp >= la) return rp;
    if (rp < m * lb) return rp / m;
    float lo = 0.0, hi = 1.0;
    for (int i = 0; i < 14; i++) {
        float t = 0.5 * (lo + hi);
        if (bz(t, m * lb, m * lb + m * h, la - h, la) < rp) lo = t; else hi = t;
    }
    return bz(0.5 * (lo + hi), lb, lb + h, la - h, la);
}

vec2 fish(vec2 d) {
    float r = length(d);
    if (r < 1e-3) return d * (uFishOn > 0.5 ? uFish.z : 1.0);
    return d * (DT(r) / r);
}
"""

    /**
     * Każdy odcinek drogi to jedna instancja; 4 wierzchołki (rogi prostokąta)
     * są rozsuwane na szerokość linii już PO przekształceniu, w pikselach ekranu.
     */
    const val ROAD_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aCorner;   // x: 0 = A, 1 = B; y: -1/+1 strona linii
layout(location = 1) in vec4 aSeg;      // ax, ay, bx, by - Mercator względem narożnika kafelka
uniform vec2 uTileOffset;               // narożnik kafelka - środek widoku [px Context]
uniform float uScale;                   // px na jednostkę Mercatora
uniform vec2 uHalfRes;                  // połowa rozdzielczości [px]
uniform float uHalfWidth;               // połowa szerokości linii [px]
out float vSide;
""" + FISHEYE_GLSL + """
void main() {
    vec2 a = fish(uTileOffset + aSeg.xy * uScale);
    vec2 b = fish(uTileOffset + aSeg.zw * uScale);
    vec2 dir = b - a;
    float len = length(dir);
    dir = len > 1e-4 ? dir / len : vec2(1.0, 0.0);
    vec2 nrm = vec2(-dir.y, dir.x);
    float w = uHalfWidth + 0.75;        // zapas na wygładzanie
    vec2 p = mix(a, b, aCorner.x)
           + nrm * aCorner.y * w
           + dir * (aCorner.x * 2.0 - 1.0) * uHalfWidth;
    vSide = aCorner.y * w / max(uHalfWidth, 0.5);
    gl_Position = vec4(p / uHalfRes, 0.0, 1.0);
}
"""

    const val ROAD_FS = """#version 300 es
precision highp float;
in float vSide;
uniform vec4 uColor;
out vec4 outColor;
void main() {
    float d = abs(vSide);
    float aa = fwidth(vSide);
    float alpha = 1.0 - smoothstep(1.0 - aa, 1.0 + aa, d);
    outColor = vec4(uColor.rgb * uColor.a * alpha, uColor.a * alpha);
}
"""

    /** pełnoekranowy trójkąt bez bufora wierzchołków */
    const val BG_VS = """#version 300 es
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

    const val BG_FS = """#version 300 es
precision highp float;
uniform vec2 uHalfRes;
uniform float uMpp;        // m w terenie na px Context
uniform float uStep;       // krok siatki [m]
uniform vec2 uGridMod;     // środek widoku mod krok [m] - zakotwiczenie siatki w terenie
out vec4 outColor;
""" + FISHEYE_GLSL + """
void main() {
    vec2 d = gl_FragCoord.xy - uHalfRes;          // oś Y w górę, jak Mercator
    float rp = length(d);
    float r = DTinv(rp);
    vec2 src = rp > 1e-3 ? d * (r / rp) : vec2(0.0);

    // siatka w metrach - ostra dzięki fwidth niezależnie od rozdzielczości
    vec2 q = (src * uMpp + uGridMod) / uStep;
    vec2 g = abs(fract(q - 0.5) - 0.5) / fwidth(q);
    float grid = 1.0 - min(min(g.x, g.y), 1.0);

    vec3 col = vec3(0.043, 0.055, 0.078);
    if (uFishOn > 0.5) {
        float la = uFish.y, fr = uFish.x * uFish.z;
        if (rp < la) col = vec3(0.071, 0.094, 0.149);
        if (rp < fr) col = vec3(0.059, 0.078, 0.125);
        float aa = fwidth(rp);
        float ring = max(1.0 - smoothstep(0.0, 1.5 * aa, abs(rp - fr)) ,
                         0.7 * (1.0 - smoothstep(0.0, 1.5 * aa, abs(rp - la))));
        col = mix(col, vec3(1.0), 0.35 * ring);
    }
    col = mix(col, vec3(0.5, 0.85, 1.0), 0.18 * grid);
    outColor = vec4(col, 1.0);
}
"""
}
