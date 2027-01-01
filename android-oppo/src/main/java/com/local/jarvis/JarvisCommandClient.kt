package com.local.jarvis

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends a recognised command to server/jarvis_hub.py POST /command.
 * Field names match the Python service exactly.
 */
object JarvisCommandClient {
    const val DEFAULT_ENDPOINT = "http://127.0.0.1:8765/command"

    @Volatile
    var endpoint: String = DEFAULT_ENDPOINT

    data class HubResponse(
        val ok: Boolean,
        val needsConfirm: Boolean,
        val silent: Boolean,
        val hapticMs: Int,
        val reply: String,
        val actions: List<String>,
    )

    fun send(
        text: String,
        source: String = "phone",
        trigger: String = "phone",
        targetButton: String = "",
        timeoutMs: Int = 3000,
    ): HubResponse? = runCatching {
        val body = JSONObject()
            .put("text", text)
            .put("source", source)
            .put("trigger", trigger)
            .put("target_button", targetButton)
            .toString()
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode !in 200..299) return@runCatching null
            val raw = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(raw)
            val actions = json.optJSONArray("actions")?.let { array ->
                (0 until array.length()).map { index -> array.getJSONObject(index).toString() }
            }.orEmpty()
            HubResponse(
                ok = json.optBoolean("ok"),
                needsConfirm = json.optBoolean("needs_confirm"),
                silent = json.optBoolean("silent"),
                hapticMs = json.optInt("haptic_ms"),
                reply = json.optString("reply"),
                actions = actions,
            )
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}
