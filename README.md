# Xbox Cloud TV (WebView Wrapper)

Wrapper Android TV (minimo **Android TV 12 / API 31**) in Kotlin per **Xbox Cloud Gaming** (`https://play.xbox.com`), ottimizzato per streaming 1080p e supporto nativo della Gamepad API.

## Caratteristiche principali

- **Android TV 12+ (`minSdk = 31`, `targetSdk = 35`)**: tema fullscreen scuro `#101010`, orientamento landscape, banner Android TV (`320x180dp`) e supporto `LEANBACK_LAUNCHER` + `LAUNCHER`.
- **Chromium WebView & Auth**: JavaScript, DOM Storage, database, cookie e cookie di terze parti (`flush()` su `onPause`/`onStop`), flusso OAuth Microsoft interno (`login.live.com`, `login.microsoftonline.com`), concessione permessi DRM (`RESOURCE_PROTECTED_MEDIA_ID`) e microfono WebRTC (`RESOURCE_AUDIO_CAPTURE`).
- **Sblocco 1080p HQ, Patch SDP e Renderer WebGL 30/45/60fps**:
  - User-Agent Windows Desktop Edge/Chrome, Client Hints (`WebSettingsCompat.setUserAgentMetadata` con piattaforma `Windows`, `navigator.platform = "Win32"`) e **patch WebRTC SDP** (`setLocalDescription`/`setRemoteDescription`) per forzare **H.264 High Profile** (`6400`) e bitrate fino a **20 Mbps** (`b=AS:20000`).
  - Selezione automatica `1080p` / `720p` in base a risoluzione del display, decoder hardware H.264@60fps (`MediaCodecList`) e banda stimata (`ConnectivityManager`).
  - Scaling dinamico via `WebViewCompat.addDocumentStartJavaScript` su `https://*.xbox.com`: UI leggibile in **Modalità Menu** (`1280×720`) e passaggio a **Modalità In-Game** (`1920×1080` esatto 1:2 su pannelli 4K) solo sullo stream WebRTC reale con Toast della risoluzione effettiva.
  - **Renderer WebGL `1920×1080` 5-tap `mediump`**: sostituisce i pesanti filtri CSS/SVG con uno shader hardware leggero e frame pacing regolabile (`WebGL Nitido 30fps (Via di mezzo)` di default, `WebGL Nitido 45fps (Bilanciato)`, `WebGL Nitido 60fps (Max)`, `Nativo 60fps (Senza Filtro)`) tramite tasto **MENU / INFO / SETTINGS / BLU** o **pressione prolungata di Indietro** sul telecomando TV.
- **Gamepad API**: focus persistente sulla WebView, intercettazione di `KEYCODE_BACK` da `SOURCE_GAMEPAD`/`SOURCE_JOYSTICK` o `FLAG_FALLBACK` (evita che il tasto **B** chiuda l'app) e gestione del tasto Indietro del telecomando TV tramite `OnBackPressedDispatcher` (doppia pressione entro 2 secondi per uscire).

## Compilazione APK

### GitHub Actions (consigliato)
Il workflow [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) compila automaticamente l'APK release (con R8/minify, `shrinkResources` e firma persistente tramite i secret `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` — permettendo gli aggiornamenti senza disinstallare l'app) su `push` in `main`, tag `v*` o manualmente via `workflow_dispatch` usando JDK 17 e Gradle 8.9. L'APK viene pubblicato sia come artifact `xbox-tv-webview-apk` sia nella sezione **GitHub Releases** (`xbox-tv-webview.apk`).

### Build locale (richiede Android SDK + Gradle 8.9)
```bash
gradle assembleRelease
```
L'APK viene generato in `app/build/outputs/apk/release/app-release.apk`.
