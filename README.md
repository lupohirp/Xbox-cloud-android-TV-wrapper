# Xbox Cloud TV (WebView Wrapper)

Wrapper Android TV (minimo **Android TV 12 / API 31**) in Kotlin per **Xbox Cloud Gaming** (`https://play.xbox.com`), ottimizzato per streaming 1080p, supporto nativo della Gamepad API e menu impostazioni stile Better xCloud navigabile con telecomando TV o controller.

## Caratteristiche principali

- **Android TV 12+ (`minSdk = 31`, `targetSdk = 35`)**: tema fullscreen scuro `#101010`, orientamento landscape, banner Android TV (`320x180dp`) e supporto `LEANBACK_LAUNCHER` + `LAUNCHER`.
- **Chromium WebView & Auth**: JavaScript, DOM Storage, database, cookie e cookie di terze parti (`flush()` su `onPause`/`onStop`), flusso OAuth Microsoft interno (`login.live.com`, `login.microsoftonline.com`), concessione permessi DRM (`RESOURCE_PROTECTED_MEDIA_ID`) e microfono WebRTC (`RESOURCE_AUDIO_CAPTURE`).
- **Menu Impostazioni Stream stile Better xCloud (apribile con Indietro lungo ~0,5s, tasto MENU/INFO/BLU o pulsante `⚙️ Impostazioni`)**:
  - **Player Video:** `Video (Default)` (hardware overlay + filtro SVG USM), `WebGL2 CAS (Compatibile TV)` (`desynchronized: false`, evita la schermata bianca su Bravia/Mali), `WebGL2 CAS (Desync)`.
  - **Clarity Boost & Colori (live):** `Nitidezza` (`0–10`), `Limite FPS` (`60` / `45` / `30`), `Contrasto`, `Saturazione`, `Luminosità` (`80%–130%`).
  - **Rete & Stream:** `Risoluzione Stream` (`1080p (Default)` / `1080p-HQ (Tizen)` / `720p`), `Profilo Codec H.264` (`Default` / `High-Main` / `Standard` / `Low`), `Bitrate Massimo` (`Auto` / `8–20 Mbps`).
  - **Statistiche Live & UI:** barra statistiche WebRTC in alto (`RIS`, `FPS`, `BITRATE`, `DECODE ms`, `PING`) e toggle `Velocizza Menu TV` (`backdrop-filter: none`, sfondi dinamici nascosti, animazioni card disabilitate, blocco telemetria `204`).
- **Scaling dinamico Menu vs. In-Game**: UI leggibile in **Modalità Menu** (`1280×720`) e passaggio a **Modalità In-Game** (`1920×1080` esatto 1:2 su pannelli 4K) sullo stream WebRTC reale.
- **Gamepad API**: focus persistente sulla WebView, intercettazione di `KEYCODE_BACK` da `SOURCE_GAMEPAD`/`SOURCE_JOYSTICK` o `FLAG_FALLBACK` (evita che il tasto **B** chiuda l'app) e gestione del tasto Indietro del telecomando TV tramite `OnBackPressedDispatcher`.

## Compilazione APK

### GitHub Actions (consigliato)
Il workflow [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) compila automaticamente l'APK release (con R8/minify, `shrinkResources` e firma persistente tramite i secret `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` — permettendo gli aggiornamenti senza disinstallare l'app) su `push` in `main`, tag `v*` o manualmente via `workflow_dispatch` usando JDK 17 e Gradle 8.9. L'APK viene pubblicato sia come artifact `xbox-tv-webview-apk` sia nella sezione **GitHub Releases** (`xbox-tv-webview.apk`).

### Build locale (richiede Android SDK + Gradle 8.9)
```bash
gradle assembleRelease
```
L'APK viene generato in `app/build/outputs/apk/release/app-release.apk`.
