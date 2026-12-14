"""
Konwersja dużego ekstraktu OSM (.osm.pbf, np. cała Europa z Geofabrik) do pliku
kafelkowego z poziomami szczegółowości (LOD) dla aplikacji Fisheye.

Użycie:
    python pbf_do_fgc.py WEJSCIE.osm.pbf WYJSCIE.fgc [--tmp KATALOG]

Przebiegi (wszystko strumieniowo, żeby zmieściła się Europa):
  1. filtr     - z PBF zostają tylko drogi/koleje/woda + ich węzły (C++, BackReferenceWriter)
  2. geometria - lokalizacje węzłów w indeksie C++, linie jako WKB -> shapely (wektorowo),
                 Web Mercator, upraszczanie i cięcie na kafelki dla każdego poziomu LOD;
                 odcinki trafiają do plików tymczasowych (po jednym na poziom)
  3. kafelki   - sortowanie odcinków (kafelek, klasa) i zapis pliku .fgc

Poziomy LOD: kafelek L ma bok 16384·8^L m Mercatora (~9,6 km na 54°N dla L0).
  L0: wszystkie klasy, tolerancja 2.5 m      - Focus / duże przybliżenie
  L1: drogi do powiatowych, kolej, woda      - tolerancja 20 m
  L2: autostrady, główne, duża woda          - tolerancja 160 m
  L3: autostrady i duża woda                 - tolerancja 1280 m (widok całej Europy)

Format .fgc (little-endian), wersja 2:
  char[4] "FGC2", u32 wersja, u32 liczba_poziomów, u32 liczba_klas, f64 bok_L0, u32 rozgałęzienie(8)
  f64 minX, minY, maxX, maxY
  dla każdego poziomu: f64 bok_kafelka, u32 liczba_kafelków, u64 offset_indeksu
  ... dane kafelków: odcinki f32 ax, ay, bx, by względem narożnika kafelka, klasami po kolei
  indeks poziomu: i32 tx, i32 ty, u64 offset_danych, u32 liczba_odcinków[liczba_klas]
"""
import argparse
import math
import os
import struct
import time

import numpy as np
import osmium
import shapely
from osmium.filter import EntityFilter, KeyFilter

R = 6378137.0
BASE_TILE = 16384.0
FAN = 8
LEVELS = 4
NCLS = 9
LEVEL_TOL = [2.5, 20.0, 160.0, 1280.0]
LEVEL_MAXSEG = [250.0, 2000.0, 16000.0, 128000.0]
LEVEL_CLASSES = [set(range(NCLS)), {0, 1, 2, 3, 6, 7}, {0, 1, 7}, {0, 7}]

# klasy (jak Style w aplikacji)
# 0 autostrady/ekspresowe  1 główne  2 wojewódzkie  3 powiatowe  4 lokalne
# 5 dojazdowe  6 kolej  7 woda: wybrzeże, rzeki, kanały, jeziora > 1 km²  8 strumienie, małe zbiorniki
HIGHWAY = {
    "motorway": 0, "motorway_link": 0, "trunk": 0, "trunk_link": 0,
    "primary": 1, "primary_link": 1,
    "secondary": 2, "secondary_link": 2,
    "tertiary": 3, "tertiary_link": 3,
    "residential": 4, "unclassified": 4, "living_street": 4, "road": 4,
    "service": 5, "track": 5, "pedestrian": 5,
}
RAIL = {"rail", "light_rail", "tram", "subway", "narrow_gauge"}
WATER_AREA = 9  # tymczasowo: natural=water, klasa 7 lub 8 zależnie od powierzchni

REC = np.dtype([("key", "<i8"), ("cls", "u1"), ("s", "<f4", (4,))])  # 25 B, bez wyrównania
CHUNK = 250_000


def klasa(tags):
    hw = tags.get("highway")
    if hw is not None:
        if hw in HIGHWAY and tags.get("area") != "yes":
            return HIGHWAY[hw]
        return None
    rw = tags.get("railway")
    if rw is not None:
        return 6 if rw in RAIL and tags.get("service") is None else None
    nat = tags.get("natural")
    if nat == "coastline":
        return 7
    ww = tags.get("waterway")
    if ww in ("river", "canal"):
        return 7
    if ww == "stream":
        return 8
    if nat == "water":
        return WATER_AREA
    return None


def log(t0, msg):
    print(f"[{time.time() - t0:7.0f}s] {msg}", flush=True)


# ---------------------------------------------------------------- przebieg 1
def filtruj(src, dst, t0):
    n = 0
    with osmium.BackReferenceWriter(dst, ref_src=src, overwrite=True) as wr:
        fp = osmium.FileProcessor(src, osmium.osm.WAY).with_filter(
            KeyFilter("highway", "railway", "waterway", "natural"))
        for w in fp:
            if klasa(w.tags) is not None:
                wr.add_way(w)
                n += 1
                if n % 5_000_000 == 0:
                    log(t0, f"  filtr: {n:,} linii")
        log(t0, f"  filtr: {n:,} linii, dopisuję węzły…")
    return n


# ---------------------------------------------------------------- przebieg 2
class Geometria:
    def __init__(self, tmpdir):
        self.out = [open(os.path.join(tmpdir, f"lod{L}.rec"), "wb") for L in range(LEVELS)]
        self.counts = [0] * LEVELS
        self.bounds = [math.inf, math.inf, -math.inf, -math.inf]

    def close(self):
        for f in self.out:
            f.close()

    def chunk(self, wkbs, cls):
        cls = np.asarray(cls, dtype=np.int16)
        geoms = shapely.from_wkb(wkbs)
        ll, gi = shapely.get_coordinates(geoms, return_index=True)
        lat = np.clip(ll[:, 1], -85.05112878, 85.05112878)
        xy = np.empty_like(ll)
        xy[:, 0] = R * np.radians(ll[:, 0])
        xy[:, 1] = R * np.log(np.tan(np.pi / 4 + np.radians(lat) / 2))
        b = self.bounds
        b[0] = min(b[0], xy[:, 0].min()); b[1] = min(b[1], xy[:, 1].min())
        b[2] = max(b[2], xy[:, 0].max()); b[3] = max(b[3], xy[:, 1].max())

        # natural=water: powierzchnia pierścienia (wzór Gaussa) w m² -> klasa 7 lub 8
        wa = np.nonzero(cls == WATER_AREA)[0]
        if len(wa):
            same = gi[1:] == gi[:-1]
            cross = np.where(same, xy[:-1, 0] * xy[1:, 1] - xy[1:, 0] * xy[:-1, 1], 0.0)
            area = np.zeros(len(cls))
            np.add.at(area, gi[:-1], cross)
            k = np.cos(np.radians(lat))
            kk = np.zeros(len(cls)); np.maximum.at(kk, gi, k)
            area_m2 = np.abs(area) * 0.5 * kk * kk
            cls[wa] = np.where(area_m2[wa] >= 1e6, 7, 8)

        lines = shapely.linestrings(xy, indices=gi)
        for L in range(LEVELS):
            sel = np.isin(cls, list(LEVEL_CLASSES[L]))
            if not sel.any():
                continue
            g = shapely.simplify(lines[sel], LEVEL_TOL[L], preserve_topology=False)
            c, ci = shapely.get_coordinates(g, return_index=True)
            if len(c) < 2:
                continue
            same = ci[1:] == ci[:-1]
            a = c[:-1][same]; bb = c[1:][same]
            sc = cls[sel][ci[:-1][same]]
            d = np.hypot(bb[:, 0] - a[:, 0], bb[:, 1] - a[:, 1])
            keep = d > 1e-6
            a, bb, sc, d = a[keep], bb[keep], sc[keep], d[keep]
            # podział długich odcinków, żeby wyginały się w strefie Glue
            n = np.maximum(1, np.ceil(d / LEVEL_MAXSEG[L])).astype(np.int64)
            if n.max() > 1:
                rep = np.repeat(np.arange(len(n)), n)
                k = np.arange(len(rep)) - np.repeat(np.cumsum(n) - n, n)
                nn = n[rep][:, None]
                dv = (bb - a)[rep]
                a, bb = a[rep] + dv * (k[:, None] / nn), a[rep] + dv * ((k[:, None] + 1) / nn)
                sc = sc[rep]
            T = BASE_TILE * FAN ** L
            mid = (a + bb) * 0.5
            tx = np.floor(mid[:, 0] / T).astype(np.int64)
            ty = np.floor(mid[:, 1] / T).astype(np.int64)
            org = np.stack([tx * T, ty * T], axis=1)
            rec = np.empty(len(a), dtype=REC)
            rec["key"] = (tx << 32) | (ty & 0xFFFFFFFF)
            rec["cls"] = sc
            rec["s"] = np.hstack([a - org, bb - org]).astype(np.float32)
            rec.tofile(self.out[L])
            self.counts[L] += len(rec)


def geometria(filt, tmpdir, t0):
    g = Geometria(tmpdir)
    fab = osmium.geom.WKBFactory()
    wkbs, cls = [], []
    n = bad = 0
    fp = (osmium.FileProcessor(filt, osmium.osm.NODE | osmium.osm.WAY)
          .with_locations("sparse_mem_array")
          .with_filter(EntityFilter(osmium.osm.WAY)))
    for w in fp:
        k = klasa(w.tags)
        if k is None:
            continue
        try:
            wkbs.append(fab.create_linestring(w))
        except Exception:
            bad += 1
            continue
        cls.append(k)
        if len(wkbs) >= CHUNK:
            g.chunk(wkbs, cls)
            n += len(wkbs)
            wkbs, cls = [], []
            if n % 5_000_000 < CHUNK:
                log(t0, f"  geometria: {n:,} linii, odcinki L0..L3: {g.counts}")
    if wkbs:
        g.chunk(wkbs, cls)
        n += len(wkbs)
    g.close()
    log(t0, f"  geometria: {n:,} linii (pominięte {bad}), odcinki L0..L3: {g.counts}")
    return g


# ---------------------------------------------------------------- przebieg 3
def zapisz(dst, tmpdir, g, t0):
    with open(dst, "wb") as f:
        head = struct.pack("<4sIIIdI", b"FGC2", 2, LEVELS, NCLS, BASE_TILE, FAN) + struct.pack("<dddd", *g.bounds)
        lvl_pos = len(head)
        f.write(head)
        f.write(b"\0" * (LEVELS * 20))
        lvl_info = []
        for L in range(LEVELS):
            path = os.path.join(tmpdir, f"lod{L}.rec")
            rec = np.fromfile(path, dtype=REC)
            log(t0, f"  L{L}: sortuję {len(rec):,} odcinków")
            order = np.lexsort((rec["cls"], rec["key"]))
            rec = rec[order]
            del order
            keys = rec["key"]
            starts = np.nonzero(np.r_[True, keys[1:] != keys[:-1]])[0]
            ends = np.r_[starts[1:], len(rec)]
            index = bytearray()
            for s, e in zip(starts, ends):
                key = int(keys[s])
                tx = key >> 32
                ty = key & 0xFFFFFFFF
                if ty >= 1 << 31:
                    ty -= 1 << 32
                off = f.tell()
                part = rec[s:e]
                cnt = np.bincount(part["cls"], minlength=NCLS)
                f.write(np.ascontiguousarray(part["s"]).tobytes())
                index += struct.pack("<iiQ", tx, ty, off) + struct.pack(f"<{NCLS}I", *cnt.tolist())
            idx_off = f.tell()
            f.write(index)
            lvl_info.append((BASE_TILE * FAN ** L, len(starts), idx_off))
            del rec, keys
            os.remove(path)
            log(t0, f"  L{L}: {len(starts):,} kafelków")
        f.seek(lvl_pos)
        for ts, nt, io in lvl_info:
            f.write(struct.pack("<dIQ", ts, nt, io))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dst")
    ap.add_argument("--tmp", default=None, help="katalog na pliki tymczasowe (domyślnie obok wyjścia)")
    ap.add_argument("--bez-filtra", action="store_true", help="pomiń przebieg 1 (mały plik)")
    a = ap.parse_args()
    tmp = a.tmp or os.path.dirname(os.path.abspath(a.dst))
    os.makedirs(tmp, exist_ok=True)
    t0 = time.time()

    filt = a.src
    if not a.bez_filtra:
        filt = os.path.join(tmp, "filtr.osm.pbf")
        log(t0, f"1/3 filtr -> {filt}")
        filtruj(a.src, filt, t0)
        log(t0, f"  {os.path.getsize(filt) / 1e9:.2f} GB")
    log(t0, "2/3 geometria")
    g = geometria(filt, tmp, t0)
    log(t0, "3/3 zapis kafelków")
    zapisz(a.dst, tmp, g, t0)
    log(t0, f"gotowe: {a.dst} ({os.path.getsize(a.dst) / 1e9:.2f} GB)")


if __name__ == "__main__":
    main()
