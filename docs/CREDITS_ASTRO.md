# FrontMine Astronomical Assets Credits & Licensing

All astronomical datasets and imagery used by FrontMine's **Realistic Northern-Hemisphere Astronomical Sky Mode** are derived from **Public Domain (NASA / US Government)**, **MIT / raw scientific catalog measurements**, or original procedural mathematical generation created for FrontMine.

---

## 1. Bright Star Catalog (`assets/frontmine/astro/stars_catalog.bin`)

- **Source:** Yale Bright Star Catalog, 5th Revised Edition (Hoffleit & Warren, 1991), machine-readable JSON distribution via [`brettonw/YaleBrightStarCatalog` (`bsc5.json`)](https://brettonw.github.io/YaleBrightStarCatalog/bsc5.json).
- **License:** MIT License (wrapper distribution); extracted data consists strictly of raw physical astronomical measurements (`J2000 RA`, `J2000 Dec`, visual magnitude `Vmag`, and `B-V` color index with Ballesteros 2012 Kelvin fallback).
- **Contents:** 9,096 stars sorted brightest-first (`Vmag` `-1.46` Sirius down to `7.96`, complete to Bortle-1 naked-eye limit `m_V <= 6.5`).
- **Binary Format (`145,548` bytes, big-endian):**
  - Header (12 bytes): ASCII magic `"FSTR"` (4 bytes), `int32 version = 1`, `int32 count = 9096`.
  - Records (`count × 16` bytes): `float32 raRad` (`[0, 2π)`), `float32 decRad` (`[-π/2, +π/2]`), `float32 vmag`, `float32 bvIndex` (clamped `[-0.4, 2.0]`).

---

## 2. Solar Photosphere (`assets/frontmine/textures/postfx/astro/sun_real.png`)

- **Source:** NASA Solar Dynamics Observatory (SDO) / Helioseismic and Magnetic Imager (HMI), Continuum Intensity (`Fe I 6173 Å`), quiet-Sun observation `2020-02-26 00:10:38 UTC` (`20200226_001038_4096_HMII`), retrieved via Wikimedia Commons (`File:SDO 20200226 001038 4096 HMII (HMI).jpg`).
- **Credit:** Courtesy of NASA/SDO and the AIA, EVE, and HMI science teams.
- **License:** Public Domain (NASA / US Government work).
- **Processing:** Cropped tightly to the solar disc (removing the NASA SDO timestamp bar), centered cleanly in `512×512` RGBA (radius `248 px`, 8 px zero-alpha padding), preserving physical solar limb darkening with subtle `5778 K` warm photosphere color grading and anti-aliased radial alpha limb mask.

---

## 3. Lunar Albedo & Elevation Normal Map (`moon_albedo.png`, `moon_normal.png`)

- **Source:** NASA Scientific Visualization Studio — **CGI Moon Kit (SVS #4720)**, Ernie Wright (USRA / NASA Goddard Space Flight Center):
  - **Color Albedo (`moon_albedo.png`, `1024×512` RGBA):** Lunar Reconnaissance Orbiter Camera (LROC) Global Color Mosaic (`CGI Moon Kit - Lroc color poles.tif`), centered at `0°` selenographic longitude (Earth-facing nearside at `u = 0.5`).
  - **Normal Map (`moon_normal.png`, `1024×512` RGBA):** Lunar Orbiter Laser Altimeter (LOLA) Digital Elevation Model (`CGI Moon Kit - Ldem 64 uint.tif`), centered at `0°` selenographic longitude, downsampled and converted via latitude-corrected seamless wrap-around Sobel tangent-space normal derivation (`RGB = (nx, ny, nz) * 0.5 + 0.5`).
- **Credit:** NASA's Scientific Visualization Studio / LRO / LROC / LOLA Science Teams.
- **License:** Public Domain (NASA / US Government work).
- **UV Convention:** Equirectangular, `u ∈ [0, 1]` maps selenographic longitude `[-180°, +180°]` (`u = 0.5` = `0°` sub-Earth meridian); `v ∈ [0, 1]` (top-down) maps latitude `[+90°, -90°]`.

---

## 4. Diffuse Milky Way Band (`assets/frontmine/textures/postfx/astro/milkyway_diffuse.png`)

- **Source:** NASA Scientific Visualization Studio — **Deep Star Maps 2020 (SVS #4851)** (`Milkyway 2020 64k.jpg`, Celestial J2000 diffuse Milky Way layer), Ernie Wright (USRA / NASA Goddard Space Flight Center), constructed from ESA Gaia Data Release 2 (DR2).
- **Credit:** NASA's Scientific Visualization Studio; Gaia data courtesy of ESA/Gaia/DPAC.
- **License:** Public Domain (NASA SVS) / Attribution (ESA/Gaia/DPAC).
- **Processing & UV Convention (`2048×1024` RGBA):**
  - Remapped from NASA SVS's left-increasing sky-chart layout (`u_nasa = fract(0.5 - RA / 2π)`) into **standard mathematical Celestial J2000 equirectangular coordinates**:
    - `u = RA / (2π)` (`u = 0.0` at `RA = 0h`, `u = 0.25` at `RA = 6h`, `u = 0.50` at `RA = 12h`, `u = 0.75` at `RA = 18h`, increasing left-to-right).
    - `v = 0.5 - Dec / π` (top row `y = 0` is North Celestial Pole `Dec = +90°`; bottom row `y = 1023` is South Celestial Pole `Dec = -90°`).
  - Verified against exact IAU J2000 Galactic coordinates (`RA_NGP = 192.85948°`, `Dec_NGP = +27.12825°`) so the Milky Way band, Great Rift dark dust lanes, Cygnus/Sagittarius clouds, and Magellanic Clouds align to sub-degree accuracy with `stars_catalog.bin`.
  - Tone-mapped for Bortle 1–2 dark skies with background sky floor subtracted to exact `alpha = 0` outside the Galactic band.

---

## 5. Star PSF & Bortle 1–2 Deep-Sky Object Sprites

- **Files:**
  - `assets/frontmine/textures/postfx/astro/star_psf.png` (`64×64` RGBA) — Mathematical optical Airy-disc (`[2 J₁(kr)/(kr)]²`) + atmospheric seeing Gaussian PSF, smooth radial cutoff strictly inside quad edges.
  - `assets/frontmine/textures/postfx/astro/dso_m31.png` (`128×128` RGBA) — M31 Andromeda Galaxy (inclined spiral + dust lane + M32/M110 companions).
  - `assets/frontmine/textures/postfx/astro/dso_m42.png` (`128×128` RGBA) — M42 Orion Nebula (Trapezium core, swept bat-wing fans, dark fish-mouth dust bay).
  - `assets/frontmine/textures/postfx/astro/dso_m45.png` (`128×128` RGBA) — M45 Pleiades (delicate Merope/Maia sapphire reflection veil).
  - `assets/frontmine/textures/postfx/astro/dso_m33.png` (`128×128` RGBA) — M33 Triangulum Galaxy (low-surface-brightness face-on spiral smudge + NGC 604 knot).
  - `assets/frontmine/textures/postfx/astro/dso_m8.png` (`128×128` RGBA) — M8 Lagoon Nebula (elongated emission knot bisected by dark lagoon dust lane).
  - `assets/frontmine/textures/postfx/astro/dso_ngc7000.png` (`128×128` RGBA) — NGC 7000 North America Nebula (Cygnus mist + dark Gulf of Mexico dust bay + Cygnus Wall).
- **License:** CC0 1.0 Universal / Original procedural assets authored for FrontMine.
