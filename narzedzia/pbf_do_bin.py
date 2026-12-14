"""
Konwersja ekstraktu OSM (.osm.pbf z Geofabrik) do kompaktowego pliku binarnego
z odcinkami linii (drogi, koleje, woda) w kafelkach Web Mercator.

Użycie:
    python pbf_do_bin.py dane/pomorskie-latest.osm.pbf app/src/main/assets/mapa.bin

Format pliku (little-endian), wersja 1:
    char[4]  magic = "FGCM"
    u32      wersja = 1
    f64      rozmiar kafelka (jednostki Mercatora, ~metry na równiku)
    u32      liczba klas
    u32      liczba kafelków
    f64[4]   minX, minY, maxX, maxY (Mercator)
    kafelki: i32 tx, i32 ty, potem dla każdej klasy (u32 pierwszy_odcinek, u32 liczba)
    odcinki: f32 ax, ay, bx, by  - współrzędne względem narożnika kafelka (tx*T, ty*T)

Odcinki są posortowane: kafelek -> klasa, więc każda para (kafelek, klasa)
to ciągły zakres - jedno wywołanie rysujące w OpenGL.

Dla całej Europy / świata: ten sam format, ale skrypt trzeba by przerobić na
strumieniowy zapis kafelków (teraz trzyma wszystko w RAM) i dodać poziomy LOD.
"""
import math
import struct
import sys
import time
from collections import defaultdict

import numpy as np
import osmium
import shapely

R = 6378137.0
TILE = 16384.0          # ~9.6 km w terenie na 54°N
MAX_SEG = 250.0         # dłuższe odcinki dzielimy, żeby ładnie wyginały się w Glue
SIMPLIFY = 2.5          # tolerancja Douglasa-Peuckera w jednostkach Mercatora (~1.5 m)

KLASY = [
    "autostrady",      # 0 motorway, trunk
    "glowne",          # 1 primary
    "wojewodzkie",     # 2 secondary
    "powiatowe",       # 3 tertiary
    "lokalne",         # 4 residential, unclassified, living_street
    "dojazdowe",       # 5 service, track, pedestrian
    "kolej",           # 6 railway
    "woda",            # 7 coastline, rivers, lakes
]

HIGHWAY = {
    "motorway": 0, "motorway_link": 0, "trunk": 0, "trunk_link": 0,
    "primary": 1, "primary_link": 1,
    "secondary": 2, "secondary_link": 2,
    "tertiary": 3, "tertiary_link": 3,
    "residential": 4, "unclassified": 4, "living_street": 4, "road": 4,
    "service": 5, "track": 5, "pedestrian": 5,
}
RAIL = {"rail", "light_rail", "tram", "subway", "narrow_gauge"}
WATERWAY = {"river", "canal", "stream"}


def merkator(lon, lat):
    lat = max(min(lat, 85.05112878), -85.05112878)
    x = R * math.radians(lon)
    y = R * math.log(math.tan(math.pi / 4 + math.radians(lat) / 2))
    return x, y


def klasa(tags):
    hw = tags.get("highway")
    if hw in HIGHWAY:
        if tags.get("area") == "yes":
            return None
        return HIGHWAY[hw]
    rw = tags.get("railway")
    if rw in RAIL and tags.get("service") is None:
        return 6
    if tags.get("natural") == "coastline":
        return 7
    if tags.get("waterway") in WATERWAY:
        return 7
    if tags.get("natural") == "water":
        return 7
    return None


class Zbieracz(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.linie = []   # (klasa, ndarray Nx2)
        self.pominiete = 0

    def way(self, w):
        k = klasa(w.tags)
        if k is None:
            return
        pts = []
        for n in w.nodes:
            loc = n.location
            if not loc.valid():
                self.pominiete += 1
                return
            pts.append(merkator(loc.lon, loc.lat))
        if len(pts) >= 2:
            self.linie.append((k, np.asarray(pts, dtype=np.float64)))


def main(src, dst):
    t0 = time.time()
    h = Zbieracz()
    h.apply_file(src, locations=True, idx="flex_mem")
    print(f"wczytano {len(h.linie)} linii w {time.time() - t0:.1f}s (pominiete: {h.pominiete})")

    # uproszczenie Douglasa-Peuckera (shapely, wektorowo)
    coords = np.vstack([p for _, p in h.linie])
    idx = np.repeat(np.arange(len(h.linie)), [len(p) for _, p in h.linie])
    geoms = shapely.linestrings(coords, indices=idx)
    geoms = shapely.simplify(geoms, SIMPLIFY, preserve_topology=False)
    klasy = [k for k, _ in h.linie]

    kafelki = defaultdict(lambda: [[] for _ in KLASY])
    minx = miny = math.inf
    maxx = maxy = -math.inf
    nseg = 0
    for k, g in zip(klasy, geoms):
        c = shapely.get_coordinates(g)
        if len(c) < 2:
            continue
        a = c[:-1]
        b = c[1:]
        d = np.hypot(*(b - a).T)
        # podział długich odcinków
        n = np.maximum(1, np.ceil(d / MAX_SEG)).astype(int)
        if n.max() > 1:
            aa, bb = [], []
            for i in range(len(a)):
                t = np.linspace(0.0, 1.0, n[i] + 1)[:, None]
                p = a[i] + (b[i] - a[i]) * t
                aa.append(p[:-1])
                bb.append(p[1:])
            a = np.vstack(aa)
            b = np.vstack(bb)
        mid = (a + b) * 0.5
        tx = np.floor(mid[:, 0] / TILE).astype(np.int64)
        ty = np.floor(mid[:, 1] / TILE).astype(np.int64)
        minx = min(minx, c[:, 0].min()); maxx = max(maxx, c[:, 0].max())
        miny = min(miny, c[:, 1].min()); maxy = max(maxy, c[:, 1].max())
        for key in set(zip(tx.tolist(), ty.tolist())):
            m = (tx == key[0]) & (ty == key[1])
            org = np.array([key[0] * TILE, key[1] * TILE])
            seg = np.hstack([a[m] - org, b[m] - org]).astype(np.float32)
            kafelki[key][k].append(seg)
            nseg += len(seg)

    print(f"odcinkow: {nseg}, kafelkow: {len(kafelki)}")

    keys = sorted(kafelki.keys())
    tabela = bytearray()
    dane = []
    first = 0
    for key in keys:
        tabela += struct.pack("<ii", *key)
        for k in range(len(KLASY)):
            parts = kafelki[key][k]
            arr = np.vstack(parts) if parts else np.zeros((0, 4), np.float32)
            tabela += struct.pack("<II", first, len(arr))
            first += len(arr)
            dane.append(arr)

    with open(dst, "wb") as f:
        f.write(b"FGCM")
        f.write(struct.pack("<IdII", 1, TILE, len(KLASY), len(keys)))
        f.write(struct.pack("<dddd", minx, miny, maxx, maxy))
        f.write(tabela)
        for arr in dane:
            f.write(np.ascontiguousarray(arr, dtype="<f4").tobytes())

    per = defaultdict(int)
    for key in keys:
        for k in range(len(KLASY)):
            per[KLASY[k]] += sum(len(p) for p in kafelki[key][k])
    for name, cnt in per.items():
        print(f"  {name:12s} {cnt:>9d}")
    print(f"zapisano {dst} w {time.time() - t0:.1f}s")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
