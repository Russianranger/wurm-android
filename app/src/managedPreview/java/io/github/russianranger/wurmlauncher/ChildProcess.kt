package io.github.russianranger.wurmlauncher

import java.io.File
import java.util.concurrent.TimeUnit

/** Android 13's Process.destroyForcibly() sends SIGTERM, exactly like destroy(). A hung JVM can
 * ignore that request forever, so ending one for certain needs an actual SIGKILL. */
internal object ChildProcess {
    private const val KILL_WAIT_MS = 10_000L

    /** Process.pid() is not available to Android 13 apps. Its toString() keeps the PID. */
    fun pid(process: Process): Int? = Regex("\\bpid=(\\d+)").find(process.toString())
        ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 1 }

    /** Null when the kernel's record is unavailable. */
    fun parentOf(pid: Int, proc: File = File("/proc")): Int? = runCatching {
        // "pid (name) state ppid ..."; the name itself may contain spaces and parentheses.
        File(proc, "$pid/stat").readText().substringAfterLast(')').trim().split(' ')[1].toInt()
    }.getOrNull()

    /** Kills only a process this app started and has not reaped yet. */
    fun kill(process: Process, self: () -> Int = { android.os.Process.myPid() },
             signal: (Int) -> Unit = { android.os.Process.sendSignal(it, android.os.Process.SIGNAL_KILL) }): Boolean {
        val pid = pid(process)
        if (pid == null || !process.isAlive) return false
        // Closes the moment between the kernel freeing this PID and Java noticing the exit.
        if (parentOf(pid).let { it != null && it != self() }) return false
        signal(pid)
        return true
    }

    /** Ask when [graceMs] allows it, then kill. False only if the kernel still can't end the process;
     * its native world lock then keeps blocking another start. */
    fun end(process: Process, graceMs: Long, log: (String) -> Unit, force: (Process) -> Boolean = { kill(it) }): Boolean {
        if (process.isAlive && graceMs > 0) { process.destroy(); await(process, graceMs) }
        if (process.isAlive) {
            log("[app] FORCE_KILL pid=${pid(process)} afterMs=$graceMs; the process did not end on request")
            if (!force(process)) process.destroyForcibly()
            if (!await(process, KILL_WAIT_MS)) log("[app] FORCE_KILL_PENDING pid=${pid(process)}; restart the device if it stays")
        }
        return !process.isAlive
    }

    /** Cancelling the owner must not abandon a child that can still write files. */
    private fun await(process: Process, millis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        var interrupted = false
        while (process.isAlive) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            try { process.waitFor(left, TimeUnit.NANOSECONDS) } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return !process.isAlive
    }
}
