# Xbox Cloud TV (WebView Wrapper)

Wrapper Android TV (minimo **Android TV 12 / API 31**) in Kotlin per **Xbox Cloud Gaming** (`https://play.xbox.com`), ottimizzato per streaming 1080p e supporto nativo della Gamepad API.

## Caratteristiche principali

- **Android TV 12+ (`minSdk = 31`, `targetSdk = 35`)**: tema fullscreen scuro `#101010`, orientamento landscape, banner Android TV (`320x180dp`) e supporto `LEANBACK_LAUNCHER` + `LAUNCHER`.
- **Chromium WebView & Auth**: JavaScript, DOM Storage, database, cookie e cookie di terze parti (`flush()` su `onPause`/`onStop`), flusso OAuth Microsoft interno (`login.live.com`, `login.microsoftonline.com`), concessione permessi DRM (`RESOURCE_PROTECTED_MEDIA_ID`) e microfono WebRTC (`RESOURCE_AUDIO_CAPTURE`).
- **Auto-Risoluzione (720p / 1080p / 1440p), H.264 High Profile e Filtro Bilanciato**:
  - User-Agent Windows Desktop Edge/Chrome, Client Hints (`WebSettingsCompat.setUserAgentMetadata` con piattaforma `Windows`, `navigator.platform = "Win32"`) e priorità automatica a **H.264 High Profile** in WebRTC per ridurre gli artefatti di compressione a 60 fps.
  - Selezione automatica del profilo target (`720p`, `1080p` o `1440p`) in base a risoluzione fisica del pannello TV, decoder hardware H.264 60fps (`MediaCodecList`) e banda stimata (`ConnectivityManager`), mantenendo il viewport di gioco allineato a `1920×1080` (scala intera 1:2 su pannelli 4K) finché lo stream non è effettivamente `1440p`.
  - Scaling dinamico via `WebViewCompat.addDocumentStartJavaScript` su `https://*.xbox.com`: UI leggibile in **Modalità Menu** (`1280×720`) e passaggio a **Modalità In-Game** solo sullo stream WebRTC reale con Toast della risoluzione effettiva.
  - **Filtro video Clarity Boost single-pass**: ottimizzato a singolo passaggio (`x=0% y=0% 100%×100%`) su `1920×1080` e impostato di default su **Bilanciato (Nitidezza Fast)**; regolabile al volo (`Disattivato (Overlay Puro)` / `Bilanciato (Nitidezza Fast)` / `Nitidezza Media (Single-Pass)` / `Contrasto+ (No SVG)`) tramite tasto **MENU / INFO / SETTINGS / BLU** o **pressione prolungata di Indietro** sul telecomando TV.
- **Gamepad API**: focus persistente sulla WebView, intercettazione di `KEYCODE_BACK` da `SOURCE_GAMEPAD`/`SOURCE_JOYSTICK` o `FLAG_FALLBACK` (evita che il tasto **B** chiuda l'app) e gestione del tasto Indietro del telecomando TV tramite `OnBackPressedDispatcher` (doppia pressione entro 2 secondi per uscire).

## Compilazione APK

### GitHub Actions (consigliato)
Il workflow [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) compila automaticamente l'APK release (con R8/minify, `shrinkResources` e firma persistente tramite i secret `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` — permettendo gli aggiornamenti senza disinstallare l'app) su `push` in `main`, tag `v*` o manualmente via `workflow_dispatch` usando JDK 17 e Gradle 8.9. L'APK viene pubblicato sia come artifact `xbox-tv-webview-apk` sia nella sezione **GitHub Releases** (`xbox-tv-webview.apk`).

### Build locale (richiede Android SDK + Gradle 8.9)
```bash
gradle assembleRelease
```
L'APK viene generato in `app/build/outputs/apk/release/app-release.apk`.
