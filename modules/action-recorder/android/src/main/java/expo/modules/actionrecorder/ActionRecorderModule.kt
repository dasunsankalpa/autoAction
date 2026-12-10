package expo.modules.actionrecorder

import android.content.Intent
import android.os.Build
import android.provider.Settings
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

class ActionRecorderModule : Module() {
    private val context get() = checkNotNull(appContext.reactContext)
    private val storage get() = RecordingStore(context)

    override fun definition() = ModuleDefinition {
        Name("ActionRecorder")

        AsyncFunction("state") {
            RecorderService.current?.state() ?: mapOf(
                "connected" to false, "mode" to "idle", "count" to 0,
                "message" to if (Build.VERSION.SDK_INT < 31) "This recorder requires Android 12 or later."
                    else "Enable Action Recorder test service in Android Accessibility settings.",
            )
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("openSettings") {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("startRecording") {
            // Auto-detect the foreground app — no target selection required
            val target = service().foregroundPackage()
                ?: error("Open the app you want to record, then tap Start Recording.")
            check(allowed(target)) { "System apps cannot be recorded." }
            service().startRecording(target)
        }.runOnQueue(Queues.MAIN)

        AsyncFunction("stop") { service().stop() }.runOnQueue(Queues.MAIN)
        AsyncFunction("pause") { service().pauseReplay() }.runOnQueue(Queues.MAIN)
        AsyncFunction("cancel") { service().cancel() }.runOnQueue(Queues.MAIN)

        AsyncFunction("recordings") {
            storage.recordings().map {
                mapOf("id" to it.id, "name" to it.name, "target" to it.target,
                    "created" to it.created.toDouble(), "count" to it.steps.size)
            }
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
            val entry = storage.recordings().firstOrNull { it.id == id } ?: error("Recording no longer exists.")
            check(entry.steps.isNotEmpty()) { "This recording has no actions." }
            service().startReplay(entry)
        }.runOnQueue(Queues.MAIN)
    }

    private fun service() = checkNotNull(RecorderService.current) { "Enable the recorder's accessibility service first." }

    private fun allowed(target: String) = target != context.packageName &&
        target !in setOf("com.android.settings", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.vending", "com.motorola.launcher3",
            "com.android.launcher3", "com.google.android.apps.nexuslauncher")

    private fun checkIdle(allowUnsaved: Boolean = false) {
        val mode = RecorderService.current?.state()?.get("mode")
        check(mode == null || mode == "idle" || (allowUnsaved && mode == "unsaved")) {
            "Finish the current session first."
        }
    }
}
