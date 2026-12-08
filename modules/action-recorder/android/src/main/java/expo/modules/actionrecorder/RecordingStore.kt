package expo.modules.actionrecorder

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal const val MAX_STEPS = 500
internal const val MAX_RUNS = 100
internal const val MAX_PROFILES = 200
internal const val MAX_SESSION_MS = 30 * 60 * 1000L

internal data class Step(
    val action: String, val id: String?, val widget: String?, val before: String,
    val after: String, val delay: Long,
) {
    fun json() = JSONObject().put("action", action).put("id", id ?: JSONObject.NULL)
        .put("widget", widget ?: JSONObject.NULL).put("before", before).put("after", after).put("delayMs", delay)

    companion object {
        fun read(json: JSONObject) = Step(json.getString("action"), json.takeUnless { it.isNull("id") }?.getString("id"),
            json.takeUnless { it.isNull("widget") }?.getString("widget"), json.getString("before"),
            json.getString("after"), json.getLong("delayMs"))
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
    private val file = AtomicFile(File(context.filesDir, "action-recorder.json"))

    private fun read(): JSONObject {
        return try {
            JSONObject(String(file.readFully(), Charsets.UTF_8))
        } catch (error: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw error
            JSONObject().put("profiles", JSONObject()).put("recordings", JSONArray())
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

    fun profiles(target: String): Set<String> = read().getJSONObject("profiles").optJSONArray(target)?.let {
        List(it.length()) { index -> it.getString(index) }.toSet()
    } ?: emptySet()

    fun approve(target: String, screen: String) = edit { state ->
        val all = state.getJSONObject("profiles")
        val profiles = all.optJSONArray(target) ?: JSONArray().also { all.put(target, it) }
        if ((0 until profiles.length()).any { profiles.getString(it) == screen }) return@edit
        val count = all.keys().asSequence().sumOf { all.getJSONArray(it).length() }
        require(count < MAX_PROFILES) { "Screen limit reached. Forget an app’s approvals to free space." }
        profiles.put(screen)
    }

    fun forget(target: String) = edit { it.getJSONObject("profiles").remove(target) }

    fun recordings(): List<Recording> {
        val entries = read().getJSONArray("recordings")
        return List(entries.length()) { Recording.read(entries.getJSONObject(it)) }.asReversed()
    }

    fun save(target: String, steps: List<Step>) = edit { state ->
        val recordings = state.getJSONArray("recordings")
        check(recordings.length() < MAX_RUNS) { "Recording limit reached. Delete a saved recording and retry." }
        val created = System.currentTimeMillis()
        val name = "Test " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(created))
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
