# Xbox Cloud TV (WebView Wrapper)

Wrapper Android TV (minimo **Android TV 12 / API 31**) in Kotlin per **Xbox Cloud Gaming** (`https://play.xbox.com`), ottimizzato per streaming 1080p e supporto nativo della Gamepad API.

## Caratteristiche principali

- **Android TV 12+ (`minSdk = 31`, `targetSdk = 35`)**: tema fullscreen scuro `#101010`, orientamento landscape, banner Android TV (`320x180dp`) e supporto `LEANBACK_LAUNCHER` + `LAUNCHER`.
- **Chromium WebView & Auth**: JavaScript, DOM Storage, database, cookie e cookie di terze parti (`flush()` su `onPause`/`onStop`), flusso OAuth Microsoft interno (`login.live.com`, `login.microsoftonline.com`), concessione permessi DRM (`RESOURCE_PROTECTED_MEDIA_ID`) e microfono WebRTC (`RESOURCE_AUDIO_CAPTURE`).
- **Auto-Risoluzione (720p / 1080p / 1440p) e scaling dinamico**:
  - User-Agent Windows Desktop Edge/Chrome e Client Hints (`WebSettingsCompat.setUserAgentMetadata` con piattaforma `Windows` e `navigator.platform = "Win32"`) per negoziare i profili HQ (nota: Xbox Cloud Gaming supporta al massimo **1440p** con Ultimate, non 4K).
  - Selezione automatica del profilo target (`720p`, `1080p` o `1440p`) in base a risoluzione fisica del pannello TV, supporto hardware decoder H.264 60fps (`MediaCodecList`) e banda stimata (`ConnectivityManager`).
  - Scaling dinamico del viewport via `WebViewCompat.addDocumentStartJavaScript` (con fallback in `onPageFinished`) su `https://*.xbox.com`: UI leggibile in **Modalità Menu** (`1280×720`) e passaggio automatico a **Modalità In-Game** (solo sullo stream WebRTC reale, ignorando trailer e video pubblicitari) con notifica Toast della risoluzione effettiva negoziata.
  - **Filtro video Clarity Boost in-game (opzionale)**: impostato su **Disattivato (Zero Lag)** di default per mantenere attivo l'overlay hardware zero-copy a 60 fps senza scatti; regolabile al volo (`Disattivato (Zero Lag)` / `Contrasto+ (Leggero)` / `Nitidezza Leggera (GPU)` / `Nitidezza Media (GPU)`) tramite tasto **MENU / INFO / SETTINGS / BLU** oppure **pressione prolungata di Indietro** sul telecomando TV.
- **Gamepad API**: focus persistente sulla WebView, intercettazione di `KEYCODE_BACK` da `SOURCE_GAMEPAD`/`SOURCE_JOYSTICK` o `FLAG_FALLBACK` (evita che il tasto **B** chiuda l'app) e gestione del tasto Indietro del telecomando TV tramite `OnBackPressedDispatcher` (doppia pressione entro 2 secondi per uscire).

## Compilazione APK

### GitHub Actions (consigliato)
Il workflow [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) compila automaticamente l'APK release (con R8/minify, `shrinkResources` e firma persistente tramite i secret `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` — permettendo gli aggiornamenti senza disinstallare l'app) su `push` in `main`, tag `v*` o manualmente via `workflow_dispatch` usando JDK 17 e Gradle 8.9. L'APK viene pubblicato sia come artifact `xbox-tv-webview-apk` sia nella sezione **GitHub Releases** (`xbox-tv-webview.apk`).

### Build locale (richiede Android SDK + Gradle 8.9)
```bash
gradle assembleRelease
```
L'APK viene generato in `app/build/outputs/apk/release/app-release.apk`.
