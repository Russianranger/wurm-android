package io.github.russianranger.wurmlauncher

import org.junit.Assert.*
import org.junit.Test

class ClientJvmPolicyTest {
    private fun List<String>.heap() = filter { it.startsWith("-Xm") }
    @Test fun gameEntryUsesTheSmoothCollectorAndPreparationKeepsTheDefault() {
        for (mode in listOf("start", "local")) {
            val stages = ClientJvmPolicy.stages(mode)
            assertEquals(listOf("inventory", "compat", "prepare-graphics", "entry"), stages)
            stages.dropLast(1).forEach { assertEquals(listOf("-Xms32m", "-Xmx1024m"), ClientJvmPolicy.arguments(it)) }
        }
        val options = ClientJvmPolicy.arguments("entry")
        assertEquals(listOf("-Xms256m", "-Xmx1024m"), options.heap())
        assertTrue(options.containsAll(listOf("-XX:+UseG1GC", "-Dwurm.client.expectedGc=g1")))
        // A concurrent explicit collection is only smooth when the game loop doesn't wait for it.
        assertTrue(options.containsAll(listOf("-XX:+ExplicitGCInvokesConcurrent", "-Dwurm.client.backgroundWorldGc=true")))
        assertTrue(options.any { it.startsWith("-Xlog:gc=") })
        assertFalse(options.any { "DisableExplicitGC" in it || "UseEpsilonGC" in it })
    }
    @Test fun turningItOffRestoresTheEarlierSerialArgumentsExactly() {
        assertEquals(listOf("-Xms32m", "-Xmx1024m", "-XX:+UseSerialGC", "-Dwurm.client.expectedGc=serial",
            "-Xlog:gc=info,gc+init=info,gc+heap=info,safepoint=info:stdout:utctime,pid,tid,tags"), ClientJvmPolicy.arguments("entry", false))
        assertEquals("serial", ClientJvmPolicy.collector("entry", false))
    }
    @Test fun memoryComparisonUsesTwoExplicitIndependentCollectors() {
        assertEquals(listOf("memory-g1", "memory-serial"), ClientJvmPolicy.stages("memory"))
        for (smooth in listOf(true, false)) for ((stage, option) in listOf("memory-g1" to "-XX:+UseG1GC", "memory-serial" to "-XX:+UseSerialGC")) {
            val options = ClientJvmPolicy.arguments(stage, smooth)
            assertEquals(listOf("-Xms32m", "-Xmx256m"), options.heap())
            assertTrue(option in options); assertFalse(options.any { "background" in it || "Concurrent" in it })
        }
    }
    @Test fun existingGraphicsAndInputDiagnosticsKeepTheirCollectorSelection() {
        for (mode in listOf("input", "render", "window")) {
            assertEquals(listOf(mode), ClientJvmPolicy.stages(mode))
            assertEquals(listOf("-Xms32m", "-Xmx1024m"), ClientJvmPolicy.arguments(mode))
        }
    }
}
