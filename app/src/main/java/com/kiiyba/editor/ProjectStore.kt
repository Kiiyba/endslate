package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What the projects page needs to show a card, without opening the whole edit. */
data class ProjectMeta(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    val durationMs: Long,
    val layerCount: Int,
    val thumbUri: Uri?,     // clip to take the thumbnail frame from
    val thumbAtMs: Long,    // and where in that clip
)

/**
 * Each project is one small JSON file in the app's private storage: projects/<id>.json.
 *
 * Only the *edit* is saved: which clips, where they sit, trims, text. The video files
 * stay in your gallery; we just keep a reference to them. That's why saving is instant,
 * and why deleting a clip from your gallery would leave a gap.
 */
object ProjectStore {
    private const val VERSION = 2 // 2: audio layers + media pool

    private fun dir(context: Context) = File(context.filesDir, "projects").apply { mkdirs() }
    private fun file(context: Context, id: String) = File(dir(context), "$id.json")

    // ---------- the project list ----------

    fun list(context: Context): List<ProjectMeta> {
        migrateLegacy(context)
        return dir(context).listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { f -> runCatching { metaOf(f.nameWithoutExtension, JSONObject(f.readText())) }.getOrNull() }
            .sortedByDescending { it.updatedAt }
    }

    fun create(context: Context, name: String? = null, project: Project = Project()): String {
        val id = newId()
        val now = System.currentTimeMillis()
        write(context, id, name ?: nextName(context), now, now, project)
        return id
    }

    /** Returns the project's name and contents, or null if it can't be read. */
    fun load(context: Context, id: String): Pair<String, Project>? = runCatching {
        val o = JSONObject(file(context, id).readText())
        o.getString("name") to fromJson(o.getJSONObject("project"))
    }.getOrNull()

    fun save(context: Context, id: String, project: Project) {
        val old = runCatching { JSONObject(file(context, id).readText()) }.getOrNull()
        val now = System.currentTimeMillis()
        write(context, id, old?.optString("name") ?: nextName(context), old?.optLong("createdAt", now) ?: now, now, project)
    }

    fun rename(context: Context, id: String, name: String) {
        val f = file(context, id)
        val o = JSONObject(f.readText())
        o.put("name", name.trim().ifEmpty { "Untitled" })
        writeAtomic(f, o)
    }

    fun duplicate(context: Context, id: String): String? {
        val (name, project) = load(context, id) ?: return null
        return create(context, "$name copy", project)
    }

    /** Deletes the project and returns its raw contents, so the delete can be undone. */
    fun delete(context: Context, id: String): String? {
        val f = file(context, id)
        val raw = runCatching { f.readText() }.getOrNull()
        f.delete()
        return raw
    }

    fun restore(context: Context, id: String, raw: String) {
        file(context, id).writeText(raw)
    }

    // ---------- internals ----------

    private fun write(context: Context, id: String, name: String, created: Long, updated: Long, p: Project) {
        val o = JSONObject().apply {
            put("version", VERSION)
            put("name", name)
            put("createdAt", created)
            put("updatedAt", updated)
            put("project", toJson(p))
        }
        writeAtomic(file(context, id), o)
    }

    private fun writeAtomic(f: File, o: JSONObject) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f) // swap in one step, so a crash mid-write can't corrupt the save
    }

    private fun newId() = System.currentTimeMillis().toString(36) + (1000..9999).random().toString(36)

    private fun nextName(context: Context): String {
        val taken = dir(context).listFiles().orEmpty()
            .mapNotNull { runCatching { JSONObject(it.readText()).optString("name") }.getOrNull() }.toSet()
        var n = 1
        while ("Project $n" in taken) n++
        return "Project $n"
    }

    private fun metaOf(id: String, o: JSONObject): ProjectMeta {
        val p = fromJson(o.getJSONObject("project"))
        // thumbnail: the clip that's on screen first
        val first = p.layers.filter { it.kind == LayerKind.VIDEO && it.visible && it.uri != null }.minByOrNull { it.startMs }
        return ProjectMeta(
            id = id,
            name = o.optString("name", "Untitled"),
            createdAt = o.optLong("createdAt"),
            updatedAt = o.optLong("updatedAt"),
            durationMs = p.layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L,
            layerCount = p.layers.size,
            thumbUri = first?.uri,
            thumbAtMs = (first?.sourceInMs ?: 0L) + 300,
        )
    }

    /** Builds before 0.4 kept a single project.json. Move it into the list as Project 1. */
    private fun migrateLegacy(context: Context) {
        val legacy = File(context.filesDir, "project.json")
        if (!legacy.exists()) return
        runCatching {
            val p = fromJson(JSONObject(legacy.readText()))
            if (p.layers.isNotEmpty()) create(context, null, p)
        }
        legacy.delete()
    }

    fun toJson(p: Project): JSONObject = JSONObject().apply {
        put("canvasW", p.canvasW); put("canvasH", p.canvasH); put("hasCanvas", p.hasCanvas)
        put("nextId", p.nextId); put("clipCount", p.clipCount); put("textCount", p.textCount)
        put("fps", p.fps.toDouble())
        put("media", JSONArray().apply {
            p.media.forEach { m ->
                put(JSONObject().apply {
                    put("id", m.id); put("uri", m.uri.toString()); put("kind", m.kind.name); put("name", m.name)
                    put("duration", m.durationMs); put("w", m.width); put("h", m.height); put("fps", m.fps.toDouble())
                    put("hasAudio", m.hasAudio); put("in", m.inMs); put("out", m.outMs)
                })
            }
        })
        put("markers", JSONArray(p.markers))
        put("lanes", JSONArray().apply {
            p.lanes.forEach { ln ->
                put(JSONObject().apply {
                    put("id", ln.id); put("audio", ln.audio); put("visible", ln.visible); put("audioOpen", ln.audioOpen)
                })
            }
        })
        put("layers", JSONArray().apply {
            p.layers.forEach { l ->
                put(JSONObject().apply {
                    put("id", l.id); put("kind", l.kind.name); put("name", l.name)
                    put("start", l.startMs); put("duration", l.durationMs); put("visible", l.visible)
                    l.uri?.let { put("uri", it.toString()) }
                    put("sourceIn", l.sourceInMs); put("sourceDuration", l.sourceDurationMs)
                    put("text", l.text)
                    l.parentId?.let { put("parent", it) }
                    if (l.audioOpen) put("audioOpen", true)
                    if (l.blend != Blend.NORMAL) put("blend", l.blend.name)
                    if (l.lane != 0L) put("lane", l.lane)
                    if (!l.linked) put("linked", false)
                    if (l.group != 0L) put("group", l.group)
                    if (l.markers.isNotEmpty()) put("markers", JSONArray(l.markers))
                    put("tracks", JSONObject().apply {
                        l.tracks.forEach { (prop, tr) ->
                            put(prop.key, JSONObject().apply {
                                put("base", tr.base.toDouble())
                                put("keys", JSONArray().apply {
                                    tr.keys.forEach { k -> put(JSONArray().put(k.t).put(k.v.toDouble()).put(k.ease.name)) }
                                })
                            })
                        }
                    })
                })
            }
        })
    }

    private fun readTracks(l: JSONObject): Map<Prop, Track> {
        val out = mutableMapOf<Prop, Track>()
        l.optJSONObject("tracks")?.let { t ->
            Prop.entries.forEach { prop ->
                val o = t.optJSONObject(prop.key) ?: return@forEach
                val keys = o.optJSONArray("keys") ?: JSONArray()
                out[prop] = Track(
                    base = o.optDouble("base", prop.default.toDouble()).toFloat(),
                    keys = (0 until keys.length()).map { i ->
                        val k = keys.getJSONArray(i)
                        Keyframe(k.getLong(0), k.getDouble(1).toFloat(), runCatching { Ease.valueOf(k.getString(2)) }.getOrDefault(Ease.SMOOTH))
                    },
                )
            }
        }
        // Projects saved before keyframes had plain x / y / size fields.
        if (!l.has("tracks")) {
            if (l.has("x")) out[Prop.X] = Track(l.getDouble("x").toFloat())
            if (l.has("y")) out[Prop.Y] = Track(l.getDouble("y").toFloat())
            if (l.has("size")) out[Prop.TEXT_SIZE] = Track(l.getDouble("size").toFloat())
        }
        return out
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
                tracks = readTracks(l),
                parentId = if (l.has("parent")) l.getLong("parent") else null,
                audioOpen = l.optBoolean("audioOpen", false),
                blend = runCatching { Blend.valueOf(l.optString("blend", "NORMAL")) }.getOrDefault(Blend.NORMAL),
                lane = l.optLong("lane", 0L),
                linked = l.optBoolean("linked", true),
                group = l.optLong("group", 0L),
                markers = l.optJSONArray("markers")?.let { a -> (0 until a.length()).map { a.getLong(it) } } ?: emptyList(),
            )
        }
        var nextId = o.optLong("nextId", (layers.maxOfOrNull { it.id } ?: 0) + 1)
        var allLayers = layers
        val media: List<MediaRef>
        val mediaArr = o.optJSONArray("media")
        if (mediaArr != null) {
            media = (0 until mediaArr.length()).map { i ->
                val m = mediaArr.getJSONObject(i)
                MediaRef(
                    id = m.getLong("id"), uri = Uri.parse(m.getString("uri")),
                    kind = MediaKind.valueOf(m.getString("kind")), name = m.optString("name"),
                    durationMs = m.getLong("duration"), width = m.optInt("w"), height = m.optInt("h"),
                    fps = m.optDouble("fps", 30.0).toFloat(), hasAudio = m.optBoolean("hasAudio", true),
                    inMs = m.optLong("in", 0), outMs = m.optLong("out", m.getLong("duration")),
                )
            }
        } else {
            // Before audio layers: clips played their own sound. Give each clip its attached
            // audio layer, and fill the media pool from the clips used.
            val extra = layers.filter { it.kind == LayerKind.VIDEO && it.uri != null }.map { v ->
                v.copy(id = nextId++, kind = LayerKind.AUDIO, name = v.name + " audio", parentId = v.id, tracks = emptyMap())
            }
            allLayers = layers + extra
            media = layers.filter { it.kind == LayerKind.VIDEO && it.uri != null }.distinctBy { it.uri }.map { v ->
                MediaRef(id = nextId++, uri = v.uri!!, kind = MediaKind.VIDEO, name = v.name, durationMs = v.sourceDurationMs)
            }
        }
        // Before tracks (1.2), every layer was its own row: no "lanes" here, and the editor
        // gives each layer a track of its own when it loads, keeping the old look.
        val lanesArr = o.optJSONArray("lanes")
        val lanes = if (lanesArr == null) emptyList() else (0 until lanesArr.length()).map { i ->
            val ln = lanesArr.getJSONObject(i)
            Lane(ln.getLong("id"), ln.optBoolean("audio"), ln.optBoolean("visible", true), ln.optBoolean("audioOpen", false))
        }
        return Project(
            layers = allLayers,
            lanes = lanes,
            markers = o.optJSONArray("markers")?.let { a -> (0 until a.length()).map { a.getLong(it) } } ?: emptyList(),
            canvasW = o.optInt("canvasW", 1080),
            canvasH = o.optInt("canvasH", 1920),
            hasCanvas = o.optBoolean("hasCanvas", layers.isNotEmpty()),
            nextId = nextId,
            clipCount = o.optInt("clipCount", 0),
            textCount = o.optInt("textCount", 0),
            fps = o.optDouble("fps", 30.0).toFloat(),
            media = media,
        )
    }
}
