package expo.modules.actionrecorder

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal const val MAX_RUNS = 100

internal data class TouchPoint(val x: Float, val y: Float)

internal data class RecordedTouch(val points: List<TouchPoint>, val duration: Long) {
    fun json() = JSONObject().put("duration", duration).put("points", JSONArray().apply {
        points.forEach { put(JSONArray().put(it.x.toDouble()).put(it.y.toDouble())) }
    })

    companion object {
        fun read(json: JSONObject): RecordedTouch {
            val points = json.getJSONArray("points")
            return RecordedTouch(List(points.length()) { index ->
                val point = points.getJSONArray(index)
                TouchPoint(point.getDouble(0).toFloat(), point.getDouble(1).toFloat())
            }, json.getLong("duration"))
        }
    }
}

internal data class Step(
    val action: String, val id: String?, val widget: String?, val before: String,
    val after: String, val delay: Long, val x: Int = -1, val y: Int = -1,
    val scrollDirectionKnown: Boolean? = null,
    val touch: RecordedTouch? = null,
    val clickLabel: String? = null,
    val scrollDistance: Long = 0L,
) {
    fun json() = JSONObject()
        .put("action", action).put("id", id ?: JSONObject.NULL)
        .put("widget", widget ?: JSONObject.NULL).put("before", before).put("after", after)
        .put("delayMs", delay).put("x", x).put("y", y)
        .put("scrollDirectionKnown", scrollDirectionKnown ?: JSONObject.NULL)
        .put("touch", touch?.json() ?: JSONObject.NULL)
        .put("clickLabel", clickLabel ?: JSONObject.NULL)
        .put("scrollDistance", scrollDistance)

    companion object {
        fun read(json: JSONObject) = Step(
            json.getString("action"),
            json.takeUnless { it.isNull("id") }?.getString("id"),
            json.takeUnless { it.isNull("widget") }?.getString("widget"),
            json.optString("before", ""), json.optString("after", ""),
            json.getLong("delayMs"), json.optInt("x", -1), json.optInt("y", -1),
            json.takeUnless { it.isNull("scrollDirectionKnown") }?.optBoolean("scrollDirectionKnown"),
            json.optJSONObject("touch")?.let(RecordedTouch::read),
            json.takeUnless { it.isNull("clickLabel") }?.optString("clickLabel"),
            json.optLong("scrollDistance", 0L),
        )
    }
}

internal data class Recording(val id: String, val name: String, val target: String,
                               val created: Long, val steps: List<Step>) {
    fun json() = JSONObject().put("id", id).put("name", name).put("target", target)
        .put("created", created).put("steps", JSONArray(steps.map { it.json() }))

    companion object {
        fun read(json: JSONObject): Recording {
            val steps = json.getJSONArray("steps")
            return Recording(json.getString("id"), json.getString("name"), json.getString("target"),
                json.getLong("created"), List(steps.length()) { Step.read(steps.getJSONObject(it)) })
        }
    }
}

internal class RecordingStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "bing-recorder.json"))
    private val legacyFile = File(context.filesDir, "action-recorder.json")

    private fun read(): JSONObject {
        // Migrate from old file on first read
        if (!file.baseFile.exists() && legacyFile.exists()) {
            try {
                val legacy = JSONObject(legacyFile.readText())
                val recordings = legacy.optJSONArray("recordings") ?: return JSONObject().put("recordings", org.json.JSONArray())
                val migrated = JSONObject().put("recordings", recordings)
                val stream = file.startWrite()
                stream.write(migrated.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(stream)
            } catch (_: Exception) {}
        }
        return try {
            JSONObject(String(file.readFully(), Charsets.UTF_8))
        } catch (_: java.io.FileNotFoundException) {
            JSONObject().put("recordings", org.json.JSONArray())
        }
    }

    private fun edit(update: (JSONObject) -> Unit) {
        val state = read()
        update(state)
        val stream = file.startWrite()
        try {
            stream.write(state.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun recordings(): List<Recording> {
        val entries = read().getJSONArray("recordings")
        return List(entries.length()) { Recording.read(entries.getJSONObject(it)) }.asReversed()
    }

    fun save(target: String, steps: List<Step>) = edit { state ->
        val recordings = state.getJSONArray("recordings")
        check(recordings.length() < MAX_RUNS) { "Recording limit reached. Delete a saved recording and retry." }
        val created = System.currentTimeMillis()
        val name = "Bing " + java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(created))
        recordings.put(Recording(UUID.randomUUID().toString(), name, target, created, steps).json())
    }

    fun rename(id: String, title: String) = edit { state ->
        val name = title.trim()
        require(name.isNotEmpty() && name.length <= 80 && name.none(Char::isISOControl)) { "Enter a name of 1–80 characters." }
        val entries = state.getJSONArray("recordings")
        val index = (0 until entries.length()).firstOrNull { entries.getJSONObject(it).getString("id") == id }
            ?: error("Recording no longer exists.")
        entries.getJSONObject(index).put("name", name)
    }

    fun delete(id: String) = edit { state ->
        val entries = state.getJSONArray("recordings")
        val index = (0 until entries.length()).firstOrNull { entries.getJSONObject(it).getString("id") == id }
            ?: error("Recording no longer exists.")
        entries.remove(index)
    }
}
