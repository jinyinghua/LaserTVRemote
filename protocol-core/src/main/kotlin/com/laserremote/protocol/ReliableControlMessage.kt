package com.laserremote.protocol

/**
 * Reliable TCP / WebSocket Control Envelope between Mobile Client and TV Receiver.
 */
sealed class ReliableControlMessage {
    data class Click(val x: Float, val y: Float, val isLongPress: Boolean = false) : ReliableControlMessage()
    data class Swipe(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long = 220L
    ) : ReliableControlMessage()
    data class ScrollWheel(val deltaX: Float, val deltaY: Float) : ReliableControlMessage()
    data class KeyAction(val keyCodeName: String) : ReliableControlMessage()
    data class TextCommit(val text: String, val submitEnter: Boolean = true) : ReliableControlMessage()
    data class CursorStyleConfig(val colorHex: String, val radiusPx: Int, val trailEnabled: Boolean) : ReliableControlMessage()

    // TV -> Mobile Reverse Feedback Loop Events
    data class HapticHoverPulse(val nodeLabel: String, val magnetX: Float, val magnetY: Float, val intensity: Int = 1) : ReliableControlMessage()
    data class ImeFocusChanged(val focused: Boolean, val hintText: String = "", val existingText: String = "") : ReliableControlMessage()

    fun toWireLine(): String {
        return when (this) {
            is Click -> "{\"type\":\"CLICK\",\"x\":$x,\"y\":$y,\"long\":$isLongPress}"
            is Swipe -> "{\"type\":\"SWIPE\",\"x1\":$startX,\"y1\":$startY,\"x2\":$endX,\"y2\":$endY,\"dur\":$durationMs}"
            is ScrollWheel -> "{\"type\":\"SCROLL\",\"dx\":$deltaX,\"dy\":$deltaY}"
            is KeyAction -> "{\"type\":\"KEY\",\"code\":\"${escape(keyCodeName)}\"}"
            is TextCommit -> "{\"type\":\"TEXT\",\"text\":\"${escape(text)}\",\"submit\":$submitEnter}"
            is CursorStyleConfig -> "{\"type\":\"STYLE\",\"color\":\"${escape(colorHex)}\",\"radius\":$radiusPx,\"trail\":$trailEnabled}"
            is HapticHoverPulse -> "{\"type\":\"HAPTIC_HOVER\",\"label\":\"${escape(nodeLabel)}\",\"mx\":$magnetX,\"my\":$magnetY,\"intensity\":$intensity}"
            is ImeFocusChanged -> "{\"type\":\"IME_FOCUS\",\"focused\":$focused,\"hint\":\"${escape(hintText)}\",\"text\":\"${escape(existingText)}\"}"
        }
    }

    companion object {
        const val DEFAULT_UDP_PORT = 41234
        const val DEFAULT_TCP_PORT = 41235
        const val MDNS_SERVICE_TYPE = "_laserremote._udp."

        private fun escape(s: String): String =
            s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

        fun parseWireLine(line: String): ReliableControlMessage? {
            val clean = line.trim()
            if (!clean.startsWith("{") || !clean.endsWith("}")) return null
            val type = extractString(clean, "type") ?: return null
            return when (type) {
                "CLICK" -> Click(
                    x = extractFloat(clean, "x") ?: 960f,
                    y = extractFloat(clean, "y") ?: 540f,
                    isLongPress = extractBoolean(clean, "long") ?: false
                )
                "SWIPE" -> Swipe(
                    startX = extractFloat(clean, "x1") ?: 960f,
                    startY = extractFloat(clean, "y1") ?: 540f,
                    endX = extractFloat(clean, "x2") ?: 960f,
                    endY = extractFloat(clean, "y2") ?: 240f,
                    durationMs = extractLong(clean, "dur") ?: 220L
                )
                "SCROLL" -> ScrollWheel(
                    deltaX = extractFloat(clean, "dx") ?: 0f,
                    deltaY = extractFloat(clean, "dy") ?: 0f
                )
                "KEY" -> KeyAction(extractString(clean, "code") ?: "BACK")
                "TEXT" -> TextCommit(
                    text = extractString(clean, "text") ?: "",
                    submitEnter = extractBoolean(clean, "submit") ?: true
                )
                "STYLE" -> CursorStyleConfig(
                    colorHex = extractString(clean, "color") ?: "#00F5D4",
                    radiusPx = extractLong(clean, "radius")?.toInt() ?: 14,
                    trailEnabled = extractBoolean(clean, "trail") ?: true
                )
                "HAPTIC_HOVER" -> HapticHoverPulse(
                    nodeLabel = extractString(clean, "label") ?: "",
                    magnetX = extractFloat(clean, "mx") ?: 0f,
                    magnetY = extractFloat(clean, "my") ?: 0f,
                    intensity = extractLong(clean, "intensity")?.toInt() ?: 1
                )
                "IME_FOCUS" -> ImeFocusChanged(
                    focused = extractBoolean(clean, "focused") ?: false,
                    hintText = extractString(clean, "hint") ?: "",
                    existingText = extractString(clean, "text") ?: ""
                )
                else -> null
            }
        }

        private fun extractString(json: String, key: String): String? {
            val regex = Regex("\"$key\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            return regex.find(json)?.groupValues?.get(1)
                ?.replace("\\n", "\n")
                ?.replace("\\\"", "\"")
                ?.replace("\\\\", "\\")
        }

        private fun extractFloat(json: String, key: String): Float? {
            val regex = Regex("\"$key\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)")
            return regex.find(json)?.groupValues?.get(1)?.toFloatOrNull()
        }

        private fun extractLong(json: String, key: String): Long? {
            val regex = Regex("\"$key\"\\s*:\\s*(-?\\d+)")
            return regex.find(json)?.groupValues?.get(1)?.toLongOrNull()
        }

        private fun extractBoolean(json: String, key: String): Boolean? {
            val regex = Regex("\"$key\"\\s*:\\s*(true|false)")
            return regex.find(json)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        }
    }
}
