# Xbox Cloud TV (WebView Wrapper)

Wrapper Android TV (minimo **Android TV 12 / API 31**) in Kotlin per **Xbox Cloud Gaming** (`https://play.xbox.com`), ottimizzato per streaming 1080p e supporto nativo della Gamepad API.

## Caratteristiche principali

- **Android TV 12+ (`minSdk = 31`, `targetSdk = 35`)**: tema fullscreen scuro `#101010`, orientamento landscape, banner Android TV (`320x180dp`) e supporto `LEANBACK_LAUNCHER` + `LAUNCHER`.
- **Chromium WebView & Auth**: JavaScript, DOM Storage, database, cookie e cookie di terze parti (`flush()` su `onPause`/`onStop`), flusso OAuth Microsoft interno (`login.live.com`, `login.microsoftonline.com`), concessione permessi DRM (`RESOURCE_PROTECTED_MEDIA_ID`) e microfono WebRTC (`RESOURCE_AUDIO_CAPTURE`).
- **Sblocco 1080p e scaling dinamico**:
  - User-Agent Windows Desktop Edge/Chrome e Client Hints (`WebSettingsCompat.setUserAgentMetadata` con piattaforma `Windows` e `navigator.platform = "Win32"`) per negoziare il profilo WebRTC 1080p HQ ed evitare il fallback Android a 720p.
  - Scaling dinamico del viewport via `WebViewCompat.addDocumentStartJavaScript` (con fallback in `onPageFinished`) su `https://*.xbox.com`: UI leggibile in **Modalità Menu** (`1280×720`) e passaggio automatico a **Modalità In-Game** (`1920×1080` + CSS `100vw` × `100vh` `object-fit: contain`) all'avvio del gioco, con notifica Toast della risoluzione effettiva dello stream.
- **Gamepad API**: focus persistente sulla WebView, intercettazione di `KEYCODE_BACK` da `SOURCE_GAMEPAD`/`SOURCE_JOYSTICK` o `FLAG_FALLBACK` (evita che il tasto **B** chiuda l'app) e gestione del tasto Indietro del telecomando TV tramite `OnBackPressedDispatcher` (doppia pressione entro 2 secondi per uscire).

## Compilazione APK

### GitHub Actions (consigliato)
Il workflow [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) compila automaticamente l'APK release (con R8/minify, `shrinkResources` e firma debug per sideload immediato) su `push` in `main`, tag `v*` o manualmente via `workflow_dispatch` usando JDK 17 e Gradle 8.9. L'APK viene pubblicato sia come artifact `xbox-tv-webview-apk` sia nella sezione **GitHub Releases** (`xbox-tv-webview.apk`).

### Build locale (richiede Android SDK + Gradle 8.9)
```bash
gradle assembleRelease
```
L'APK viene generato in `app/build/outputs/apk/release/app-release.apk`.
