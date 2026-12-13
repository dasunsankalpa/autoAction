package expo.modules.actionrecorder

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

private const val RECORDER_SETTINGS = "recorder_settings"
private const val ACCOUNT_COUNT_KEY = "account_count"
private const val DEFAULT_ACCOUNT_COUNT = 6

class ActionRecorderModule : Module() {
    private val context get() = checkNotNull(appContext.reactContext)
    private val storage get() = RecordingStore(context)
    private val settings get() = context.getSharedPreferences(RECORDER_SETTINGS, Context.MODE_PRIVATE)

    override fun definition() = ModuleDefinition {
        Name("ActionRecorder")
        Constant("maxMacros") { MAX_MACROS }

        AsyncFunction("getAccountCount") {
            settings.getInt(ACCOUNT_COUNT_KEY, DEFAULT_ACCOUNT_COUNT)
        }

        AsyncFunction("setAccountCount") { count: Double ->
            require(count in 1.0..Int.MAX_VALUE.toDouble() && count % 1.0 == 0.0) {
                "Enter a positive whole number for Account Count."
            }
            val saved = settings.edit().putInt(ACCOUNT_COUNT_KEY, count.toInt()).commit()
            check(saved) { "Account Count could not be saved. Try again." }
        }

        AsyncFunction("state") {
            RecorderService.current?.state() ?: mapOf(
                "connected" to false, "mode" to "idle", "count" to 0,
                "message" to if (Build.VERSION.SDK_INT < 31) "This recorder requires Android 12 or later."
                    else "Enable Bing Recorder in Android Accessibility settings.",
            )
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("openSettings") {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("startRecording") {
            service().startRecording()
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("stop") { service().stop() }.runOnQueue(Queues.MAIN)
        AsyncFunction("pause") { service().pauseToggle() }.runOnQueue(Queues.MAIN)
        AsyncFunction("cancel") { service().cancel() }.runOnQueue(Queues.MAIN)

        AsyncFunction("isBingOpen") {
            RecorderService.current?.isBingForeground() ?: false
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("recordings") {
            storage.recordings().map {
                mapOf("id" to it.id, "name" to it.name, "target" to it.target,
                    "created" to it.created.toDouble(), "count" to it.steps.size)
            }
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("macros") {
            storage.macros().map { macro ->
                mapOf("id" to macro.id, "name" to macro.name, "steps" to macro.steps.map {
                    mapOf("action" to it.action, "waitMs" to it.waitMs.toDouble())
                })
            }
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("startMacroRecording") { title: String ->
            val name = storage.validateMacroName(title)
            val macros = storage.macros()
            check(macros.size < MAX_MACROS) { "You can save up to $MAX_MACROS macros." }
            require(macros.none { it.name.equals(name, true) }) { "A macro with that name already exists." }
            service().startMacroRecording(name)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("recordMoreMacroSteps") { id: String ->
            val macro = storage.macros().firstOrNull { it.id == id } ?: error("Macro no longer exists.")
            service().startMacroRecording(macro.name, macro.id)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("editMacro") { id: String, order: List<Map<String, Double>> ->
            checkIdle()
            storage.editMacro(id, order)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("renameMacro") { id: String, title: String ->
            checkIdle()
            storage.renameMacro(id, title)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("deleteMacro") { id: String ->
            checkIdle()
            storage.deleteMacro(id)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("rename") { id: String, title: String ->
            checkIdle()
            storage.rename(id, title)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("delete") { id: String ->
            checkIdle(allowUnsaved = true)
            storage.delete(id)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("replay") { id: String ->
            service().startReplay(storage.prepareReplay(id))
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("continuousReplay") { id: String ->
            val count = settings.getInt(ACCOUNT_COUNT_KEY, DEFAULT_ACCOUNT_COUNT)
            service().startReplay(storage.prepareReplay(id), passCount = count)
        }.runOnQueue(Queues.MAIN)
    }

    private fun service() = checkNotNull(RecorderService.current) { "Enable the recorder's accessibility service first." }

    private fun checkIdle(allowUnsaved: Boolean = false) {
        val mode = RecorderService.current?.state()?.get("mode")
        check(mode == null || mode == "idle" || (allowUnsaved && mode == "unsaved")) {
            "Finish the current session first."
        }
    }
}
