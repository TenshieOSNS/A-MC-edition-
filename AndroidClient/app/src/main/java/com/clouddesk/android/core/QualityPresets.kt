package com.clouddesk.android.core

/** Quality presets (PROTOCOL.md section 5.1). These are REQUESTS: the host clamps to what it can encode and reports the real values. */
enum class QualityPreset(val wire: String, val label: String) {
    LOW("low", "Low"),
    BALANCED("balanced", "Balanced"),
    HIGH("high", "High"),
    ULTRA("ultra", "Ultra"),
    CUSTOM("custom", "Custom");

    companion object {
        fun fromWire(s: String?): QualityPreset? = entries.firstOrNull { it.wire == s }
    }
}

/** Starting-point parameters of a preset. `null` width/height = the host's native resolution. */
data class PresetSpec(val maxWidth: Int?, val maxHeight: Int?, val fps: Int, val kbps: Int)

/** What the viewer asks for. For non-custom presets only [preset] and [adaptive] go on the wire. */
data class QualityChoice(
    val preset: QualityPreset,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Int? = null,
    val kbps: Int? = null,
    val adaptive: Boolean = true,
)

object QualityPresets {
    // Viewer-side sanity bounds for the custom preset (the host clamps again to its encoder's real limits).
    const val MIN_WIDTH = 320
    const val MIN_HEIGHT = 180
    const val MAX_WIDTH = 7680
    const val MAX_HEIGHT = 4320
    const val MIN_FPS = 1
    const val MAX_FPS = 120
    const val MIN_KBPS = 250
    const val MAX_KBPS = 50_000

    fun spec(p: QualityPreset): PresetSpec = when (p) {
        QualityPreset.LOW -> PresetSpec(1280, 720, 15, 1_000)
        QualityPreset.BALANCED -> PresetSpec(1920, 1080, 30, 4_000)
        QualityPreset.HIGH -> PresetSpec(1920, 1080, 60, 8_000)
        QualityPreset.ULTRA -> PresetSpec(null, null, 60, 20_000)
        QualityPreset.CUSTOM -> PresetSpec(null, null, 30, 4_000)
    }

    /** Clamps a custom request into the sanity bounds; missing values fall back to the host defaults of the custom preset. */
    fun clampCustom(width: Int?, height: Int?, fps: Int?, kbps: Int?, adaptive: Boolean = true): QualityChoice =
        QualityChoice(
            preset = QualityPreset.CUSTOM,
            width = width?.coerceIn(MIN_WIDTH, MAX_WIDTH),
            height = height?.coerceIn(MIN_HEIGHT, MAX_HEIGHT),
            fps = (fps ?: 30).coerceIn(MIN_FPS, MAX_FPS),
            kbps = (kbps ?: 4_000).coerceIn(MIN_KBPS, MAX_KBPS),
            adaptive = adaptive,
        )

    /** Normalises a choice: non-custom presets carry no numbers; a custom one is clamped. */
    fun normalize(choice: QualityChoice): QualityChoice =
        if (choice.preset == QualityPreset.CUSTOM) clampCustom(choice.width, choice.height, choice.fps, choice.kbps, choice.adaptive)
        else QualityChoice(choice.preset, adaptive = choice.adaptive)

    /** Honest one-line description: these are targets, not promises. */
    fun describe(p: QualityPreset): String {
        val s = spec(p)
        val res = if (s.maxWidth == null) "native resolution" else "up to ${s.maxHeight}p"
        return when (p) {
            QualityPreset.CUSTOM -> "You choose resolution, frame rate and bitrate"
            else -> "Requests $res, ${s.fps} fps, ${s.kbps / 1000.0} Mbit/s (the PC lowers these if it cannot keep up)"
        }
    }
}

/** Independent pickers: resolution, FPS and bitrate are chosen separately and sent as preset=custom. */
enum class ResolutionChoice(val label: String, val width: Int?, val height: Int?) {
    P720("720p", 1280, 720), P1080("1080p", 1920, 1080), P1440("1440p", 2560, 1440),
    P2160("4K", 3840, 2160), NATIVE("Native", null, null)
}
enum class FpsChoice(val fps: Int) { FPS15(15), FPS30(30), FPS60(60), FPS120(120) }
/** null kbps = auto (computed from resolution x fps). */
enum class BitrateChoice(val label: String, val kbps: Int?) {
    AUTO("Auto", null), MBPS2("2 Mbit/s", 2_000), MBPS4("4 Mbit/s", 4_000),
    MBPS8("8 Mbit/s", 8_000), MBPS16("16 Mbit/s", 16_000), MBPS32("32 Mbit/s", 32_000)
}
object QualityPickers {
    /** Rough H.264 screen-content estimate: ~0.06 bits/pixel/frame, clamped to sanity bounds. */
    fun autoKbps(width: Int, height: Int, fps: Int): Int =
        (width.toLong() * height * fps * 6 / 100 / 1000).toInt()
            .coerceIn(QualityPresets.MIN_KBPS, QualityPresets.MAX_KBPS)
    fun choice(res: ResolutionChoice, fps: FpsChoice, bitrate: BitrateChoice, adaptive: Boolean = true): QualityChoice =
        QualityPresets.clampCustom(res.width, res.height, fps.fps,
            bitrate.kbps ?: autoKbps(res.width ?: 1920, res.height ?: 1080, fps.fps), adaptive)
}
