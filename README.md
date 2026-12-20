# M5 FrameGen (POCO M5 Edition)

Aplikasi **Frame Generation (OpenGL ES 3.0)** + **Root Tuning** ramah, 100% gratis, tanpa lisensi/token/iklan, dibuat khusus untuk **POCO M5 (MediaTek Helio G99 / Mali-G57 MC2 / 90Hz / KernelSU)**.

## Fitur Utama
- **Frame Generation 4-pass GLSL ES 3.0** (`MediaProjection` + `VirtualDisplay` + Overlay non-touchable):
  - Copy OES -> RGBA Texture
  - Downsample + Luminance (hemat bandwidth Mali-G57 MC2)
  - Block Matching SAD 8×8 (coarse-to-fine ±8 px)
  - Motion-Compensated Interpolation + Occlusion Fallback + **Static UI Guard** (minim ghosting di teks/HUD)
- **Floating HUD Pill** (draggable): menampilkan FPS asli → output & suhu real-time
- **Root Tuning POCO M5** (opsional, via KernelSU / `su`):
  - CPU Governor (`policy0` A55 + `policy6` A76): Hemat / Seimbang / Performa
  - GPU Clock Lock otomatis membaca `/proc/gpufreqv2/gpu_working_opp_table` (MT6789) + fallback `devfreq`
  - Refresh Rate Lock: 60Hz / 90Hz
  - Resolution Downscale (`wm size`): 100% / 85% / 75% / 65%

## Cara Build APK dari Termux via GitHub Actions
1. Ekstrak ZIP ini di Termux:
   ```bash
   unzip M5FrameGen-POCO-M5.zip -d ~/M5FrameGen
   cd ~/M5FrameGen
   ```
2. Init Git & push ke repository GitHub baru:
   ```bash
   git init
   git add .
   git commit -m "Initial M5FrameGen for POCO M5"
   git branch -M main
   git remote add origin https://github.com/USERNAME/M5FrameGen.git
   git push -u origin main
   ```
3. Buka tab **Actions** di GitHub → tunggu workflow **Build M5FrameGen APK** selesai → download artifact **`M5FrameGen-POCO-M5-debug`**.
4. Install APK di POCO M5, beri izin **Tampil di atas aplikasi lain**, dan izinkan akses **Root (KernelSU)** jika ingin memakai menu Root Tune.
