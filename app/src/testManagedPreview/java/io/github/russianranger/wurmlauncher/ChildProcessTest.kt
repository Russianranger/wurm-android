package io.github.russianranger.wurmlauncher

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class ChildProcessTest {
    private val started = mutableListOf<Process>()
    // Tests compile against the Android SDK, which has no ProcessHandle.
    private val self = Files.readSymbolicLink(File("/proc/self").toPath()).toString().toInt()
    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start().also { process ->
        started += process
        assertEquals("ready", process.inputStream.bufferedReader().readLine())
    }
    private fun hostKill(process: Process) = ChildProcess.kill(process, { self }) { pid ->
        val cancelled = Thread.interrupted() // Running a command here must not depend on the caller's state.
        assertEquals(0, ProcessBuilder("kill", "-9", pid.toString()).start().waitFor())
        if (cancelled) Thread.currentThread().interrupt()
    }
    @After fun cleanUp() = started.forEach { it.destroyForcibly() }

    @Test fun politeChildEndsOnRequestWithoutForce() {
        val process = shell("echo ready; exec sleep 60")
        val log = mutableListOf<String>()
        assertTrue(ChildProcess.end(process, 5000, log::add) { fail("must not force"); false })
        assertEquals(143, process.exitValue())
        assertTrue(log.isEmpty())
    }
    @Test fun childThatIgnoresTheRequestIsKilledAfterTheGracePeriod() {
        val process = shell("trap '' TERM; echo ready; while :; do sleep 0.1; done")
        val log = mutableListOf<String>()
        val start = System.nanoTime()
        assertTrue(ChildProcess.end(process, 300, log::add, ::hostKill))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 300)
        assertEquals(137, process.exitValue()) // 128 + SIGKILL
        assertTrue(log.single().startsWith("[app] FORCE_KILL pid=${ChildProcess.pid(process)}"))
    }
    @Test fun forceStopSkipsTheRequestAndCancellationStillWaitsForTheChild() {
        val process = shell("trap '' TERM; echo ready; while :; do sleep 0.1; done")
        Thread.currentThread().interrupt()
        assertTrue(ChildProcess.end(process, 0, {}, ::hostKill))
        assertTrue("cancellation must stay visible to the caller", Thread.interrupted())
        assertEquals(137, process.exitValue())
    }
    @Test fun onlyAnUnreapedChildOfThisProcessIsSignalled() {
        val process = shell("echo ready; exec sleep 60")
        val pid = ChildProcess.pid(process)!!
        assertEquals(self, ChildProcess.parentOf(pid))
        assertFalse(ChildProcess.kill(process, { self + 1 }) { fail("not this app's child") })
        assertTrue(process.isAlive)
        process.destroy(); process.waitFor()
        assertFalse(ChildProcess.kill(process, { self }) { fail("already ended") })
    }
    @Test fun parentIsReadAfterAnyProcessName() {
        val proc = Files.createTempDirectory("proc").toFile()
        try {
            File(proc, "42").mkdir()
            File(proc, "42/stat").writeText("42 (odd) name (x) S 1234 42 0")
            assertEquals(1234, ChildProcess.parentOf(42, proc))
            assertNull(ChildProcess.parentOf(43, proc))
        } finally { proc.deleteRecursively() }
    }
}
