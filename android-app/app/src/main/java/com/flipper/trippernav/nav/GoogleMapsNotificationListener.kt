package com.flipper.trippernav.nav

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.flipper.trippernav.TripperApp

/**
 * Captures live turn-by-turn navigation notifications from the official Google Maps app
 * (com.google.android.apps.maps) and streams them to the Flipper Zero over BLE.
 */
class GoogleMapsNotificationListener : NotificationListenerService() {

    companion object {
        private const val GMAPS_PKG = "com.google.android.apps.maps"
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != GMAPS_PKG) return
        val extras = sbn.notification?.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        if (title.isEmpty() && text.isEmpty()) return

        // Google Maps notification typically has:
        // title = "240 m" or "1.2 km", text = "Turn right onto MG Road", subText = "12 min (4.5 km)"
        val dist = extractDistance(title).ifEmpty { extractDistance(text) }.ifEmpty { "--" }
        val eta = extractEta(subText).ifEmpty { extractEta(text) }.ifEmpty { "--" }
        val instr = (if (text.isNotEmpty()) text else title)
            .replace("|", " ")
            .replace("\n", " ")
            .trim()
        val turn = inferTurnCode(instr)

        val app = application as? TripperApp ?: return
        if (!app.bleManager.isConnected()) {
            app.bleManager.tryAutoConnect()
        }
        app.hudState.value = app.hudState.value.copy(
            isNavigating = true,
            turn = turn,
            distText = dist,
            etaText = eta,
            instruction = instr,
            streetTitle = title.ifEmpty { instr }
        )
        val speed = app.hudState.value.speedKmh
        val packet = "N|${turn.wire}|$dist|$eta|$speed|$instr|||\n"
        app.bleManager.sendLine(packet)
    }

    private fun extractDistance(src: String): String {
        val m = Regex("""(\d+(?:\.\d+)?\s*(?:km|m|mi|ft))""", RegexOption.IGNORE_CASE).find(src)
        return m?.groupValues?.get(1)?.replace(" ", "") ?: ""
    }

    private fun extractEta(src: String): String {
        val hrMin = Regex("""(\d+)\s*h\w*\s*(\d+)\s*m""", RegexOption.IGNORE_CASE).find(src)
        if (hrMin != null) {
            return "${hrMin.groupValues[1]}h${hrMin.groupValues[2].padStart(2, '0')}m"
        }
        val min = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(src)
        if (min != null) {
            return "${min.groupValues[1]}m"
        }
        return ""
    }

    private fun inferTurnCode(instr: String): TurnCode {
        val s = instr.lowercase()
        return when {
            "arrive" in s || "destination" in s -> TurnCode.ARRIVE
            "roundabout" in s || "rotary" in s || "traffic circle" in s -> TurnCode.ROUNDABOUT
            "u-turn" in s || "uturn" in s -> TurnCode.UTURN
            "slight left" in s || "keep left" in s -> TurnCode.SLIGHT_LEFT
            "slight right" in s || "keep right" in s -> TurnCode.SLIGHT_RIGHT
            "left" in s -> TurnCode.LEFT
            "right" in s -> TurnCode.RIGHT
            else -> TurnCode.STRAIGHT
        }
    }
}
