package io.github.russianranger.wurmlauncher

import android.content.Context
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Owns one native child at a time. No shell, su, global process search or PID files. */
class ManagedServerController(private val context: Context, private val config: ManagedLaunch) {
    @Volatile private var stopRequested = false
    @Volatile private var restartRequested = false
    @Volatile private var forced = false
    @Volatile private var child: Process? = null
    @Volatile private var pocReturned = false
    private var worldReport: ManagedWorldReport? = null
    @Volatile private var reportFailed = false
    private val workspace = ManagedSession.workspace(context)
    private fun log(line: String) = ManagedSession.log(line)
    private fun status(phase: String, message: String) = ManagedSession.status(phase, message)
    private fun report(action: (ManagedWorldReport) -> Unit) {
        if (reportFailed) return
        runCatching { worldReport?.let(action) }.onFailure {
            reportFailed = true
            log("[app] World report could not be updated: ${it.javaClass.simpleName}. Server control remains available.")
        }
    }

    @Synchronized fun requestStop(restart: Boolean) {
        restartRequested = restart
        stopRequested = true
        status("Stopping", if (restart) "Restart requested; waiting for Wurm shutdown." else "Stop requested.")
    }
    @Synchronized fun forceStop() {
        forced = true; restartRequested = false; stopRequested = true
        log("[app] Force Stop requested. World saving is not guaranteed; checkpoints retained.")
        child?.let { if (!ChildProcess.kill(it)) it.destroyForcibly() }
    }
    private fun cancelled() { if (stopRequested) throw InterruptedException("Startup cancelled; no automatic restart.") }
    private fun sendControl(process: Process, command: String) {
        synchronized(process.outputStream) {
            process.outputStream.write((command + "\n").toByteArray()); process.outputStream.flush()
        }
    }
    fun requestDiagnostics() {
        val process = child ?: return
        if (!pocReturned || !process.isAlive) return
        runCatching { sendControl(process, "DIAGNOSE") }
            .onFailure { log("[app] ${java.time.Instant.now()} SERVER_DIAGNOSTIC_REQUEST_FAILED ${it.javaClass.simpleName}") }
    }
    @Synchronized private fun beginRestart(cleanStop: Boolean): Boolean {
        if (!restartRequested || !cleanStop || forced) return false
        stopRequested = false; restartRequested = false; forced = false; pocReturned = false
        return true
    }

    fun run() {
        try {
            do {
                val cleanStop = runOnce()
                if (!beginRestart(cleanStop)) break
                log("[app] Previous child exited. Taking a new checkpoint before restart.")
            } while (true)
        } catch (failure: Exception) {
            report { it.state("Session failed: ${failure.javaClass.simpleName}; see session report") }
            throw failure
        } finally {
            // Never release session ownership while its child could still write a world.
            endChild(SERVER_GRACE_MS)
        }
    }

    private fun endChild(graceMs: Long) { child?.let { ChildProcess.end(it, graceMs, ::log) }; child = null }

    /** Preserve crash evidence in the report, then remove only disposable helper/tmp data. */
    private fun disposeSession(run: File) {
        run.listFiles().orEmpty().filter { it.name.startsWith("hs_err_pid") }.forEach { error ->
            log("[app] JVM crash report ${error.name}")
            error.useLines { it.take(100).forEach(::log) }
        }
        run.deleteRecursively()
    }
    /** Sessions whose app was killed before it could clean up. Caller holds the workspace lock. */
    private fun disposeAbandonedSessions() = context.filesDir.listFiles().orEmpty()
        .filter { it.isDirectory && it.name.matches(Regex("session-[a-f0-9-]{36}")) }.forEach(::disposeSession)

    /** Same foreground ownership and native lock as Wurm; this child only reads runtime files. */
    fun audit(task: ServerTask) {
        var run: File? = null
        val damaged = java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            val runtime = workspace.exclusive {
                disposeAbandonedSessions()
                requireNotNull(workspace.imports.current()) { "Import your stopped runtime ZIP first." }
                config.validate(workspace.worlds())
                val working = requireNotNull(workspace.working()) { "No working runtime exists." }
                when (task) {
                    ServerTask.BASELINE -> check(!workspace.recoveryRequired.exists()) { "Check or restore the interrupted world before replacing its baseline." }
                    ServerTask.CHECK -> check(File(workspace.auditDirectory, "baseline.bin").isFile) { "Capture a storage baseline first." }
                    ServerTask.KEEP_WORLD -> {
                        check(workspace.recoveryRequired.exists()) { "This world is not waiting for recovery." }
                        status("Checking world", "Comparing world files with the last checkpoint.")
                        damaged += workspace.checkpoints().firstOrNull()?.let { last ->
                            runCatching { workspace.filesLostSince(last) }.onFailure { log("[app] Last checkpoint could not be compared: $it") }.getOrNull()
                        }.orEmpty()
                        check(damaged.isEmpty()) { "World files are missing or cut short." }
                    }
                    ServerTask.RUN -> error("Not a storage check")
                }
                working
            }
            ProbeInputs.BASELINE.forEach { (name, expected) ->
                check(ProbeInputs.sha256(File(runtime, "poc-lib/$name")) == expected) { "SQLite input differs from the Thor baseline." }
            }
            val home = ProbeRuntime.install(context, ::log)
            cancelled()
            val native = File(context.applicationInfo.nativeLibraryDir)
            val session = File(context.filesDir, "session-${UUID.randomUUID()}")
            run = session
            check(session.mkdirs())
            val tmp = File(session, "tmp").apply { check(mkdirs()) }
            val helper = File(session, "runtime-probe.jar")
            context.assets.open("runtime-probe.jar").use { input -> helper.outputStream().use { input.copyTo(it) } }
            status(if (task == ServerTask.KEEP_WORLD) "Checking world" else "Checking storage",
                "Reading stopped runtime files and checking disposable database copies. Stop cancels this check.")
            log("[audit] ${java.time.Instant.now()} — $task; world=${config.world}")
            val process = launch(config.auditArguments(native, home, tmp, runtime, helper, workspace.auditDirectory, task), session, home, native, tmp)
            val complete = java.util.concurrent.atomic.AtomicBoolean(false)
            val expected = when (task) {
                ServerTask.BASELINE -> "[audit] BASELINE_CAPTURED"
                ServerTask.KEEP_WORLD -> "[audit] WORLD_CHECK_PASSED"
                else -> "[audit] STORAGE_CHECK_COMPLETE"
            }
            val reader = read(process) { line ->
                if (line == expected) complete.set(true)
                if (line.startsWith(DAMAGED)) damaged += line.removePrefix(DAMAGED)
            }
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(15)
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                cancelled()
                check(System.nanoTime() < deadline) { "Storage audit timed out; source world was not opened by SQLite." }
            }
            reader.join(3000)
            child = null
            check(process.exitValue() == 0 && complete.get()) {
                if (task == ServerTask.KEEP_WORLD) "The world check did not pass (exit ${process.exitValue()})."
                else "Storage audit failed (exit ${process.exitValue()}). Export storage and session reports."
            }
            if (task == ServerTask.KEEP_WORLD) {
                workspace.exclusive { workspace.keepCurrentWorld() }
                log("[app] WORLD_KEPT ${workspace.checkpoints().size} earlier checkpoints retained")
            }
            status("Stopped", when (task) {
                ServerTask.BASELINE -> "Storage baseline captured. Start/Stop, then Check stored data."
                ServerTask.KEEP_WORLD -> "World checked and kept. You can start the server; the earlier checkpoint is still there."
                else -> "Storage check complete. Open or export the storage report for results."
            })
        } catch (failure: Exception) {
            // Do not present an older successful report as this failed/cancelled attempt.
            endChild(0)
            val old = workspace.storageReport().take(256 * 1024)
            workspace.auditDirectory.mkdirs()
            val pending = File(workspace.auditDirectory, "controller-report.pending")
            pending.writeText("Latest audit did not complete at ${java.time.Instant.now()}: ${failure.message}\n\nLast available audit report (may be from this attempt):\n$old")
            java.nio.file.Files.move(pending.toPath(), workspace.auditReport.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            if (task == ServerTask.KEEP_WORLD && failure !is InterruptedException) throw IllegalStateException(
                "${failure.message} Nothing was changed. " + (if (damaged.isEmpty()) "" else "Damaged: ${damaged.joinToString(limit = 5) { it.substringAfterLast('/') }}. ") +
                    "Restore a checkpoint, or export the working server first if you want to repair it.", failure)
            throw failure
        } finally {
            endChild(0)
            run?.let(::disposeSession)
        }
    }

    private fun runOnce(): Boolean {
        status("Preparing", "Validating import and creating a recoverable working copy.")
        val runtime = workspace.exclusive {
            disposeAbandonedSessions()
            check(!workspace.recoveryRequired.exists()) {
                "The last session did not confirm its shutdown. Choose Check & keep current world, or restore a checkpoint, before starting again."
            }
            requireNotNull(workspace.imports.current()) { "Import your prepared server ZIP first." }
            config.validate(workspace.worlds())
            cancelled()
            workspace.ensureWorking { cancelled(); status("Preparing", it); log("[app] $it") }
        }
        reportFailed = false
        worldReport = ManagedWorldReport(workspace.worldReport, runtime, config)
        report { it.prepare() }
        // Accept only the inspected stock or device-proven prepared pair.
        // Compatibility overlays are generated before the world can open.
        val pins = ServerRuntimePreparation.verifiedGamePins(runtime) + linkedMapOf(
            "wurm-arm64-poc.jar" to ManagedRuntimeStore.POC_SHA256
        ) + ProbeInputs.BASELINE.mapKeys { "poc-lib/${it.key}" }
        pins.forEach { (path, expected) ->
            cancelled()
            check(ProbeInputs.sha256(File(runtime, path)) == expected) { "$path differs from the Thor baseline; startup blocked." }
            log("[input] $expected  $path")
        }
        val home = ProbeRuntime.install(context, ::log)
        cancelled()
        val native = File(context.applicationInfo.nativeLibraryDir)
        val run = File(context.filesDir, "session-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val tmp = File(run, "tmp").apply { check(mkdirs()) }
        val helper = File(run, "runtime-probe.jar")
        context.assets.open("runtime-probe.jar").use { input -> helper.outputStream().use { input.copyTo(it) } }
        log("[app] World=${config.world}; heap=${config.heapMiB} MiB; expected TCP=${config.port}")
        log("[app] UID=${android.os.Process.myUid()}; runtime is an independent working copy.")
        try {
            File(context.filesDir, "managed-first-errors.txt").writeText(
                "Server attempt ${java.time.Instant.now()}; session=${run.name}: preflight; no JVM error capture yet.\n")
            status("Preflight", "Testing packaged Java, SQLite and loopback networking before Wurm opens this world.")
            val markers = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            val preflight = launch(config.arguments(native, home, tmp, runtime, helper, true), run, home, native, tmp)
            val reader = read(preflight) { line ->
                when (line) {
                    "[probe] JAVA_OK" -> markers.add("JAVA_OK")
                    "[probe] SQLITE_OK: create/insert/update/commit/close/reopen" -> markers.add("SQLITE_OK")
                    "[probe] PROBE_OK" -> markers.add("PROBE_OK")
                    "[server-sqlite] SERVER_PREFLIGHT_OK" -> markers.add("SERVER_PREFLIGHT_OK")
                    "[network] NETWORK_OK: localhost resolution and TCP loopback exchange" -> markers.add("NETWORK_OK")
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
            while (!preflight.waitFor(200, TimeUnit.MILLISECONDS)) {
                cancelled()
                check(System.nanoTime() < deadline) { "Java/SQLite/network preflight timed out; world not opened." }
            }
            reader.join(3000)
            check(preflight.exitValue() == 0 && markers.containsAll(listOf("JAVA_OK", "SQLITE_OK", "NETWORK_OK", "PROBE_OK", "SERVER_PREFLIGHT_OK"))) {
                "Server preflight failed (exit ${preflight.exitValue()}); game not started. Export the session report for the database/path or compatibility error."
            }
            child = null
            cancelled()
            log("[app] PREFLIGHT_PASS")
            val modJars = workspace.exclusive { ModRuntime.prepareServer(context, runtime, run) }
            check(!portOpen()) { "TCP ${config.port} is already occupied. Stop the Termux/other server first." }
            workspace.exclusive { workspace.saveCheckpoint { cancelled(); status("Preparing", it); log("[app] $it") } }
            cancelled()
            status("Starting", "Wurm process starting; waiting for POC initialization and TCP ${config.port}.")
            workspace.sessionStarting()
            report { it.state("Starting; waiting for initialization and TCP") }
            val server = launch(config.arguments(native, home, tmp, runtime, helper, false, modJars), runtime, home, native, tmp)
            val started = System.nanoTime()
            log("[app] ${java.time.Instant.now()} SERVER_CHILD_STARTED session=${run.name}; world=${config.world}")
            val serverReader = read(server) { line ->
                if (line == "[WurmARM64] runServer() returned.") pocReturned = true
                report { it.observe(line) }
            }
            var wasReady = false
            var sentStop = false
            var cancelledStartup = false
            var stopTime = 0L
            val probes = ServerProbeSchedule()
            var probeCount = 0
            while (!server.waitFor(500, TimeUnit.MILLISECONDS)) {
                if (stopRequested && !sentStop) {
                    sentStop = true; stopTime = System.nanoTime()
                    report { it.state("Stop requested; waiting for child exit") }
                    if (wasReady && !forced) {
                        log("[app] ${java.time.Instant.now()} Asking Wurm Server.shutDown() to save and stop.")
                        runCatching { sendControl(server, "STOP") }
                            .onFailure { log("[app] Could not send shutdown request: $it. Force Stop is available.") }
                    } else {
                        cancelledStartup = true; restartRequested = false
                        log("[app] Cancelling incomplete startup with SIGTERM; save is unverified. Checkpoints retained.")
                        server.destroy()
                    }
                }
                if (!stopRequested) {
                    if (!probes.due(System.nanoTime())) continue
                    probeCount++
                    val reachable = portOpen()
                    if (pocReturned && reachable) {
                        if (!wasReady) {
                            probes.ready()
                            log("[app] ${java.time.Instant.now()} TCP_PROBE_POLICY startupMs=500 readyMs=15000; process/stop polling remains 500ms")
                            log("[app] ${java.time.Instant.now()} TCP_READY port=${config.port}; POC returned. Wurm protocol/playability not yet tested.")
                            report {
                                it.event("LOOPBACK_READY 127.0.0.1:${config.port}; POC returned")
                                it.state("Running observed; requesting child file/listener snapshot")
                                it.event("INSPECT_REQUESTED")
                            }
                            runCatching { sendControl(server, "INSPECT") }
                                .onFailure { failure -> report { it.event("INSPECT_REQUEST_FAILED ${failure.javaClass.simpleName}") } }
                        }
                        wasReady = true
                        status("Running", "Process alive · TCP ${config.port} reachable at last check (15s interval) · ${config.world}")
                    } else if (wasReady) status("Running", "Process alive; TCP ${config.port} is not currently reachable.")
                } else if (sentStop && System.nanoTime() - stopTime > TimeUnit.SECONDS.toNanos(60)) {
                    status("Stopping", "Still waiting for exit. Export logs; Force Stop is available if needed.")
                }
            }
            serverReader.join(3000)
            val exit = server.exitValue()
            child = null
            log("[app] ${java.time.Instant.now()} TCP_PROBE_SUMMARY checks=$probeCount; readiness polling only; excludes preflight/occupied-port checks")
            log("[app] ${java.time.Instant.now()} SERVER_EXIT=$exit; elapsedMs=${(System.nanoTime() - started) / 1_000_000}; session=${run.name}; stopRequested=$stopRequested; force=$forced; startupCancelled=$cancelledStartup")
            val clean = stopRequested && exit == 0 && !forced && !cancelledStartup
            report { it.state("Child exited $exit; requested=$stopRequested; normalStop=$clean; forced=$forced; startupCancelled=$cancelledStartup") }
            if (clean) workspace.sessionEnded()
            status(if (stopRequested) "Stopped" else "Error",
                "Child exited ($exit). " + if (clean) "Shutdown requested; verify world persistence on device." else "Save not confirmed. Choose Check & keep current world, or restore a checkpoint.")
            return clean
        } finally {
            endChild(if (forced) 0 else SERVER_GRACE_MS)
            disposeSession(run)
        }
    }

    private fun launch(args: List<String>, directory: File, home: File, native: File, tmp: File): Process {
        cancelled()
        return ProcessBuilder(args).directory(directory).redirectErrorStream(true).apply {
            environment().clear()
            environment().putAll(ProbeEnvironment.create(home, native, tmp))
            environment()["WURM_WORLD_LOCK"] = workspace.lockFile.absolutePath
            environment()["WURM_HEAP_TAGGING"] = "off"
        }.start().also { child = it }
    }

    private fun read(process: Process, observe: (String) -> Unit): Thread = Thread({
        runCatching { RootServerController.consumeLines(process.inputStream) { observe(it); log(it) } }
            .onFailure { log("[app] Output stream closed: ${it.message}") }
    }, "wurm-managed-output").apply { isDaemon = true; start() }

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", config.port), 200) }
        true
    }.getOrDefault(false)
    private companion object {
        /** A server that is still running when its owner fails gets time to run its own shutdown. */
        const val SERVER_GRACE_MS = 15_000L
        const val DAMAGED = "[audit] DATABASE_DAMAGED "
    }
}
