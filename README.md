# Shader Map: mapa „rybie oko” Focus+Glue+Context na Androida

Aplikacja na Androida rysuje mapę OpenStreetMap na żywo z przekształceniem **Focus+Glue+Context** z artykułu [1]:

- środek mapy (Focus) jest powiększony M razy,
- pierścień Glue łagodnie przechodzi do zwykłej skali,
- reszta mapy (Context) zostaje w zwykłej skali.

Środkiem przekształcenia jest bieżąca pozycja GPS.

Przekształcane są **dane wektorowe z pliku `.osm.pbf`**, a nie zdjęcie mapy. Każdy punkt każdej drogi, linii kolejowej i linii brzegowej jest przesuwany osobno. Robi to:

- w trybie **GPU** vertex shader OpenGL ES 3.0,
- w trybie **CPU** kod w Kotlinie, który potem rysuje przez `Canvas`.

Oba tryby rysują dokładnie te same odcinki, więc można je uczciwie porównać.

Projekt powstał jako zadanie „Programowanie w technologii Android – GPS cz. III, shadery”. Testowany był na Samsungu Galaxy S23+ (SM-S916B, One UI 9.0).

---

## Spis treści

1. [Dane źródłowe: skąd wziąć PBF](#1-dane-źródłowe-skąd-wziąć-pbf)
2. [Co jest w pliku PBF i jak się go dekoduje](#2-co-jest-w-pliku-pbf-i-jak-się-go-dekoduje)
3. [Konwersja PBF → FGC (`narzedzia/pbf_do_fgc.py`)](#3-konwersja-pbf--fgc)
4. [Format pliku `.fgc`](#4-format-pliku-fgc)
5. [Aplikacja: co robi krok po kroku](#5-aplikacja-co-robi-krok-po-kroku)
6. [Wzory: przekształcenie Focus+Glue+Context](#6-wzory-przekształcenie-focusgluecontext)
7. [Tryb GPU: shadery](#7-tryb-gpu-shadery)
8. [Tryb CPU](#8-tryb-cpu)
9. [Poziomy szczegółowości w rybim oku](#9-poziomy-szczegółowości-w-rybim-oku)
10. [Budowanie, instalacja, wgrywanie mapy](#10-budowanie-instalacja-wgrywanie-mapy)
11. [Wyniki i pomiary](#11-wyniki-i-pomiary)
12. [Ograniczenia](#12-ograniczenia)
13. [Struktura projektu](#13-struktura-projektu)
14. [Literatura](#14-literatura)

---

## 1. Dane źródłowe: skąd wziąć PBF

Dane pochodzą z OpenStreetMap, licencja **ODbL** (© współtwórcy OpenStreetMap). Gotowe wycinki regionów udostępnia Geofabrik.

| Obszar | Link | Rozmiar (12.2026) | Użycie w projekcie |
|---|---|---|---|
| Województwo pomorskie | https://download.geofabrik.de/europe/poland/pomorskie-latest.osm.pbf | 119 MB | wbudowane w APK (`assets/mapa.fgc`) |
| Polska | https://download.geofabrik.de/europe/poland-latest.osm.pbf | (rozmiar na stronie) | nieużywane |
| Europa | https://download.geofabrik.de/europe-latest.osm.pbf | 33,3 GB (35 746 777 562 B) | `europa.fgc` na telefonie |
| Cały świat | https://planet.openstreetmap.org/pbf/planet-latest.osm.pbf | ~85 GB | nieużywane |

- Lista wszystkich regionów: https://download.geofabrik.de/
- Obok każdego pliku leży plik `.md5` z sumą kontrolną.
- Pliki planet są też na serwerach lustrzanych, np. https://ftp.fau.de/osm-planet/pbf/.

Pobranie, np. Pomorskiego:

```powershell
Invoke-WebRequest https://download.geofabrik.de/europe/poland/pomorskie-latest.osm.pbf -OutFile dane\pomorskie-latest.osm.pbf
```

Dużych plików nie pobieraj przeglądarką, tylko narzędziem, które umie wznowić przerwane pobieranie, np. `curl.exe -C - -o dane\europe-latest.osm.pbf <URL>`. Zmierzony transfer: Geofabrik około 440 Mbit/s, czyli Europa w około 11 minut; planet.openstreetmap.org około 270 Mbit/s.

---

## 2. Co jest w pliku PBF i jak się go dekoduje

PBF (Protocolbuffer Binary Format) to format **do przechowywania i przesyłania**, a nie do rysowania.

### 2.1 Budowa pliku

```
[ int32 BE: długość BlobHeader ][ BlobHeader ][ Blob ]   ← powtarzane do końca pliku
```

- **BlobHeader** (protobuf): typ bloku (`OSMHeader` albo `OSMData`) i długość danych.
- **Blob**: dane skompresowane zlib (`zlib_data`) z polem `raw_size`. Po rozpakowaniu jest to `PrimitiveBlock`.
- **PrimitiveBlock** zawiera:
  - `stringtable`: wszystkie napisy (klucze i wartości tagów) w jednej tablicy. Obiekty odwołują się do napisów przez numer.
  - `granularity` (domyślnie 100 nanostopni), `lat_offset`, `lon_offset`.
  - grupy `PrimitiveGroup` z węzłami (nodes / dense nodes), drogami (ways) i relacjami (relations).

### 2.2 Węzły (nodes): współrzędne

Węzły zwykle są zapisane jako **DenseNodes**. Identyfikatory, szerokości i długości geograficzne to tablice **kodowane różnicowo (delta)**: zapisana jest różnica względem poprzedniego elementu, a nie sama wartość. Dekodowanie to suma narastająca, a potem przeliczenie na stopnie:

$$
\text{lat}_i = 10^{-9}\,\big(\text{lat\_offset} + \text{granularity}\cdot \textstyle\sum_{k\le i}\Delta\text{lat}_k\big)
$$

$$
\text{lon}_i = 10^{-9}\,\big(\text{lon\_offset} + \text{granularity}\cdot \textstyle\sum_{k\le i}\Delta\text{lon}_k\big)
$$

Liczby całkowite w protobufie to *varint* (7 bitów na bajt, najwyższy bit oznacza „jest dalszy ciąg”). Liczby ze znakiem są dodatkowo w kodowaniu *zigzag*: $n \mapsto (n \ll 1) \oplus (n \gg 63)$.

### 2.3 Drogi (ways): bez współrzędnych

Droga to tylko **lista identyfikatorów węzłów** `refs`, też kodowana różnicowo, plus tagi, np. `highway=primary`. Żeby narysować choćby jedną drogę, trzeba więc:

1. zebrać jej identyfikatory węzłów,
2. znaleźć współrzędne tych węzłów, które leżą w zupełnie innym miejscu pliku.

W Europie to kilka miliardów węzłów. Potrzebny jest indeks `id → (lon, lat)`, którego nie zbuduje się na telefonie.

### 2.4 Dlaczego nie wysyłamy PBF prosto do GPU

| Problem | PBF | Co jest potrzebne GPU |
|---|---|---|
| kompresja | zlib + varint + delta | surowe liczby float |
| geometria | droga to lista identyfikatorów, współrzędne gdzie indziej | od razu współrzędne końców odcinka |
| zawartość | wszystko: budynki, POI, granice, tagi | tylko to, co rysujemy |
| dostęp | sekwencyjny, brak indeksu przestrzennego | „daj wszystko z tego prostokąta” |
| rozmiar | Europa 33 GB | tylko kawałek widoczny na ekranie |

Dlatego PBF jest jednorazowo **dekodowany i przepakowywany na komputerze** do formatu `.fgc`. Jest to ta sama geometria z PBF, tylko w postaci gotowej do załadowania do bufora GPU. Samo przekształcenie rybiego oka dzieje się dopiero w aplikacji, na żywo, w każdej klatce.

Do dekodowania PBF używamy biblioteki **pyosmium** (Pythonowa nakładka na libosmium w C++). Robi ona wszystko z sekcji 2.1–2.3: rozpakowanie zlib, protobuf, delta, varint i indeks lokalizacji węzłów.

---

## 3. Konwersja PBF → FGC

Skrypt: [`narzedzia/pbf_do_fgc.py`](narzedzia/pbf_do_fgc.py)

### 3.1 Środowisko

```powershell
py -3.13 -m venv narzedzia\.venv
```

```powershell
narzedzia\.venv\Scripts\pip install osmium==4.4.0 shapely==2.2.0 numpy
```

### 3.2 Uruchomienie

```powershell
narzedzia\.venv\Scripts\python.exe narzedzia\pbf_do_fgc.py dane\pomorskie-latest.osm.pbf dane\pomorskie.fgc --tmp dane\tmp_pom
```

```powershell
narzedzia\.venv\Scripts\python.exe narzedzia\pbf_do_fgc.py dane\europe-latest.osm.pbf dane\europa.fgc --tmp dane\tmp_eu
```

Opcja `--bez-filtra` pomija przebieg 1 i ma sens tylko dla małych plików.

### 3.3 Przebieg 1: filtr (C++)

`osmium.BackReferenceWriter` przegląda wszystkie drogi z kluczem `highway`, `railway`, `waterway` lub `natural`. Funkcja `klasa(tags)` zostawia tylko obiekty z tabeli klas poniżej. Do wyniku (`tmp/filtr.osm.pbf`) zapisywane są te drogi **oraz wszystkie węzły, do których się odwołują**.

Efekt dla Europy: 85 441 204 linie, z 33,3 GB zostaje 8,7 GB.

**Klasy obiektów** (ta sama numeracja jest w aplikacji, w `Style`):

| Klasa | Tagi OSM | Kolor |
|---|---|---|
| 0 | `highway=motorway, motorway_link, trunk, trunk_link` | pomarańczowy |
| 1 | `highway=primary, primary_link` | żółty |
| 2 | `highway=secondary, secondary_link` | jasnożółty |
| 3 | `highway=tertiary, tertiary_link` | jasnoszary |
| 4 | `highway=residential, unclassified, living_street, road` | szary |
| 5 | `highway=service, track, pedestrian` | ciemnoszary |
| 6 | `railway=rail, light_rail, tram, subway, narrow_gauge` (bez tagu `service`) | fioletowy |
| 7 | `natural=coastline`, `waterway=river, canal`, `natural=water` o powierzchni ≥ 1 km² | niebieski |
| 8 | `waterway=stream`, `natural=water` o powierzchni < 1 km² | ciemnoniebieski |

Drogi z tagiem `area=yes` (np. place) są pomijane.

### 3.4 Przebieg 2: geometria

1. **Współrzędne węzłów:** `FileProcessor(...).with_locations("sparse_mem_array")` buduje w C++ indeks `id węzła → lon/lat`. Dla każdej drogi `WKBFactory.create_linestring(w)` tworzy linię w formacie WKB.
2. Linie są przetwarzane paczkami po 250 000 wektorowo w **shapely + numpy**.
3. **Rzutowanie do Web Mercator (EPSG:3857)**, w metrach, R = 6 378 137 m:

$$
x = R\cdot\lambda, \qquad y = R\cdot\ln\tan\!\left(\frac{\pi}{4}+\frac{\varphi}{2}\right),
\qquad \varphi \in [-85{,}0511^\circ,\; 85{,}0511^\circ]
$$

4. **Powierzchnia zbiorników** (`natural=water`, zamknięta linia) liczona wzorem Gaussa (shoelace) w metrach Mercatora i przeskalowana do metrów w terenie:

$$
A_{\text{merc}} = \tfrac12\Big|\sum_i (x_i\,y_{i+1} - x_{i+1}\,y_i)\Big|, \qquad
A_{\text{teren}} \approx A_{\text{merc}}\cdot\cos^2\varphi
$$

Jeśli $A \ge 10^6\,\text{m}^2$, obiekt dostaje klasę 7, w przeciwnym razie klasę 8.

5. **Dla każdego z 4 poziomów szczegółowości (LOD)**:
   - wybór klas dla tego poziomu,
   - **uproszczenie Douglasa–Peuckera** (`shapely.simplify`) z tolerancją $\varepsilon_L$,
   - rozbicie linii na odcinki $(a,b)$,
   - **podział zbyt długich odcinków** na $n = \lceil |ab| / d_{\max,L} \rceil$ równych części. Przekształcenie rybiego oka jest nieliniowe, więc prosty odcinek po przekształceniu powinien się wyginać. Shader przesuwa tylko końce odcinków, więc odcinek musi mieć wystarczająco dużo wierzchołków.
   - przypisanie odcinka do kafelka według jego środka:

$$
t_x = \left\lfloor \frac{(a_x+b_x)/2}{T_L} \right\rfloor,\quad
t_y = \left\lfloor \frac{(a_y+b_y)/2}{T_L} \right\rfloor,\qquad
T_L = 16\,384\cdot 8^{L}\ \text{m}
$$

   - zapis rekordu (25 B) do `tmp/lodL.rec`: klucz kafelka `(tx<<32)|ty`, klasa i 4 liczby `float32` **względem narożnika kafelka**. Względne współrzędne są potrzebne, bo `float32` ma tylko około 7 cyfr znaczących, a współrzędne Mercatora w Europie mają rząd milionów metrów.

| Poziom | Bok kafelka | Klasy | Tolerancja ε | Maks. odcinek | Do czego |
|---|---|---|---|---|---|
| L0 | 16,4 km (≈ 9,6 km w terenie na 54°N) | wszystkie | 2,5 m | 250 m | Focus, duże przybliżenie |
| L1 | 131 km | 0, 1, 2, 3, 6, 7 | 20 m | 2 km | region |
| L2 | 1 049 km | 0, 1, 7 | 160 m | 16 km | kraj |
| L3 | 8 389 km | 0, 7 | 1 280 m | 128 km | cała Europa |

### 3.5 Przebieg 3: zapis kafelków

Dla każdego poziomu:

1. wczytanie `lodL.rec` (`np.fromfile`),
2. sortowanie po (kafelek, klasa) (`np.lexsort`),
3. zapis kolejnych bloków danych kafelków,
4. indeks poziomu na końcu,
5. na koniec uzupełnienie nagłówka o położenie indeksów.

Pliki tymczasowe `.rec` są kasowane.

---

## 4. Format pliku `.fgc`

FGC2, wszystko little-endian:

```
Nagłówek (48 B)
  char[4]  "FGC2"
  u32      wersja = 2
  u32      liczba_poziomów = 4
  u32      liczba_klas = 9
  f64      bok kafelka L0 = 16384.0  [m Mercatora]
  u32      rozgałęzienie = 8         (kafelek L ma 8×8 dzieci na poziomie L-1)
  f64 ×4   minX, minY, maxX, maxY    (zasięg danych, Mercator)

Opis poziomów (4 × 20 B)
  f64      bok kafelka
  u32      liczba kafelków
  u64      offset indeksu poziomu

Dane kafelków (dla każdego poziomu, kafelek po kafelku)
  odcinki: f32 ax, ay, bx, by        (16 B, metry względem narożnika kafelka)
  posortowane według klasy: najpierw wszystkie klasy 0, potem 1, …, 8

Indeks poziomu (52 B na kafelek)
  i32      tx, ty                    (numer kafelka)
  u64      offset danych
  u32 ×9   liczba odcinków w każdej klasie
```

Bezwzględna pozycja punktu w Mercatorze:

$$
X = t_x\cdot T_L + a_x,\qquad Y = t_y\cdot T_L + a_y
$$

Blok danych kafelka to gotowa tablica wierzchołków (`vec4` na odcinek). Aplikacja kopiuje go bez żadnych zmian do bufora GPU (VBO).

---

## 5. Aplikacja: co robi krok po kroku

### 5.1 Wczytanie mapy: `TileStore.kt`

- Jeśli istnieje plik `/sdcard/Android/data/pl.up2.fisheye/files/europa.fgc`, aplikacja go używa.
- W przeciwnym razie używa `assets/mapa.fgc` (Pomorskie) wbudowanego w APK. Ten plik nie jest kompresowany w APK (`noCompress += "fgc"`), więc da się go czytać bezpośrednio.
- Przy starcie czytany jest tylko nagłówek i indeksy (`FileChannel`). Indeksy trafiają do `HashMap` z kluczem `(tx,ty)`.
- **Kafelki są wczytywane na żądanie** przez pulę 3 wątków w tle. Każdy kafelek to bezpośredni `ByteBuffer` w kolejności bajtów little-endian.
- **Pamięć podręczna LRU** ma budżet 768 MB. Przy przekroczeniu najdawniej używane kafelki są usuwane, a w trybie GPU ich bufory VBO są kasowane.
- Po wczytaniu kafelka wywoływane jest `onLoaded`, które prosi widok o przerysowanie.

### 5.2 Stan mapy: `MapState.kt`

| Pole | Znaczenie |
|---|---|
| `cx, cy` | środek widoku w Web Mercatorze [m]; domyślnie Gdańsk, potem pozycja GPS |
| `scale` | piksele ekranu na metr Mercatora (w skali Context) |
| `magnification` | M, powiększenie w Focus (suwak 1–10, domyślnie 4) |
| `focusFrac` | promień Focus jako ułamek krótszego boku ekranu (domyślnie 0,26) |
| `glueFrac` | zewnętrzny promień Glue jako ułamek krótszego boku (domyślnie 0,44) |
| `fisheyeOn` | włączenie i wyłączenie przekształcenia |
| `follow` | śledzenie GPS: środek mapy podąża za pozycją |
| `mode` | `CPU` albo `GPU` |

Skala w metrach w terenie: Mercator rozciąga mapę o $1/\cos\varphi$, więc

$$
\text{mpp}_{\text{Context}} = \frac{\cos\varphi}{\text{scale}}\quad[\text{m/px}]
$$

### 5.3 Wybór kafelków: `Planner`, wspólny dla CPU i GPU

1. Hierarchia jest przechodzona od najgrubszego poziomu (L3). Pod uwagę brane są tylko kafelki, które przecinają prostokąt ekranu w skali Context, z marginesem $125\cdot 8^L + 5$ m, bo odcinek może wystawać poza swój kafelek o połowę długości.

   Prostokąt w skali Context wystarcza, bo $DT(r)\ge r$: przekształcenie tylko odsuwa punkty od środka, więc punkt spoza ekranu nigdy na niego nie wejdzie.

2. Dla kafelka liczona jest najmniejsza odległość $r$ od środka (w px). Z niej wynika **lokalna skala**:

$$
\text{mpp}_{\text{lok}}(r) = \frac{\text{mpp}_{\text{Context}}}{DT(r)/r}
$$

3. Jeśli ta skala wymaga drobniejszego poziomu (`Style.lodFor`), kafelek jest dzielony na 8×8 dzieci, rekurencyjnie.

4. Jeśli właściwy kafelek jeszcze się wczytuje, w jego miejscu rysowany jest **najbliższy wczytany przodek**. Na ekranie przez chwilę widać wtedy uproszczoną wersję zamiast pustego miejsca.

5. Rysowanie idzie klasami w kolejności `8, 7, 5, 4, 3, 2, 6, 1, 0`: woda na spodzie, autostrady na wierzchu. Klasa jest pomijana, gdy lokalna skala przekracza jej próg `maxMpp`:

| Klasa | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 |
|---|---|---|---|---|---|---|---|---|---|
| maks. m/px | ∞ | 400 | 150 | 60 | 15 | 5 | 200 | ∞ | 8 |
| grubość [dp] | 2,6 | 2,2 | 1,8 | 1,4 | 1,1 | 0,8 | 1,1 | 1,0 | 0,7 |

### 5.4 Interfejs: `MainActivity.kt` (Jetpack Compose)

- **Gesty:** przesuwanie i szczypanie (`detectTransformGestures`). Zoom jest ograniczony do zakresu 0,00002–3 px/m. Przesunięcie dzieli się przez `scale·M`, więc palec „trzyma” punkt w Focus. Przesunięcie mapy wyłącza śledzenie GPS.
- **GPS:** `LocationManager`, dostawcy GPS, FUSED i NETWORK, co 500 ms. Pozycja to środek rybiego oka. Na mapie rysowana jest niebieska kropka z okręgiem dokładności, przeskalowanym przez $DT(r)/r$.
- **Przełącznik** CPU (Canvas) / GPU (shader).
- **Statystyki:** czas klatki [ms], FPS, liczba odcinków, nazwa i rozmiar pliku, liczba kafelków na ekranie, liczba wczytywanych kafelków, zajętość pamięci podręcznej.
- **Podziałki metryczne** (zadanie 3): osobno dla Focus i dla Context. Długość podziałki to „ładna” liczba $\{1,2,5\}\cdot10^n$ m. Na ekranie zajmuje

$$
\ell_{\text{Context}} = \frac{d}{\text{mpp}_{\text{Context}}}\ \text{px},\qquad
\ell_{\text{Focus}} = \frac{d\cdot M}{\text{mpp}_{\text{Context}}}\ \text{px}
$$

- **Suwaki:** M, Focus, Glue. Glue jest zawsze co najmniej 5 punktów procentowych większy od Focus.
- **Przyciski:**
  - *Rybie oko*: włącza i wyłącza przekształcenie,
  - *Śledź GPS*: włącza śledzenie pozycji,
  - *Test FPS*: środek krąży po okręgu o promieniu 3 km, a mapa przerysowuje się w każdej klatce. Służy do porównania CPU i GPU.

---

## 6. Wzory: przekształcenie Focus+Glue+Context

Według Yamamoto, Murase i Takahashi [1], rys. 4. Implementacja: `Fisheye.kt` (CPU) i `Shaders.FISHEYE_GLSL` (GPU). Obie robią to samo.

### 6.1 Oznaczenia

- $c$: środek, czyli pozycja GPS na ekranie,
- $p$: punkt mapy w skali Context (przed przekształceniem), w px względem $c$,
- $r = |p - c|$: odległość od środka **przed** przekształceniem,
- $M$: powiększenie Focus,
- $R_F$: promień Focus **na ekranie**, $R_F = \text{focusFrac}\cdot\min(W,H)$,
- $l_a$: zewnętrzny promień Glue (na ekranie i w źródle to ta sama liczba), $l_a = \text{glueFrac}\cdot\min(W,H)$,
- $l_b = R_F / M$: promień Focus **w źródle**, czyli to, co po powiększeniu M razy wypełnia koło $R_F$.

### 6.2 Funkcja relokacji DT(r)

$$
DT(r) =
\begin{cases}
M\cdot r, & r < l_b \quad\text{(Focus: powiększenie bez zniekształceń)}\\[4pt]
B_y(t^\*),\ \ B_x(t^\*) = r, & l_b \le r < l_a \quad\text{(Glue: krzywa Béziera)}\\[4pt]
r, & r \ge l_a \quad\text{(Context: zwykła mapa)}
\end{cases}
$$

Punkt przesuwa się **wzdłuż promienia**, więc kierunek od środka się nie zmienia:

$$
p' = c + (p - c)\cdot\frac{DT(r)}{r}
$$

### 6.3 Strefa Glue: sześcienna krzywa Béziera

$$
B(t) = (1-t)^3 B_0 + 3(1-t)^2 t\,B_1 + 3(1-t)t^2 B_2 + t^3 B_3,\qquad t\in[0,1]
$$

Punkty kontrolne w układzie $(r,\ DT)$:

$$
B_0 = (l_b,\ M l_b),\quad
B_1 = (l_b + h,\ M l_b + M h),\quad
B_2 = (l_a - h,\ l_a - h),\quad
B_3 = (l_a,\ l_a)
$$

- **Ciągłość wartości:** $B_0$ leży na prostej Focus $DT = Mr$, a $B_3$ na prostej Context $DT = r$.
- **Ciągłość nachylenia (klasa $C^1$):** wektor $B_1-B_0 = (h, Mh)$ ma nachylenie $M$, takie samo jak Focus. Wektor $B_3-B_2 = (h,h)$ ma nachylenie 1, takie samo jak Context. Na granicach stref nie ma więc załamań.
- **Monotoniczność:** żeby krzywa była funkcją (jednemu $r$ odpowiada jedno $DT$) i nie zawracała, współrzędne punktów kontrolnych muszą rosnąć:

$$
l_b + h \le l_a - h,\qquad M l_b + M h \le l_a - h
\;\;\Rightarrow\;\;
h = \min\!\left(\frac{l_a - l_b}{3},\ \frac{l_a - R_F}{M+1}\right)
$$

- **Wyznaczanie $t$:** dla danego $r$ szukamy takiego $t^\*$, że $B_x(t^\*) = r$. $B_x$ jest rosnąca, więc wystarcza **bisekcja**, 14 iteracji. Daje to dokładność $2^{-14}\approx 6\cdot10^{-5}$ zakresu $t$, poniżej piksela. Pętla o stałej liczbie kroków dobrze działa w shaderze: wszystkie wątki wykonują ten sam kod, bez rozgałęzień zależnych od danych.

### 6.4 Przekształcenie odwrotne DT⁻¹(r′)

Potrzebne do tła (siatki metrycznej): dla piksela ekranu trzeba znaleźć punkt terenu, który na niego trafił.

$$
DT^{-1}(r') =
\begin{cases}
r'/M, & r' < R_F\\
B_x(t^\*),\ \ B_y(t^\*) = r', & R_F \le r' < l_a\\
r', & r' \ge l_a
\end{cases}
$$

Tu też $t^\*$ wyznacza się bisekcją, tym razem po $B_y$.

### 6.5 Lokalna skala

Skala kątowa, czyli rozciągnięcie w kierunku prostopadłym do promienia:

$$
k(r) = \frac{DT(r)}{r}\qquad (k = M \text{ w Focus},\ \ k\to 1 \text{ w Glue},\ \ k = 1 \text{ w Context})
$$

Używana jest do wyboru poziomu szczegółowości i klas dróg (sekcja 9) oraz do rozmiaru okręgu dokładności GPS.

---

## 7. Tryb GPU: shadery

Plik `GpuMapView.kt` używa `GLSurfaceView` z OpenGL ES 3.0 i rysuje tylko wtedy, gdy coś się zmieni (`RENDERMODE_WHEN_DIRTY`). Shadery są w `Shaders.kt`.

**Dlaczego nie tylko AGSL (`RuntimeShader`):** AGSL to wyłącznie shader fragmentów. Liczy kolor piksela, więc mógłby tylko wygiąć gotowy obraz mapy. Tu przekształcana jest **geometria**, a do tego potrzebny jest vertex shader. Podejście w stylu AGSL (siatka Mercatora liczona matematycznie, wygładzanie przez `fwidth`) jest zrealizowany w shaderze tła.

### 7.1 Dane w GPU

- Każdy kafelek ma jeden **VBO** z odcinkami `vec4(ax, ay, bx, by)`, wysłany raz, przy pierwszym rysowaniu kafelka.
- Jeden mały bufor ma 4 rogi prostokąta `aCorner`: (0,−1), (0,+1), (1,−1), (1,+1).
- Rysowanie **instancjami**: każdy odcinek to jedna instancja (`glVertexAttribDivisor(1, 1)`). Dla danej klasy w danym kafelku:

```
glVertexAttribPointer(1, 4, GL_FLOAT, false, 16, first * 16)   // początek klasy w VBO
glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, count)
```

- Uniformy na kafelek:
  - `uTileOffset` = (narożnik kafelka − środek widoku)·scale, liczony na CPU w `double`, więc nie traci się precyzji,
  - `uScale`, `uHalfRes`,
  - `uFish = (l_b, l_a, M, h)`,
  - `uColor` i `uHalfWidth` dla klasy.

### 7.2 Vertex shader `ROAD_VS`

Dla każdego wierzchołka:

$$
a = \text{fish}(\text{uTileOffset} + \text{aSeg.xy}\cdot\text{uScale}),\qquad
b = \text{fish}(\text{uTileOffset} + \text{aSeg.zw}\cdot\text{uScale})
$$

gdzie $\text{fish}(d) = d\cdot DT(|d|)/|d|$ (sekcja 6.2). Potem **pogrubienie linii w pikselach ekranu, już po przekształceniu**, dzięki czemu linia ma stałą grubość niezależnie od powiększenia:

$$
\hat u = \frac{b-a}{|b-a|},\quad \hat n = (-\hat u_y,\ \hat u_x),\quad
p = \text{mix}(a, b, s) + \hat n\cdot\sigma\cdot(w + 0{,}75) + \hat u\,(2s-1)\,w
$$

- $s\in\{0,1\}$ wybiera koniec odcinka, $\sigma\in\{-1,+1\}$ wybiera stronę,
- $w$ to połowa grubości,
- 0,75 px to zapas na wygładzanie krawędzi,
- przedłużenie o $w$ na końcach domyka połączenia odcinków.

$$
\text{gl\_Position} = \left(\frac{p}{\text{uHalfRes}},\ 0,\ 1\right)
$$

### 7.3 Fragment shader `ROAD_FS`: wygładzanie krawędzi przez `fwidth`

`vSide` biegnie od −1 do +1 w poprzek linii. `fwidth(vSide)` mówi, ile ta wartość zmienia się na jeden piksel:

$$
\alpha = 1 - \text{smoothstep}\big(1 - \text{fwidth},\ 1 + \text{fwidth},\ |v_{\text{side}}|\big)
$$

Kolor jest zapisywany z premultiplied alpha, z mieszaniem `GL_ONE, GL_ONE_MINUS_SRC_ALPHA`.

### 7.4 Tło `BG_VS` / `BG_FS`: siatka metryczna przez odwrotność DT

- Pełnoekranowy trójkąt bez bufora wierzchołków; wierzchołki liczone są z `gl_VertexID`.
- Dla każdego piksela: $d$ = piksel − środek, $r' = |d|$, punkt źródłowy $= d\cdot DT^{-1}(r')/r'$, przeliczony na metry.
- Linie siatki co `uStep` metrów, gdzie krok to „ładna” liczba, około 140 px w Context:

$$
q = \frac{\text{src}\cdot\text{mpp} + \text{gridMod}}{\text{step}},\qquad
g = \frac{|\,\text{fract}(q - 0{,}5) - 0{,}5\,|}{\text{fwidth}(q)},\qquad
\text{siatka} = 1 - \min(g_x, g_y, 1)
$$

  Dzięki `fwidth` linie siatki mają zawsze około 1 px grubości, ostre w każdym miejscu rybiego oka. `gridMod` = środek widoku modulo krok, więc siatka jest przytwierdzona do terenu i przesuwa się razem z mapą.
- Strefy Focus i Glue mają rozjaśnione tło i cienkie okręgi na granicach $R_F$ i $l_a$.

### 7.5 Pomiar czasu

Przed odczytem zegara wywoływane jest `glFinish()`, więc czas klatki obejmuje też pracę GPU, a nie tylko wysłanie poleceń. Dzięki temu porównanie z trybem CPU jest uczciwe.

---

## 8. Tryb CPU

Plik `CpuMapView.kt` to zwykły `View` z `Canvas`.

1. Ten sam `Planner` wybiera te same kafelki i klasy.
2. Dla każdego odcinka **w Kotlinie** liczone jest to samo co w shaderze: przesunięcie względem środka, `Fisheye.forward(r)` (bisekcja po krzywej Béziera) i nowy punkt.
3. Odcinki jednej klasy trafiają do tablicy `FloatArray` i są rysowane jednym `canvas.drawLines(...)` z wygładzaniem krawędzi.
4. Siatka metryczna: linie stałej współrzędnej próbkowane co 12 px i przekształcane przez DT.

Różnica wydajności między trybami pokazuje, ile daje przeniesienie obliczeń DT do równoległego vertex shadera.

---

## 9. Poziomy szczegółowości w rybim oku

Artykuł [1] (rozdz. 4.3) zauważa, że w rybim oku **różne miejsca ekranu mają różną skalę**, więc gęstość dróg powinna zależeć od lokalnej skali, a nie od jednej skali mapy. Tutaj realizują to dwa mechanizmy:

1. **Wybór poziomu kafelków** według lokalnej skali $\text{mpp}_{\text{lok}}(r) = \text{mpp}_{\text{Context}}/k(r)$:

$$
L = \begin{cases}
0, & \text{mpp}_{\text{lok}} < 25\\
1, & < 200\\
2, & < 1600\\
3, & \text{w przeciwnym razie}
\end{cases}
$$

   Przykład: w Focus przy M = 4 lokalna skala jest 4 razy mniejsza, więc tam ładowane są pełne dane L0. W tym samym czasie w Context, przy tym samym powiększeniu, ładowane są uproszczone L1–L3.

2. **Progi klas** `maxMpp` z sekcji 5.3: drogi dojazdowe pojawiają się tylko przy bardzo dużym zbliżeniu, autostrady i wybrzeże zawsze.

Jest to uproszczenie generalizacji „stroke-based” z artykułu. Nie budujemy obiektów „stroke” (ciągów dróg łączonych przez skrzyżowania), tylko korzystamy z klas drogowych OSM i uproszczenia Douglasa–Peuckera.

---

## 10. Budowanie, instalacja, wgrywanie mapy

Wymagania:

- Android Studio z JDK (`jbr`),
- Android SDK: platforma 37, build-tools 36,
- telefon z Androidem 13+ (minSdk 33) i OpenGL ES 3.0+.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
```

```powershell
.\gradlew.bat assembleRelease
```

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\release\app-release.apk
```

Wgranie mapy Europy na telefon, z pliku 10,2 GB, trwa około 2 min przez USB:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" push dane\europa.fgc /sdcard/Android/data/pl.up2.fisheye/files/europa.fgc
```

Bez tego pliku aplikacja używa wbudowanego Pomorskiego. Żeby zamienić wbudowaną mapę, wystarczy skopiować inny plik `.fgc` do `app/src/main/assets/mapa.fgc` i przebudować aplikację.

Uprawnienia: lokalizacja dokładna i przybliżona. Aplikacja pyta o nie przy pierwszym uruchomieniu.

---

## 11. Wyniki i pomiary

### Konwersja

Komputer: Ryzen 9 9950X3D, 62 GB RAM.

| | Pomorskie | Europa |
|---|---|---|
| PBF wejściowy | 119 MB | 33,3 GB |
| po filtrze | 0,02 GB | 8,7 GB |
| linii (ways) | 288 552 | 85 441 204 |
| odcinki L0 / L1 / L2 / L3 | 1 655 102 / 89 974 / 16 697 / 6 011 | 591 038 680 / 35 938 269 / 6 704 221 / 2 343 076 |
| kafelki L0 / L1 / L2 / L3 | 290 / 9 / 2 / 1 | 105 945 / 2 174 / 61 / 4 |
| plik `.fgc` | 0,03 GB | 10,18 GB |
| czas | 23 s | 2 h 15 min (z czego filtr z dopisywaniem węzłów 1 h 48 min) |

### Telefon: Galaxy S23+ (Snapdragon 8 Gen 2)

| Scenariusz | Tryb | Czas klatki | Odcinki na ekranie |
|---|---|---|---|
| Pomorskie, jeden plik bez kafelków (v1) | GPU | 4,0 ms (78 FPS) | ~117 000 |
| Pomorskie, kafelki z LOD | GPU | 11,4 ms | — |
| Europa, Gdańsk, M = 4 | GPU | 9,1 ms | 86 104 |
| Europa, Gdańsk, M = 4 | CPU | 22,5 ms | 73 480 |

- Europa: w pamięci było 17 kafelków, około 3 MB z 9,7 GB pliku.
- Emulator (Pomorskie v1): GPU 5,7 ms, CPU 59,5 ms.

---

## 12. Ograniczenia

- **Duże jeziora i zatoki zapisane jako relacje wielokątne** (multipolygon) nie są uwzględniane; brane są tylko zamknięte pojedyncze linie `natural=water`. Wybrzeże morskie (`natural=coastline`) jest kompletne.
- Rysowane są tylko linie, bez wypełnionych powierzchni (lasy, budynki) i bez napisów.
- Rybie oko jest kołowe i ma środek w pozycji GPS; wiele ognisk naraz nie jest obsługiwane.
- Generalizacja jest uproszczona (klasy OSM + Douglas–Peucker) w porównaniu ze stroke-based z artykułu.
- Konwersja Europy wymaga około 45 GB wolnego miejsca: PBF, filtr i pliki tymczasowe.

---

## 13. Struktura projektu

```
Przeksztalcenie_mapy/
├── README.md
├── dane/
│   ├── pomorskie-latest.osm.pbf     źródło (Geofabrik)
│   ├── europe-latest.osm.pbf        źródło (Geofabrik)
│   ├── pomorskie.fgc, europa.fgc    wynik konwersji
│   ├── konwersja_europa.log         log konwersji Europy
│   └── tmp_eu/filtr.osm.pbf         wynik przebiegu 1 (można użyć z --bez-filtra)
├── narzedzia/
│   ├── pbf_do_fgc.py                konwerter PBF → FGC2 (aktualny)
│   ├── pbf_do_bin.py                stary konwerter v1 (jeden plik bez kafelków)
│   └── .venv/                       Python 3.13 + osmium, shapely, numpy
└── app/src/main/
    ├── AndroidManifest.xml          nazwa „Shader Map”, uprawnienia GPS, GLES 3.0
    ├── assets/mapa.fgc              wbudowane Pomorskie
    └── java/pl/up2/fisheye/
        ├── MainActivity.kt          UI (Compose), gesty, GPS, podziałki, statystyki
        ├── MapState.kt              stan mapy, Geo (Mercator), Style (klasy), Planner (LOD), FrameStats
        ├── Fisheye.kt               DT(r), DT⁻¹(r'), skala lokalna - wersja CPU
        ├── Shaders.kt               GLSL: DT/DT⁻¹, linie (vertex+fragment), tło z siatką
        ├── GpuMapView.kt            OpenGL ES 3.0: VBO na kafelek, rysowanie instancjami
        ├── CpuMapView.kt            Canvas: przekształcenie w Kotlinie, drawLines
        └── TileStore.kt             czytnik FGC2, wczytywanie w tle, pamięć LRU
```

---

## 14. Literatura

1. D. Yamamoto, M. Murase, N. Takahashi, *Fisheye Map Using Stroke-Based Generalization for Web Map Services*, IEICE Transactions on Information and Systems, E101-D(1), 2018.
2. OpenStreetMap Wiki, *PBF Format*: https://wiki.openstreetmap.org/wiki/PBF_Format
3. Geofabrik, wycinki OSM: https://download.geofabrik.de/
4. pyosmium: https://osmcode.org/pyosmium/ · shapely: https://shapely.readthedocs.io/
5. EPSG:3857 Web Mercator: https://epsg.io/3857
6. D. Douglas, T. Peucker, *Algorithms for the reduction of the number of points required to represent a digitized line or its caricature*, Cartographica 10(2), 1973.
