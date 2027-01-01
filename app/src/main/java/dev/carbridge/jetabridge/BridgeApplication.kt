package dev.carbridge.jetabridge

import android.app.Application
import dev.carbridge.jetabridge.core.diagnostics.CrashRecorder
import dev.carbridge.jetabridge.core.diagnostics.Diag
import dev.carbridge.jetabridge.core.diagnostics.ExitJournal
import dev.carbridge.jetabridge.core.diagnostics.NativeLogTap
import dev.carbridge.jetabridge.core.settings.SettingsStore
import java.io.File

/**
 * Process-wide container.
 *
 * The app is small enough that a dependency-injection framework would cost more than it
 * saves, so dependencies are created here once and read from [BridgeApplication.container].
 * Anything stateful that must survive an Activity recreation lives here, not in a ViewModel.
 */
class BridgeApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Diag.log.info("App", "MEMORY_TRIM level=$level ${dev.carbridge.jetabridge.core.diagnostics.processSample()}")
    }

    override fun onCreate() {
        super.onCreate()
        // Keep every journal line on disk before installing the crash handler: a process
        // killed by a native signal never runs the Java handler, but the last flushed lines
        // still survive in live-journal.txt and are included in the next export.
        Diag.log.attachFileSink(File(File(filesDir, "diagnostics").apply { mkdirs() }, "live-journal.txt"))
        CrashRecorder.install(this)
        NativeLogTap.start(this)
        container = AppContainer(this)
        Diag.log.info(
            "App",
            Diag.buildIdentity(
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                transport = "usb-aoa|wifi-tcp",
            ),
        )
        // Why the last run ended: a crash, the OS reclaiming memory, or the user stopping it.
        ExitJournal.logLastExit(this)
    }
}

/** Lazily built singletons. */
class AppContainer(application: Application) {
    val settings: SettingsStore = SettingsStore(application)
}
