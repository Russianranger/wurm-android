package io.github.russianranger.wurmlauncher

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ManagedLaunchTest {
    private val config = ManagedLaunch("Adventure")
    private val native = File("/app/native")
    private val home = File("/app/java")
    private val tmp = File("/app/files/session-test/tmp")
    private val runtime = File("/app/files/managed/world")
    private val helper = File(tmp.parentFile, "runtime-probe.jar")

    @Test fun preflightCanPreparePrivateOverlayWithoutLoadingGameClasses() {
        val args = config.arguments(native, home, tmp, runtime, helper, true)
        assertEquals(listOf("server.ServerPreflight", tmp.parent, runtime.path, "Adventure"), args.takeLast(4))
        val cp = args[args.indexOf("-cp") + 1].split(':')
        assertFalse(cp.any { it.endsWith("/server.jar") || it == "server.jar" })
        assertTrue(cp.contains(helper.path))
    }
    @Test fun serverUsesOverlayBeforeOriginalAndRetainsPinnedSqliteAndPocOrder() {
        val args = config.arguments(native, home, tmp, runtime, helper, false)
        val cp = args[args.indexOf("-cp") + 1].split(':')
        assertEquals("wurm-arm64-poc.jar", cp.first())
        assertTrue(cp.indexOf("poc-lib/sqlite-jdbc-3.53.2.1.jar") < cp.indexOf("server.jar"))
        assertTrue(cp.indexOf("${tmp.parent}/server-sqlite.jar") in 0 until cp.indexOf("server.jar"))
        assertTrue(cp.indexOf("${tmp.parent}/server-items.jar") in 0 until cp.indexOf("server.jar"))
        assertTrue(args.contains("-Dwurm.server.itemsOverlay=${tmp.parent}/server-items.jar"))
        assertTrue(args.contains("-Dwurm.distRoot=${runtime.absolutePath}"))
        assertTrue(cp.indexOf("${tmp.parent}/server-login.jar") in 0 until cp.indexOf("server.jar"))
        assertTrue(args.contains("-Dwurm.server.sqliteOverlay=${tmp.parent}/server-sqlite.jar"))
        assertTrue(args.contains("-Dwurm.server.loginOverlay=${tmp.parent}/server-login.jar"))
        assertTrue(args.contains("-Dwurm.server.firstErrors=/app/files/managed-first-errors.txt"))
        assertEquals(listOf("server.ManagedServerMain", "Adventure"), args.takeLast(2))
    }
    @Test fun optionalLoaderKeepsOverlayOrderAndBaselinePreflight() {
        val mods=listOf("/runtime/android-mods/loader/modlauncher.jar","/session/mod-javassist.jar")
        val args=config.arguments(native,home,tmp,runtime,helper,false,mods)
        val cp=args[args.indexOf("-cp")+1].split(':')
        assertEquals(mods,cp.take(2))
        assertTrue(cp.indexOf("${tmp.parent}/server-sqlite.jar") < cp.indexOf("server.jar"))
        assertTrue(cp.indexOf("${tmp.parent}/server-items.jar") in 0 until cp.indexOf("server.jar"))
        assertEquals(listOf("server.ServerModBootstrap","Adventure"),args.takeLast(2))
        val preflight=config.arguments(native,home,tmp,runtime,helper,true,mods)
        assertEquals(listOf("server.ServerPreflight",tmp.parent,runtime.path,"Adventure"),preflight.takeLast(4))
        assertFalse(preflight[preflight.indexOf("-cp")+1].contains("modlauncher"))
    }
    @Test fun storageAuditStillInvokesOnlyReadOnlyAudit() {
        val args = config.auditArguments(native, home, tmp, runtime, helper, File("/audit"), ServerTask.CHECK)
        assertEquals(listOf("persistence.StorageAudit", runtime.path, "/audit", "Adventure", "check"), args.takeLast(5))
        assertFalse(args.contains("server.ServerPreflight"))
        assertFalse(args.any { it.startsWith("-Dwurm.server.") || it == "-Dwurm.probe.network=true" })
        for ((task, mode) in listOf(ServerTask.BASELINE to "baseline", ServerTask.KEEP_WORLD to "recover"))
            assertEquals(args.dropLast(1) + mode, config.auditArguments(native, home, tmp, runtime, helper, File("/audit"), task))
        assertThrows(IllegalArgumentException::class.java) { config.auditArguments(native, home, tmp, runtime, helper, File("/audit"), ServerTask.RUN) }
    }
    @Test fun previousDesktopResourceDirectoryKeepsItsOwnRoot() {
        val root=java.nio.file.Files.createTempDirectory("wurm-dist-fixture").toFile()
        try {
            File(root,"dist").mkdir()
            val args=config.arguments(native,home,tmp,root,helper,false)
            assertTrue(args.contains("-Dwurm.distRoot=${File(root,"dist").absolutePath}"))
        } finally { root.deleteRecursively() }
    }
}
