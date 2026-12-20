# M5 FrameGen v3.0 (Pure Frame Generation — POCO M5)

Murni **Frame Generation** khusus **POCO M5 (Mali-G57 MC2 / Android 13)** — **tanpa** GPU lock, CPU governor, SkiaGL override, lisensi, maupun modifikasi boot/SurfaceFlinger.

## Yang Diubah di v3.0
- Semua skrip root tuning (`m5_opt.sh` / `gpufreqv2` / `taskset` / `refresh_rate`) **dihapus total** agar tidak bentrok dengan modul lain di HP kamu.
- Fokus penuh ke pipeline **Zero-Waste GLSL ES 3.0** (`Luma` di channel Alpha, `mediump` FP16, smooth bilinear MV blending, UI/HUD Guard), `eglSwapInterval(0)` non-blocking, *timestamp pacing* (`BYP` otomatis jika game ≥ 52 FPS di mode 60Hz), rotasi portrait/landscape dinamis, dan **`eSkipScreenshot` (`0x40`)** lewat `SurfaceControl`.
- Dilengkapi **Mode Passthrough (Uji 1:1)** untuk mengecek kecerahan & delay sebelum interpolasi aktif.

## Cara Build (GitHub Actions)
1. Ekstrak ZIP ini ke folder repo GitHub kamu di Termux.
2. `git add . && git commit -m "M5 FrameGen v3.0 pure" && git push`
3. Buka tab **Actions** → download artifact **`M5FrameGen-v3.0-debug`**.
