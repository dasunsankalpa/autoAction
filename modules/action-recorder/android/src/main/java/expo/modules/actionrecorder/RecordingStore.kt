package expo.modules.actionrecorder

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal const val MAX_RUNS = 100
internal const val MAX_MACROS = 3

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
    val macroId: String? = null,
    val waitMs: Long = 0L,
) {
    fun json(): JSONObject {
        if (action == "macro") return JSONObject()
            .put("action", action).put("macroId", requireNotNull(macroId)).put("delayMs", delay)
        if (action == "wait") return JSONObject()
            .put("action", action).put("waitMs", waitMs).put("delayMs", delay)
        return JSONObject()
        .put("action", action).put("id", id ?: JSONObject.NULL)
        .put("widget", widget ?: JSONObject.NULL).put("before", before).put("after", after)
        .put("delayMs", delay).put("x", x).put("y", y)
        .put("scrollDirectionKnown", scrollDirectionKnown ?: JSONObject.NULL)
        .put("touch", touch?.json() ?: JSONObject.NULL)
        .put("clickLabel", clickLabel ?: JSONObject.NULL)
        .put("scrollDistance", scrollDistance)
    }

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
            json.takeUnless { it.isNull("macroId") }?.getString("macroId"),
            json.optLong("waitMs"),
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

internal data class SavedMacro(val id: String, val name: String, val steps: List<Step>) {
    fun json() = JSONObject().put("id", id).put("name", name)
        .put("steps", JSONArray().apply { steps.forEach { put(it.json()) } })

    companion object {
        fun read(json: JSONObject): SavedMacro {
            val steps = json.getJSONArray("steps")
            return SavedMacro(json.getString("id"), json.getString("name"),
                List(steps.length()) { Step.read(steps.getJSONObject(it)) })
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

    fun macros(): List<SavedMacro> {
        val entries = read().optJSONArray("macros") ?: return emptyList()
        return List(entries.length()) { SavedMacro.read(entries.getJSONObject(it)) }
    }

    fun prepareReplay(id: String): Recording {
        val recording = recordings().firstOrNull { it.id == id } ?: error("Recording no longer exists.")
        return resolveReplaySteps(listOf(recording)).single()
    }

    fun prepareReplayQueue(): List<Recording> {
        val saved = recordings()
        check(saved.isNotEmpty()) { "There are no saved recordings." }
        return resolveReplaySteps(saved)
    }

    private fun resolveReplaySteps(saved: List<Recording>): List<Recording> {
        val library by lazy { macros().associateBy(SavedMacro::id) }
        return saved.map { recording ->
            check(recording.steps.isNotEmpty()) { "This recording has no actions." }
            if (recording.steps.none { it.action == "macro" }) return@map recording
            val steps = recording.steps.flatMap { step ->
                if (step.action != "macro") listOf(step)
                else {
                    val macro = library[step.macroId] ?: error("A macro used by this recording is missing.")
                    check(macro.steps.isNotEmpty()) { "Macro ${macro.name} has no steps." }
                    macro.steps.mapIndexed { index, action ->
                        if (index == 0) action.copy(delay = step.delay) else action
                    }
                }
            }
            recording.copy(steps = steps)
        }
    }

    fun validateMacroName(title: String): String = title.trim().also { name ->
        require(name.isNotEmpty() && name.length <= 80 && name.none(Char::isISOControl)) {
            "Enter a macro name of 1 to 80 characters."
        }
    }

    fun saveMacro(title: String, steps: List<Step>, appendToId: String?) = edit { state ->
        val entries = state.optJSONArray("macros") ?: JSONArray().also { state.put("macros", it) }
        if (appendToId == null) {
            check(entries.length() < MAX_MACROS) { "You can save up to $MAX_MACROS macros." }
            val name = validateMacroName(title)
            require((0 until entries.length()).none { entries.getJSONObject(it).getString("name").equals(name, true) }) {
                "A macro with that name already exists."
            }
            entries.put(SavedMacro(UUID.randomUUID().toString(), name, steps).json())
        } else {
            val index = macroIndex(entries, appendToId)
            val existing = SavedMacro.read(entries.getJSONObject(index))
            // The delay before the first appended action includes time spent reopening Bing.
            val appended = steps.mapIndexed { position, step ->
                if (position == 0) step.copy(delay = 0L) else step
            }
            entries.put(index, existing.copy(steps = existing.steps + appended).json())
        }
    }

    fun renameMacro(id: String, title: String) = edit { state ->
        val entries = state.optJSONArray("macros") ?: JSONArray()
        val index = macroIndex(entries, id)
        val name = validateMacroName(title)
        require((0 until entries.length()).none {
            it != index && entries.getJSONObject(it).getString("name").equals(name, true)
        }) { "A macro with that name already exists." }
        entries.getJSONObject(index).put("name", name)
    }

    fun editMacro(id: String, order: List<Map<String, Double>>) = edit { state ->
        val entries = state.optJSONArray("macros") ?: JSONArray()
        val index = macroIndex(entries, id)
        val existing = SavedMacro.read(entries.getJSONObject(index))
        require(order.isNotEmpty()) { "A macro needs at least one step." }
        val steps = order.map { item ->
            val position = item["index"]
            val wait = item["waitMs"]
            when {
                position != null && wait == null && position in 0.0..existing.steps.lastIndex.toDouble() &&
                    position % 1.0 == 0.0 ->
                    existing.steps.getOrNull(position.toInt()) ?: error("The macro steps changed. Reopen the editor.")
                wait != null && position == null && wait in 1.0..Int.MAX_VALUE.toDouble() && wait % 1.0 == 0.0 ->
                    Step("wait", null, null, BING_PACKAGE, BING_PACKAGE, 0L, waitMs = wait.toLong())
                else -> error("Invalid macro step.")
            }
        }
        entries.put(index, existing.copy(steps = steps).json())
    }

    fun deleteMacro(id: String) = edit { state ->
        val entries = state.optJSONArray("macros") ?: JSONArray()
        val index = macroIndex(entries, id)
        val recordings = state.getJSONArray("recordings")
        val reference = (0 until recordings.length()).asSequence()
            .map { Recording.read(recordings.getJSONObject(it)) }
            .firstOrNull { recording -> recording.steps.any { it.macroId == id } }
        check(reference == null) { "This macro is used by ${reference?.name}." }
        entries.remove(index)
    }

    private fun macroIndex(entries: JSONArray, id: String): Int =
        (0 until entries.length()).firstOrNull { entries.getJSONObject(it).getString("id") == id }
            ?: error("Macro no longer exists.")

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
