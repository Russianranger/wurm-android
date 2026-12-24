package io.github.russianranger.wurmlauncher

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProbeRuntimeTest {
    @Test fun anUpdateFreesOlderRuntimesAndNothingElse() {
        val files = Files.createTempDirectory("runtime-cleanup").toFile()
        try {
            fun file(path: String) = File(files, path).apply { parentFile!!.mkdirs(); writeText(path) }
            val home = file("wurm-jre-new/native-links.properties").parentFile!!
            file("wurm-jre-old/native-links.properties"); file("wurm-jre-old/lib/modules")
            // Its links pointed into the previous APK's library folder, which no longer exists.
            Files.createSymbolicLink(File(files, "wurm-jre-old/lib/libjvm.so").toPath(), File("/nonexistent/libjvm.so").toPath())
            file("wurm-jre-older.pending/runtime-data.zip") // Interrupted while unpacking.
            val kept = listOf(file("managed-preview/work-1/Adventure/sqlite/wurmlogin.db"), file("managed-client/current"), file("session-1/runtime-probe.jar"), file("controller.properties"))
            ProbeRuntime.removeOlder(files, home)
            assertEquals(setOf("wurm-jre-new", "managed-preview", "managed-client", "session-1", "controller.properties"), files.list()!!.toSet())
            assertTrue(kept.all { it.isFile } && File(home, "native-links.properties").isFile)
        } finally { files.deleteRecursively() }
    }
}
