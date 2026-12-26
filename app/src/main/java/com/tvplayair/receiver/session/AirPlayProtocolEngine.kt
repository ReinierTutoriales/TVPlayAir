package com.tvplayair.receiver.session

import com.tvplayair.receiver.network.SCREEN_MIRRORING_ENABLED
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import java.net.InetAddress
import java.util.Locale

data class AirPlayServerConfig(
    val airPlayPort: Int = 7000,
    val maxWidth: Int = 1280,
    val maxHeight: Int = 720,
    val hevcEnabled: Boolean = false,
    val deviceId: String = "58:55:CA:1A:E2:88",
    val ed25519PrivateKey: ByteArray? = null,
    val maxFps: Int = 30,
    val mirroringEnabled: Boolean = SCREEN_MIRRORING_ENABLED
)

interface AirPlayProtocolListener {
    fun onVideoConfigChanged(
        mimeType: String, width: Int, height: Int, generationId: Int, codecConfig: ByteArray, opensProjection: Boolean
    )
    fun onDirectVideoUrl(url: String, startPosition: Double, playbackId: Long)
    fun onDirectVideoCommand(command: String, value: Double, playbackId: Long)
    fun onClientConnected(clientName: String, dacpId: String, activeRemote: String, address: InetAddress?)
    fun onMirrorStreamEnded(generationId: Int)
    fun onNowPlaying(metadata: RaopNowPlaying?, generationId: Int = 0) = Unit
    fun onAudioStreamStarted(generationId: Int) = Unit
    fun onAudioStreamStopped(generationId: Int = 0) = Unit

    /** The sender switched from video to audio on a session that may have been open all along. */
    fun onAudioTakeover() = Unit
}

/**
 * Stable internal boundary for the AirPlay/RAOP protocol engine inside :session.
 * Allows replacing the underlying C/JVM protocol core without touching UI or presentation.
 */
interface AirPlayProtocolEngine {
    fun start(config: AirPlayServerConfig): Boolean
    fun stop()
    fun updatePlaybackTelemetry(playbackId: Long, telemetry: DirectPlaybackTelemetry)
    fun finishDirectPlayback(playbackId: Long, endedNaturally: Boolean = false)
    fun stopMirroring()
    fun currentGenerationId(): Int
}

data class ParsedDirectPlayRequest(
    val url: String,
    val startPosition: Double,
    val uuid: String? = null
)

object AirPlayHttpRequestParser {
    private val xmlLocationRegex = Regex(
        "<key>\\s*Content-Location\\s*</key>\\s*<string>([^<]+)</string>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val itemUuidRegex = Regex("[A-Za-z0-9-]{1,64}")
    private val xmlStartPosRegex = Regex(
        "<key>\\s*Start-Position\\s*</key>\\s*<(?:real|integer)>([^<]+)</(?:real|integer)>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    fun parsePlayBody(body: ByteArray): ParsedDirectPlayRequest? {
        if (!BinaryPlistParser.isBinaryPlist(body)) {
            return parseTextPlayBody(body.toString(Charsets.UTF_8))
        }

        val root = BinaryPlistParser.parse(body) ?: return null
        val url = findUrlInPlist(root) ?: return null
        // iOS sends absolute seconds here. The legacy key can carry a 0..1 fraction instead.
        val seconds = findNumberInPlist(root, setOf("start-position-seconds"))
        val position = if (seconds != null) {
            // Values up to 1 are read as a fraction downstream; one second is not worth resuming.
            seconds.takeIf { it > 1.0 }
        } else {
            findNumberInPlist(root, setOf("start-position", "startposition", "bookmark-time"))
        }
        return ParsedDirectPlayRequest(url, normalizeStartPosition(position), findItemUuid(root))
    }

    /** The value returns to the sender inside XML, so only plain identifiers are kept. */
    private fun findItemUuid(node: Any?, depth: Int = 0): String? {
        if (depth > 8) return null
        return when (node) {
            is Map<*, *> -> (node["uuid"] as? String)?.takeIf(itemUuidRegex::matches)
                ?: node.values.firstNotNullOfOrNull { findItemUuid(it, depth + 1) }
            is List<*> -> node.firstNotNullOfOrNull { findItemUuid(it, depth + 1) }
            else -> null
        }
    }

    /** A removed playlist item can carry its own URL and must never start playback. */
    fun isPlaylistRemoval(body: ByteArray): Boolean =
        (BinaryPlistParser.parse(body) as? Map<*, *>)?.get("type") == "playlistRemove"

    private fun findUrlInPlist(node: Any?, depth: Int = 0): String? {
        if (depth > 8 || node == null) return null
        when (node) {
            is Map<*, *> -> {
                for (keyName in listOf("Content-Location", "content-location", "URL", "url", "URI", "uri")) {
                    for ((k, v) in node) {
                        if (k is String && k.equals(keyName, ignoreCase = true) && v is String) {
                            val trimmed = v.trim()
                            if (trimmed.isNotEmpty()) {
                                return trimmed
                            }
                        }
                    }
                }
                for ((_, v) in node) {
                    findUrlInPlist(v, depth + 1)?.let { return it }
                }
            }
            is List<*> -> {
                for (item in node) {
                    findUrlInPlist(item, depth + 1)?.let { return it }
                }
            }
            is String -> {
                val trimmed = node.trim()
                if (trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true)
                ) {
                    return trimmed
                }
            }
            is ByteArray -> {
                if (BinaryPlistParser.isBinaryPlist(node)) {
                    findUrlInPlist(BinaryPlistParser.parse(node), depth + 1)?.let { return it }
                } else {
                    val text = runCatching { node.toString(Charsets.UTF_8) }.getOrNull().orEmpty()
                    Regex("https?://[^\\s\"'<>\\u0000]+", RegexOption.IGNORE_CASE)
                        .find(text)?.value?.let { return it }
                }
            }
        }
        return null
    }

    private fun findNumberInPlist(node: Any?, keysLower: Set<String>, depth: Int = 0): Double? {
        if (depth > 8 || node == null) return null
        when (node) {
            is Map<*, *> -> {
                for ((k, v) in node) {
                    if (k is String && k.lowercase(Locale.US) in keysLower && v is Number) {
                        return v.toDouble()
                    }
                }
                for ((_, v) in node) {
                    findNumberInPlist(v, keysLower, depth + 1)?.let { return it }
                }
            }
            is List<*> -> {
                for (item in node) {
                    findNumberInPlist(item, keysLower, depth + 1)?.let { return it }
                }
            }
        }
        return null
    }

    private fun parseTextPlayBody(body: String): ParsedDirectPlayRequest? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("<")) {
            val url = xmlLocationRegex.find(trimmed)?.groupValues?.get(1)?.trim()
                ?.replace("&amp;", "&")
                ?: return null
            val pos = xmlStartPosRegex.find(trimmed)?.groupValues?.get(1)?.trim()?.toDoubleOrNull()
            return if (url.isNotEmpty()) ParsedDirectPlayRequest(url, normalizeStartPosition(pos)) else null
        }

        var url: String? = null
        var startPosition = 0.0
        for (line in trimmed.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim().lowercase(Locale.US)
            val value = line.substring(idx + 1).trim()
            when (key) {
                "content-location" -> if (value.isNotEmpty()) url = value
                "start-position" -> startPosition = normalizeStartPosition(value.toDoubleOrNull())
            }
        }
        return url?.let { ParsedDirectPlayRequest(it, startPosition) }
    }

    private fun normalizeStartPosition(position: Double?): Double =
        position?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

    fun parseQueryDouble(pathWithQuery: String, paramName: String): Double? {
        val qIdx = pathWithQuery.indexOf('?')
        if (qIdx < 0) return null
        val query = pathWithQuery.substring(qIdx + 1)
        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx).trim()
            if (key.equals(paramName, ignoreCase = true)) {
                return pair.substring(eqIdx + 1).trim().toDoubleOrNull()?.takeIf(Double::isFinite)
            }
        }
        return null
    }
}

object AirPlayPlaybackInfoFormatter {
    fun reportedDuration(telemetry: DirectPlaybackTelemetry): Double =
        if (telemetry.livePositionSec != null) 0.0 else telemetry.durationSec.coerceAtLeast(0.0)

    fun reportedPosition(telemetry: DirectPlaybackTelemetry): Double {
        val end = reportedDuration(telemetry).takeIf { it > 0.0 } ?: Double.MAX_VALUE
        return (telemetry.livePositionSec ?: telemetry.positionSec).coerceIn(0.0, end)
    }

    fun positionInWindow(telemetry: DirectPlaybackTelemetry, senderPosition: Double): Double {
        val live = telemetry.livePositionSec ?: return senderPosition
        return (telemetry.positionSec + senderPosition - live).coerceAtLeast(0.0)
    }

    fun formatPlist(telemetry: DirectPlaybackTelemetry): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" ")
        append("\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n")
        append("<plist version=\"1.0\">\n<dict>\n")
        append(itemEntries(telemetry))
        append("</dict>\n</plist>\n")
    }

    /** Until the next item starts, the sender must still see this one, at its end. */
    fun ended(telemetry: DirectPlaybackTelemetry) = telemetry.copy(
        positionSec = telemetry.durationSec, rate = 1f, isPlaying = false, isBuffering = false,
        isReady = true, playWhenReady = false
    )

    /** The state of the current item, shared by /playback-info and the events of a playlist. */
    fun itemEntries(telemetry: DirectPlaybackTelemetry): String {
        val duration = reportedDuration(telemetry)
        val position = reportedPosition(telemetry)
        val rate = telemetry.rate.coerceAtLeast(0f)
        val readyToPlay = telemetry.isReady
        val bufferEmpty = telemetry.isBuffering
        val likelyToKeepUp = readyToPlay && !bufferEmpty

        val durationStr = String.format(Locale.US, "%.3f", duration)
        val positionStr = String.format(Locale.US, "%.3f", position)
        val rateStr = String.format(Locale.US, "%.3f", rate)

        return buildString {
            append("  <key>duration</key><real>").append(durationStr).append("</real>\n")
            append("  <key>position</key><real>").append(positionStr).append("</real>\n")
            append("  <key>rate</key><real>").append(rateStr).append("</real>\n")
            append("  <key>readyToPlay</key>").append(if (readyToPlay) "<true/>" else "<false/>").append("\n")
            append("  <key>playbackBufferEmpty</key>").append(if (bufferEmpty) "<true/>" else "<false/>").append("\n")
            append("  <key>playbackBufferFull</key><false/>\n")
            append("  <key>playbackLikelyToKeepUp</key>").append(if (likelyToKeepUp) "<true/>" else "<false/>").append("\n")
            if (telemetry.livePositionSec == null) {
                append("  <key>loadedTimeRanges</key><array><dict>")
                append("<key>duration</key><real>").append(durationStr).append("</real>")
                append("<key>start</key><real>0.000</real>")
                append("</dict></array>\n")
                append("  <key>seekableTimeRanges</key><array><dict>")
                append("<key>duration</key><real>").append(durationStr).append("</real>")
                append("<key>start</key><real>0.000</real>")
                append("</dict></array>\n")
            }
        }
    }
}
