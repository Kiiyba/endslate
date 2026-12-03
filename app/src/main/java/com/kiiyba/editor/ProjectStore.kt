package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saves the current edit as a small JSON file in the app's private storage.
 *
 * Only the *edit* is saved: which clips, where they sit, trims, text. The video files
 * themselves stay where they are in your gallery; we just keep a reference to them.
 * That's why saving is instant, and why deleting a clip from your gallery would leave a gap.
 */
object ProjectStore {
    private const val VERSION = 1

    private fun file(context: Context) = File(context.filesDir, "project.json")

    fun save(context: Context, p: Project) {
        val f = file(context)
        val tmp = File(f.parentFile, "project.json.tmp")
        tmp.writeText(toJson(p).toString())
        tmp.renameTo(f) // swap in one step, so a crash mid-write can't corrupt the save
    }

    fun load(context: Context): Project? {
        val f = file(context)
        if (!f.exists()) return null
        return runCatching { fromJson(JSONObject(f.readText())) }.getOrNull()
    }

    fun toJson(p: Project): JSONObject = JSONObject().apply {
        put("version", VERSION)
        put("canvasW", p.canvasW); put("canvasH", p.canvasH); put("hasCanvas", p.hasCanvas)
        put("nextId", p.nextId); put("clipCount", p.clipCount); put("textCount", p.textCount)
        put("layers", JSONArray().apply {
            p.layers.forEach { l ->
                put(JSONObject().apply {
                    put("id", l.id); put("kind", l.kind.name); put("name", l.name)
                    put("start", l.startMs); put("duration", l.durationMs); put("visible", l.visible)
                    l.uri?.let { put("uri", it.toString()) }
                    put("sourceIn", l.sourceInMs); put("sourceDuration", l.sourceDurationMs)
                    put("text", l.text)
                    put("x", l.x.toDouble()); put("y", l.y.toDouble()); put("size", l.size.toDouble())
                })
            }
        })
    }

    fun fromJson(o: JSONObject): Project {
        val arr = o.getJSONArray("layers")
        val layers = (0 until arr.length()).map { i ->
            val l = arr.getJSONObject(i)
            Layer(
                id = l.getLong("id"),
                kind = LayerKind.valueOf(l.getString("kind")),
                name = l.getString("name"),
                startMs = l.getLong("start"),
                durationMs = l.getLong("duration"),
                visible = l.optBoolean("visible", true),
                uri = l.optString("uri", "").takeIf { it.isNotEmpty() }?.let(Uri::parse),
                sourceInMs = l.optLong("sourceIn", 0),
                sourceDurationMs = l.optLong("sourceDuration", 0),
                text = l.optString("text", ""),
                x = l.optDouble("x", 0.5).toFloat(),
                y = l.optDouble("y", 0.5).toFloat(),
                size = l.optDouble("size", 0.08).toFloat(),
            )
        }
        return Project(
            layers = layers,
            canvasW = o.optInt("canvasW", 1080),
            canvasH = o.optInt("canvasH", 1920),
            hasCanvas = o.optBoolean("hasCanvas", layers.isNotEmpty()),
            nextId = o.optLong("nextId", (layers.maxOfOrNull { it.id } ?: 0) + 1),
            clipCount = o.optInt("clipCount", 0),
            textCount = o.optInt("textCount", 0),
        )
    }
}
