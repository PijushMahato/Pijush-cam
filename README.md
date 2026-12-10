# PijushCam

CMF Phone 2 Pro (aur dusre Android 11+ phones) ke liye pro camera app.

## Modes
- **NIGHT** – 8 RAW frames align + merge (GCam/HDR+ jaisa), apna RAW developer, shadows lift. JPG + merged DNG.
- **HDR+** – 6 RAW frames, -1 EV pe (sky/highlights bachane ke liye), merge + local tone mapping.
- **PHOTO** – RAW (DNG) + JPG, look JPG pe lagta hai, DNG original rehta hai.
- **VIDEO** – 4K/1080p, 24–60 fps, HEVC 20–200 Mbps, STANDARD / NATURAL / FLAT LOG profile, EIS.
- **CINEMA** – 24 fps, 180° shutter + auto-ISO, sharpening OFF + soften, live LUT, film grain, 2.39 letterbox.

## Color grading
- 12 original looks: Teal & Orange, Warm Film, Desi Vivid, Golden Hour, Moody Green, Cold Thriller,
  Bleach Bypass, Vintage 70s, Matte Pastel, Neon Night, Noir B&W
- Live preview (GPU), video me bake ON/OFF, photo JPG pe apply
- Apni .cube LUT import, sab looks .cube me export (`Download/PijushCam LUTs`) – DaVinci / Premiere / VN me use karo
- `PijushLog to Normal.cube` – FLAT LOG footage ka exact conversion
- **✎ EDIT** – kisi bhi photo/video pe look + exposure/contrast/temp/tint/saturation + **GPU denoise** + sharpen/soften + grain/vignette, phir export

## GPU engine
Ek hi shader: edge-aware denoise (luma + chroma, 1–2 pass) → sharpen/soften → 3D LUT → vignette → grain → letterbox.
Camera preview, recording, HDR+/Night finishing, photo look aur editor sab isi se chalte hain (tiles me, koi seam nahi).

## Video recorder
Apna MP4 recorder (MediaCodec + AudioRecord + MediaMuxer): audio aur video ek hi clock pe, isliye length hamesha sahi.

## Pro controls
ISO, shutter, manual focus, WB, EV, zoom (0.6x/1x/2x…), tap-to-focus, grid, volume button shutter,
har lens (chhupe physical lenses bhi), **ⓘ INFO** camera report, crash report.

## Install
[Releases](../../releases/latest) se `PijushCam.apk` download karke install karo.
Har push pe GitHub Actions khud naya APK banata hai.
