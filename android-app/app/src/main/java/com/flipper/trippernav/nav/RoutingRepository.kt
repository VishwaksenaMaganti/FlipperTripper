package com.flipper.trippernav.nav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class RoutingRepository {

    suspend fun searchPlaces(query: String): List<PlaceResult> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search?q=$encoded&format=json&limit=6"
        val body = httpGet(url)
        val arr = JSONArray(body)
        val results = mutableListOf<PlaceResult>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val display = obj.optString("display_name", "Unknown")
            val parts = display.split(",").map { it.trim() }
            val title = parts.firstOrNull() ?: display
            val subtitle = parts.drop(1).take(3).joinToString(", ")
            val lat = obj.getString("lat").toDouble()
            val lon = obj.getString("lon").toDouble()
            results.add(PlaceResult(title, subtitle, LatLon(lat, lon)))
        }
        results
    }

    suspend fun fetchRoute(origin: LatLon, dest: LatLon, destName: String): NavRoute =
        withContext(Dispatchers.IO) {
            val url =
                "https://router.project-osrm.org/route/v1/driving/" +
                    "${origin.lon},${origin.lat};${dest.lon},${dest.lat}" +
                    "?overview=full&geometries=geojson&steps=true"
            val root = JSONObject(httpGet(url))
            if (root.optString("code") != "Ok") {
                throw IllegalStateException("OSRM route failed: ${root.optString("message", "Unknown error")}")
            }
            val routeObj = root.getJSONArray("routes").getJSONObject(0)
            val totalDist = routeObj.getDouble("distance")
            val totalDur = routeObj.getDouble("duration")

            val coordsArr = routeObj.getJSONObject("geometry").getJSONArray("coordinates")
            val geometry = ArrayList<LatLon>(coordsArr.length())
            for (i in 0 until coordsArr.length()) {
                val c = coordsArr.getJSONArray(i)
                geometry.add(LatLon(c.getDouble(1), c.getDouble(0)))
            }

            val legs = routeObj.getJSONArray("legs")
            val steps = mutableListOf<NavStep>()
            for (l in 0 until legs.length()) {
                val stepsArr = legs.getJSONObject(l).getJSONArray("steps")
                for (s in 0 until stepsArr.length()) {
                    val stepObj = stepsArr.getJSONObject(s)
                    val maneuver = stepObj.getJSONObject("maneuver")
                    val type = maneuver.optString("type", "continue")
                    val modifier = maneuver.optString("modifier", "")
                    val locArr = maneuver.getJSONArray("location")
                    val point = LatLon(locArr.getDouble(1), locArr.getDouble(0))
                    val roadName = stepObj.optString("name", "").trim()
                    val dist = stepObj.optDouble("distance", 0.0)
                    val dur = stepObj.optDouble("duration", 0.0)

                    val turn = mapOsrmTurn(type, modifier)
                    val instr = buildInstruction(turn, roadName, destName)
                    steps.add(NavStep(turn, instr, dist, dur, point))
                }
            }

            NavRoute(destName, steps, geometry, totalDist, totalDur)
        }

    private fun mapOsrmTurn(type: String, modifier: String): TurnCode {
        return when (type) {
            "arrive" -> TurnCode.ARRIVE
            "roundabout", "rotary", "exit roundabout", "exit rotary" -> TurnCode.ROUNDABOUT
            else -> when {
                modifier.contains("uturn") -> TurnCode.UTURN
                modifier.contains("slight left") -> TurnCode.SLIGHT_LEFT
                modifier.contains("slight right") -> TurnCode.SLIGHT_RIGHT
                modifier.contains("left") -> TurnCode.LEFT
                modifier.contains("right") -> TurnCode.RIGHT
                else -> TurnCode.STRAIGHT
            }
        }
    }

    private fun buildInstruction(turn: TurnCode, roadName: String, destName: String): String {
        val cleanRoad = roadName.replace("|", " ").replace("\n", " ").trim()
        val prefix = when (turn) {
            TurnCode.STRAIGHT -> "Go straight"
            TurnCode.LEFT -> "Turn L"
            TurnCode.RIGHT -> "Turn R"
            TurnCode.SLIGHT_LEFT -> "Keep L"
            TurnCode.SLIGHT_RIGHT -> "Keep R"
            TurnCode.UTURN -> "Make U-turn"
            TurnCode.ROUNDABOUT -> "Roundabout"
            TurnCode.ARRIVE -> return "Arrive $destName".take(40)
        }
        return if (cleanRoad.isNotEmpty()) "$prefix on $cleanRoad" else prefix
    }

    private fun httpGet(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 12000
            setRequestProperty("User-Agent", "FlipperTripperNav/1.0 (Android)")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: $text")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
