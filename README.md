# Xbox Cloud TV (WebView Wrapper)

Wrapper Android TV (minimo **Android TV 12 / API 31**) in Kotlin per **Xbox Cloud Gaming** (`https://play.xbox.com`), ottimizzato per streaming 1080p HQ e supporto nativo della Gamepad API.

## Caratteristiche principali

- **Android TV 12+ (`minSdk = 31`, `targetSdk = 35`)**: tema fullscreen scuro `#101010`, orientamento landscape, banner Android TV (`320x180dp`) e supporto `LEANBACK_LAUNCHER` + `LAUNCHER`.
- **Chromium WebView & Auth**: JavaScript, DOM Storage, database, cookie e cookie di terze parti (`flush()` su `onPause`/`onStop`), flusso OAuth Microsoft interno (`login.live.com`, `login.microsoftonline.com`), concessione permessi DRM (`RESOURCE_PROTECTED_MEDIA_ID`) e microfono WebRTC (`RESOURCE_AUDIO_CAPTURE`).
- **Sblocco 1080p-HQ (`tizen` + SDP 20 Mbps) e WebGL2 AMD FidelityFX CAS**:
  - User-Agent Windows Desktop Edge/Chrome, Client Hints (`WebSettingsCompat.setUserAgentMetadata`), intercettazione `fetch` su `/sessions/cloud/play` (`x-ms-device-info` con `osName: "tizen"` stile Better xCloud) e **patch WebRTC SDP** per forzare **H.264 High Profile** e bitrate fino a **20 Mbps** (`b=AS:20000`).
  - Scaling dinamico via `WebViewCompat.addDocumentStartJavaScript` su `https://*.xbox.com`: UI leggibile in **Modalità Menu** (`1280×720`) e passaggio a **Modalità In-Game** (`1920×1080` esatto 1:2 su pannelli 4K) solo sullo stream WebRTC reale con Toast della risoluzione effettiva.
  - **Renderer WebGL2 AMD CAS (`desynchronized: true`, `antialias: false`, upload `gl.RGB`, trucco `1×1px` sul `<video>` Android TV)**: di default su **WebGL2 CAS 60fps (Better xCloud)**, regolabile al volo (`WebGL2 CAS 60fps` / `WebGL2 CAS 45fps` / `WebGL2 CAS 30fps` / `Nativo 60fps (1080p-HQ Puro)`) tramite tasto **MENU / INFO / SETTINGS / BLU** o **pressione prolungata di Indietro** sul telecomando TV.
  - **Ottimizzazione UI Menu su Smart TV**: disattiva `backdrop-filter`, sfondi dinamici pesanti (`BackgroundImageAbsoluteContainer`) e animazioni delle card, mette in pausa eventuali trailer in background, silenzia i log console via IPC, blocca gli endpoint di telemetria in `shouldInterceptRequest` (`204 No Content`) e limita il `MutationObserver` al solo `<head>`.
- **Gamepad API**: focus persistente sulla WebView, intercettazione di `KEYCODE_BACK` da `SOURCE_GAMEPAD`/`SOURCE_JOYSTICK` o `FLAG_FALLBACK` (evita che il tasto **B** chiuda l'app) e gestione del tasto Indietro del telecomando TV tramite `OnBackPressedDispatcher` (doppia pressione entro 2 secondi per uscire).

## Compilazione APK

### GitHub Actions (consigliato)
Il workflow [.github/workflows/build-apk.yml](.github/workflows/build-apk.yml) compila automaticamente l'APK release (con R8/minify, `shrinkResources` e firma persistente tramite i secret `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` — permettendo gli aggiornamenti senza disinstallare l'app) su `push` in `main`, tag `v*` o manualmente via `workflow_dispatch` usando JDK 17 e Gradle 8.9. L'APK viene pubblicato sia come artifact `xbox-tv-webview-apk` sia nella sezione **GitHub Releases** (`xbox-tv-webview.apk`).

### Build locale (richiede Android SDK + Gradle 8.9)
```bash
gradle assembleRelease
```
L'APK viene generato in `app/build/outputs/apk/release/app-release.apk`.
