package com.example.xboxtv.settings

/**
 * User-facing description of every setting, shared by the home settings screen and the in-stream
 * menu: a clear title, what the setting does, a note for each value and when it takes effect.
 */
object SettingsCatalog {

    enum class Section(val title: String) {
        STREAM("Qualità dello stream"),
        PICTURE("Immagine"),
        CONTROLLER("Controller"),
        INTERFACE("Interfaccia"),
    }

    enum class Applies(val label: String) {
        LIVE("Si applica subito"),
        NEXT_STREAM("Si applica al prossimo avvio del gioco (o con \"Riconnetti stream\")"),
    }

    class Choice(val label: String, val note: String, val recommended: Boolean = false)

    class Setting(
        val section: Section,
        val title: String,
        val summary: String,
        val applies: Applies,
        val choices: List<Choice>,
        private val read: (AppSettings) -> Int,
        private val write: (AppSettings, Int) -> Unit,
    ) {
        fun index(s: AppSettings) = read(s).coerceIn(0, choices.size - 1)
        fun current(s: AppSettings) = choices[index(s)]

        /** Moves the value by [delta]; with [wrap] it cycles past the ends. Returns false if unchanged. */
        fun step(s: AppSettings, delta: Int, wrap: Boolean = false): Boolean {
            val i = index(s)
            val n = if (wrap) Math.floorMod(i + delta, choices.size) else (i + delta).coerceIn(0, choices.size - 1)
            if (n == i) return false
            write(s, n)
            return true
        }

        /** "Value" plus a recommended marker, as shown next to the title. */
        fun valueLabel(s: AppSettings) = current(s).let { if (it.recommended) "${it.label} ★" else it.label }
    }

    private val BITRATES = listOf(0, 5000, 8000, 12000, 15000, 20000)

    val resolution = Setting(
        Section.STREAM, "Risoluzione",
        "Risoluzione che il server Xbox invia; la TV la adatta comunque a tutto schermo. " +
            "I giochi gratuiti con pubblicità arrivano sempre a 720p: lo decide Xbox.",
        Applies.NEXT_STREAM,
        listOf(
            Choice("720p", "Meno dati: utile se la rete è lenta o lo stream scatta."),
            Choice("1080p", "Piena risoluzione con il profilo PC."),
            Choice("1080p HQ", "1080p con il profilo delle Smart TV, che di solito ha un bitrate più alto.", recommended = true),
        ),
        read = { it.resolution.ordinal },
        write = { s, i -> s.resolution = AppSettings.Resolution.entries[i] },
    )

    val codec = Setting(
        Section.STREAM, "Profilo codec video",
        "Come viene compresso il video H.264. Il server usa il primo profilo che supporta.",
        Applies.NEXT_STREAM,
        listOf(
            Choice("High", "Compressione più efficiente: meno blocchi a parità di bitrate.", recommended = true),
            Choice("Automatico", "Ordine predefinito di WebRTC: su questa TV equivale a Baseline."),
            Choice("Baseline", "Compressione più semplice, più blocchi. Usalo solo se con High lo stream scatta."),
        ),
        read = { it.codecProfile.ordinal },
        write = { s, i -> s.codecProfile = AppSettings.CodecProfile.entries[i] },
    )

    val bitrate = Setting(
        Section.STREAM, "Limite bitrate",
        "Il bitrate lo decide il server Xbox (circa 10–15 Mbps a 1080p). Questo limite può solo " +
            "abbassarlo, per reti lente o condivise: non può alzarlo.",
        Applies.NEXT_STREAM,
        BITRATES.map { kbps ->
            if (kbps == 0) Choice("Nessuno", "Decide il server: la qualità migliore possibile.", recommended = true)
            else Choice("${kbps / 1000} Mbps", "Lo stream non supera ${kbps / 1000} Mbps." +
                if (kbps < 12000) " A 1080p i blocchi aumentano." else "")
        },
        read = { BITRATES.indexOf(it.maxBitrateKbps).coerceAtLeast(0) },
        write = { s, i -> s.maxBitrateKbps = BITRATES[i] },
    )

    val sharpness = Setting(
        Section.PICTURE, "Nitidezza AMD FSR",
        "Filtro RCAS di AMD FidelityFX FSR 1, calcolato dalla GPU della TV: recupera i dettagli " +
            "che la compressione ammorbidisce, senza aloni.",
        Applies.LIVE,
        (0..10).map { v ->
            when (v) {
                0 -> Choice("Spenta", "Immagine così come arriva dal server.")
                in 1..4 -> Choice("$v", "Effetto leggero.")
                in 5..8 -> Choice("$v", "Dettagli più definiti: il valore consigliato.", recommended = v == 6)
                else -> Choice("$v", "Effetto forte: rende più visibili anche i blocchi della compressione.")
            }
        },
        read = { it.sharpness },
        write = { s, i -> s.sharpness = i },
    )

    val deband = Setting(
        Section.PICTURE, "Riduzione banding",
        "Ammorbidisce le sfumature a gradini e i blocchi nelle zone piatte e scure (cieli, ombre, " +
            "nebbia), dove la compressione si vede di più. Non tocca bordi e dettagli.",
        Applies.LIVE,
        listOf(
            Choice("Off", "Nessun filtro."),
            Choice("Leggera", "Toglie le scalette più evidenti senza perdere texture.", recommended = true),
            Choice("Forte", "Sfumature più lisce, ma può appiattire le texture molto fini."),
        ),
        read = { it.deband },
        write = { s, i -> s.deband = i },
    )

    private fun percent(
        title: String, summary: String, values: List<Int>, read: (AppSettings) -> Int, write: (AppSettings, Int) -> Unit,
        below: String, above: String,
    ) = Setting(
        Section.PICTURE, title, summary, Applies.LIVE,
        values.map { v ->
            when {
                v == 100 -> Choice("100%", "Immagine originale.", recommended = true)
                v < 100 -> Choice("$v%", below)
                else -> Choice("$v%", above)
            }
        },
        read = { s -> values.indexOf(read(s)).let { if (it < 0) values.indexOf(100) else it } },
        write = { s, i -> write(s, values[i]) },
    )

    val brightness = percent(
        "Luminosità", "Schiarisce o scurisce tutta l'immagine.",
        (70..130 step 5).toList(), { it.brightness }, { s, v -> s.brightness = v },
        below = "Più scura: attenua i bianchi troppo carichi.", above = "Più chiara: aiuta a vedere nelle scene buie.",
    )

    val contrast = percent(
        "Contrasto", "Differenza fra zone chiare e scure.",
        (70..130 step 5).toList(), { it.contrast }, { s, v -> s.contrast = v },
        below = "Più morbido: bianchi meno bruciati, neri meno chiusi.", above = "Più deciso: immagine più incisiva.",
    )

    val saturation = percent(
        "Saturazione", "Intensità dei colori.",
        (50..150 step 10).toList(), { it.saturation }, { s, v -> s.saturation = v },
        below = "Colori più tenui.", above = "Colori più vivaci.",
    )

    val fillScreen = Setting(
        Section.PICTURE, "Formato immagine",
        "Come adattare il video allo schermo della TV.",
        Applies.LIVE,
        listOf(
            Choice("Adatta", "Mostra tutta l'immagine: bande nere se il formato non è 16:9.", recommended = true),
            Choice("Riempi", "Riempie lo schermo tagliando i bordi dell'immagine."),
        ),
        read = { if (it.fillScreen) 1 else 0 },
        write = { s, i -> s.fillScreen = i == 1 },
    )

    val vibration = Setting(
        Section.CONTROLLER, "Vibrazione",
        "Inoltra al controller la vibrazione del gioco, se il controller la supporta.",
        Applies.LIVE,
        listOf(
            Choice("Off", "Nessuna vibrazione."),
            Choice("On", "Il controller vibra come su Xbox.", recommended = true),
        ),
        read = { if (it.vibration) 1 else 0 },
        write = { s, i -> s.vibration = i == 1 },
    )

    val stats = Setting(
        Section.INTERFACE, "Statistiche in gioco",
        "Mostra in alto risoluzione, fps, bitrate, ping e pacchetti persi.",
        Applies.LIVE,
        listOf(
            Choice("Off", "Nessuna sovrimpressione."),
            Choice("On", "Utile per capire se i blocchi dipendono dalla rete (bitrate basso o pacchetti persi)."),
        ),
        read = { if (it.showStats) 1 else 0 },
        write = { s, i -> s.showStats = i == 1 },
    )

    val all = listOf(resolution, codec, bitrate, sharpness, deband, brightness, contrast, saturation, fillScreen, vibration, stats)
}
