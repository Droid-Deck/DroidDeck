package com.droiddeck.launcher.core

/**
 * The in-game upscaler (tools/upscale): bridge DLLs stand in for a game's own DLSS / FidelityFX / FSR 2/3 /
 * XeSS DLLs and hand each frame to the VK_LAYER_DROIDDECK_upscale layer, which runs FSR 4 (GPU or Hexagon NPU),
 * XeSS 3 DP4a or a basic temporal upscaler in its place. Ported from Winlator-NeuralScale
 * (michaelisomer-cyber, GPL-3.0, a fork of StevenMXZ/Winlator-Ludashi).
 *
 * Per game it is a few entries of the game environment; droiddeck-game-env turns them into the DLL overrides,
 * the bridge folder, the layer switch and the files the layer reads.
 */
object GameUpscaler {
    const val MODE = "DROIDDECK_UPSCALE_MODE"
    const val ENGINE = "DROIDDECK_UPSCALE_ENGINE"
    const val SHARPNESS = "DROIDDECK_UPSCALE_SHARPNESS"
    const val NPU_SYNC = "DROIDDECK_UPSCALE_NPU_SYNC"
    const val SIGFIX = "DROIDDECK_UPSCALE_SIGFIX"
    /** The game draws at a fixed share of its output instead of the size its own quality menu picks. */
    const val RENDER = "DROIDDECK_UPSCALE_RENDER"

    val keys = listOf(MODE, ENGINE, SHARPNESS, NPU_SYNC, SIGFIX, RENDER)

    /**
     * Render size: output / render ratios the bridges answer every quality query with (tools/upscale/bridges dd_env.h
     * dd_render_scale; the same ratios as their own Quality / Balanced / Performance / Ultra performance).
     */
    enum class RenderSize(val id: String, val ratio: Float) {
        QUALITY("quality", 1.5f),
        BALANCED("balanced", 1.7f),
        PERFORMANCE("performance", 2.0f),
        ULTRA("ultra", 3.0f);

        /** The render size for [output], rounded down to even sizes like the DLSS bridge does. */
        fun size(output: Pair<Int, Int>): Pair<Int, Int> =
            ((output.first / ratio).toInt() and 1.inv()).coerceAtLeast(2) to ((output.second / ratio).toInt() and 1.inv()).coerceAtLeast(2)

        companion object {
            fun byId(id: String?): RenderSize? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }
        }
    }

    /** Which of the game's upscalers are replaced, and what GPU the game is shown. */
    enum class Mode(val id: String) {
        /**
         * Decided at each launch (droiddeck-game-env upscale_scan): on when the game folder has the DLLs the bridges
         * replace, as [DLSS] when it has nvngx_dlss.dll (the NVIDIA spoof only then), else as [FSR_XESS]; off without
         * them. What a game gets when nothing is stored. Ported from Bannerlator b9c9800c.
         */
        AUTO("auto"),
        /** FidelityFX (FSR 4 API), FSR 2/3 and XeSS games; the real GPU is reported. */
        FSR_XESS("fsr"),
        /** DLSS games: also nvngx + nvapi64, and the game sees an RTX 2060. */
        DLSS("dlss"),
        /** Games whose FSR 4 path wants an RDNA 4 card: the game sees a Radeon RX 9070 XT, shader model 6.8. */
        NATIVE_FSR4("native");

        companion object {
            fun byId(id: String?): Mode? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }
        }
    }

    /** Stored for a game the player switched off. Nothing stored is off too: the upscaler is opt-in per game. */
    const val OFF = "off"

    /** What runs in the game's upscaler's place. Ids are the layer's backend names (fsr4_layer.c parse_backend_str). */
    enum class Engine(val id: String, val npu: Boolean) {
        FSR4_LITE_GPU("fsr4_1_lite_gpu", false),
        FSR4_FULL_GPU("fsr4_1_full_gpu", false),
        XESS("xess3_gpu", false),
        BASIC("fsr3_gpu", false),
        SGSR2("sgsr2_gpu", false),
        FSR4_NPU("fsr4_1_full_npu", true),
        FSR4_LITE_NPU("fsr4_1_lite_npu", true);

        companion object {
            /** Saved before full FSR 4.1 replaced FSR 4.0 on the NPU (NeuralScale r5). */
            private const val LEGACY_FSR4_NPU = "fsr4_0_npu"

            fun byId(id: String?): Engine? {
                val key = id?.trim()?.lowercase()
                return if (key == LEGACY_FSR4_NPU) FSR4_NPU else entries.firstOrNull { it.id == key }
            }
        }
    }

    val DEFAULT_ENGINE = Engine.FSR4_LITE_GPU
    const val DEFAULT_SHARPNESS = 55
    val sharpnessSteps = listOf(0, 25, 40, 55, 70, 85, 100)

    data class Choice(
        val mode: Mode,
        val engine: Engine = DEFAULT_ENGINE,
        val sharpness: Int = DEFAULT_SHARPNESS,
        val npuSync: Boolean = false,
        val signatureFix: Boolean = true,
        /** Null: the game's own quality choice decides its render size. */
        val render: RenderSize? = null,
    )

    /** The game's setting: null when it is switched off ([OFF], or a value this build does not know). */
    fun choice(config: GameEnvironment.Config, scope: String): Choice? {
        if (scope.isEmpty()) return null
        val entries = config.games[scope].orEmpty()
        val stored = entries[MODE]?.trim()?.lowercase().orEmpty()
        val mode = Mode.byId(stored) ?: return null
        return Choice(
            mode = mode,
            engine = Engine.byId(entries[ENGINE]) ?: DEFAULT_ENGINE,
            sharpness = entries[SHARPNESS]?.toIntOrNull()?.coerceIn(0, 100) ?: DEFAULT_SHARPNESS,
            // NPU sync is gone (only ever slower; Winlator-NeuralScale v6 dropped it too): a stored "1" is ignored.
            npuSync = false,
            signatureFix = entries[SIGFIX] != "0",
            render = RenderSize.byId(entries[RENDER]),
        )
    }

    /** Off is stored as [OFF] (the in-game menu keeps a game the player switched off); every mode is stored. */
    fun entries(choice: Choice?): Map<String, String> = when {
        choice == null -> mapOf(MODE to OFF)
        else -> buildMap {
            put(MODE, choice.mode.id)
            put(ENGINE, choice.engine.id)
            put(SHARPNESS, choice.sharpness.coerceIn(0, 100).toString())
            choice.render?.let { put(RENDER, it.id) }
            // DLSS games need NGX to accept the bridge DLLs; on unless the player switched it off (stored as "0").
            // Auto runs a game with DLSS files in DLSS mode, so it keeps the choice too.
            if (choice.mode == Mode.DLSS || choice.mode == Mode.AUTO) put(SIGFIX, if (choice.signatureFix) "1" else "0")
        }
    }

    fun withChoice(config: GameEnvironment.Config, scope: String, choice: Choice?): GameEnvironment.Config {
        require(scope.isNotEmpty() && GameEnvironment.validScope(scope))
        val kept = config.entries(scope).filterKeys { it !in keys }
        return config.withEntries(scope, kept + entries(choice))
    }

    /** NPU engines on a device without a usable Hexagon NPU run the matching GPU engine instead. */
    fun effectiveEngine(engine: Engine, npuAvailable: Boolean): Engine = when {
        !engine.npu || npuAvailable -> engine
        engine == Engine.FSR4_NPU -> Engine.FSR4_FULL_GPU
        else -> Engine.FSR4_LITE_GPU
    }

    /** The control file the layer polls (fsr4_layer.c read_live_ctrl): backend, sharpness 0..1, NPU sync, on/off. */
    fun controlText(engine: Engine, sharpness: Int, npuSync: Boolean, enabled: Boolean): String =
        "enabled=${if (enabled) 1 else 0}\nbackend=${engine.id}\nsharpness=" +
            String.format(java.util.Locale.ROOT, "%.2f", sharpness.coerceIn(0, 100) / 100f) +
            "\nnpu_sync=${if (npuSync) 1 else 0}\n"

    /** One status file the layer writes (fsr4_layer.c write_live_status): key=value lines. */
    data class Status(
        val active: Boolean,
        val npu: Boolean,
        val backendTag: String,
        val render: String,
        val output: String,
        /** Null until the layer has a measurement: it writes 0 before its first GPU timestamp result. */
        val gpuMs: Float?,
        val npuMs: Float?,
        val reason: String,
        val timestampMs: Long,
        /** The layer's switch is on (its control file or the launch settings). */
        val enabled: Boolean = true,
    ) {
        /** The time of the engine in use: NPU time on the NPU, else GPU time. */
        val ms: Float? get() = if (npu) npuMs else gpuMs
    }

    fun parseStatus(text: String): Status? {
        val values = text.lineSequence().mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) null else line.substring(0, eq).trim() to line.substring(eq + 1).trim()
        }.toMap()
        if (values["layer"] != "1") return null
        return Status(
            active = values["active"] == "1",
            npu = values["npu"] == "1",
            backendTag = values["backend_tag"].orEmpty().ifEmpty { values["backend"].orEmpty() },
            render = values["render"].orEmpty(),
            output = values["output"].orEmpty(),
            gpuMs = values["gpu_us"]?.toLongOrNull()?.takeIf { it > 0 }?.let { it / 1000f },
            npuMs = values["htp_us"]?.toLongOrNull()?.takeIf { it > 0 }?.let { it / 1000f },
            reason = values["reason"].orEmpty(),
            timestampMs = values["ts_ms"]?.toLongOrNull() ?: 0L,
            enabled = values["enabled"] != "0",
        )
    }

    /**
     * What droiddeck-game-env found at the last launch (UPSCALE_RUN/game): [appId], the upscaler DLLs in the game folder
     * ([files], lower case), whether that launch runs with the upscaler ([on]) and whether Intel's XeSS runtime is in the
     * system32 of the prefix it started from ([xess]).
     */
    data class LaunchScan(val appId: String, val files: List<String>, val on: Boolean, val timestampMs: Long, val xess: Boolean = false)

    fun parseLaunchScan(text: String, timestampMs: Long = 0L): LaunchScan? {
        val values = text.lineSequence().mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) null else line.substring(0, eq).trim() to line.substring(eq + 1).trim()
        }.toMap()
        val app = values["app"].orEmpty().ifEmpty { return null }
        return LaunchScan(app, values["files"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
            values["upscaler"] == "1", timestampMs, values["xess"] == "1")
    }
}
