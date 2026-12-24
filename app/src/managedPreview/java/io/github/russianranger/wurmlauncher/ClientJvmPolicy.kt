package io.github.russianranger.wurmlauncher

/** Client heap and collector. Server launch arguments never use this policy. */
object ClientJvmPolicy {
    const val PREFERENCE = "smooth-gc"
    private const val G1 = "g1"
    private const val SERIAL = "serial"

    /** G1 for play, or Serial exactly as versions before 0.11 ran it. The isolated memory test runs both. */
    fun collector(stage: String, smooth: Boolean): String? = when (stage) {
        "entry" -> if (smooth) G1 else SERIAL
        "memory-g1" -> G1
        "memory-serial" -> SERIAL
        else -> null
    }

    fun arguments(stage: String, smooth: Boolean = true): List<String> {
        val collector = collector(stage, smooth)
        val play = stage == "entry" && collector == G1
        return listOf(
            // Growing from 32 MiB costs several collections while the world loads.
            if (play) "-Xms256m" else "-Xms32m", if (stage.startsWith("memory-")) "-Xmx256m" else "-Xmx1024m") +
            (if (collector == null) emptyList() else listOf(
                if (collector == SERIAL) "-XX:+UseSerialGC" else "-XX:+UseG1GC",
                "-Dwurm.client.expectedGc=$collector", "-Xlog:gc=info,gc+init=info,gc+heap=info,safepoint=info:stdout:utctime,pid,tid,tags")) +
            (if (!play) emptyList() else listOf("-XX:MaxGCPauseMillis=50",
                // The game asks for a full cleanup every ten minutes from its own loop. Collect
                // beside the game, and wait for the result on another thread (ClientWorldGc).
                "-XX:+ExplicitGCInvokesConcurrent", "-Dwurm.client.backgroundWorldGc=true"))
    }

    fun stages(mode: String): List<String> = when (mode) {
        "memory" -> listOf("memory-g1", "memory-serial")
        "input" -> listOf("input")
        "render" -> listOf("render")
        "window" -> listOf("window")
        "start", "local" -> listOf("inventory", "compat", "prepare-graphics", "entry")
        else -> throw IllegalArgumentException("Unknown client mode")
    }
}
