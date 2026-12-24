package io.github.russianranger.wurmlauncher

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ManagedWorkspaceTest {
    @get:Rule val temp = TemporaryFolder()
    private val poc by lazy {
        Base64.getMimeDecoder().decode(listOf(File("../poc/artifacts/wurm-arm64-poc.jar.base64"),
            File("poc/artifacts/wurm-arm64-poc.jar.base64")).first { it.isFile }.readText())
    }
    private fun zip(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip -> files.forEach { (path, bytes) -> zip.putNextEntry(ZipEntry(path)); zip.write(bytes); zip.closeEntry() } }
    }.toByteArray()
    private fun workspace(): ManagedWorkspace {
        val fixtureJar = zip(mapOf("fixture" to "preserved SQL patch fixture, no Wurm code".toByteArray()))
        val entries = ManagedRuntimeStore.REQUIRED_JARS.associateWith { fixtureJar }.toMutableMap().apply {
            put("lib/", byteArrayOf()); put("lib/sql-patch-fixture.jar", fixtureJar)
            put("Adventure/wurm.ini", "unchanged\r\n".toByteArray()); put("Adventure/sqlite/items.db", byteArrayOf(1, 2, 3))
        }
        return ManagedWorkspace(temp.newFolder()).also { workspace -> workspace.exclusive {
            workspace.imports.importZip(zip(entries).inputStream(), poc)
            workspace.ensureWorking {}
        } }
    }
    @Test fun workingChangesDoNotTouchOriginalAndCheckpointRestoresThePreStartState() {
        val workspace = workspace()
        workspace.exclusive {
            val original = workspace.imports.current()!!.runtime
            val working = workspace.working()!!
            workspace.imports.current()!!.jarHashes.forEach { (path, expected) ->
                assertEquals(expected, ProbeInputs.sha256(File(working, path)))
            }
            val db = File(working, "Adventure/sqlite/items.db")
            db.writeBytes(byteArrayOf(4, 5, 6))
            workspace.saveCheckpoint {}
            db.writeBytes(byteArrayOf(7, 8, 9))
            workspace.recoveryRequired.writeText("simulated interrupted server")
            assertArrayEquals(byteArrayOf(1, 2, 3), File(original, "Adventure/sqlite/items.db").readBytes())
            val recovered = workspace.restoreCheckpoint(poc) {}
            assertFalse(workspace.recoveryRequired.exists())
            assertArrayEquals(byteArrayOf(4, 5, 6), File(recovered, "Adventure/sqlite/items.db").readBytes())
            assertArrayEquals("unchanged\r\n".toByteArray(), File(recovered, "Adventure/wurm.ini").readBytes())
            assertTrue(workspace.checkpoints().single().file.isFile)
            val restored = workspace.restoreOriginal {}
            assertArrayEquals(byteArrayOf(1, 2, 3), File(restored, "Adventure/sqlite/items.db").readBytes())
        }
        assertEquals(workspace.working(), ManagedWorkspace(workspace.home).working())
    }
    @Test fun corruptCheckpointOrOriginalCannotReplaceWorkingCopy() {
        val workspace = workspace()
        workspace.exclusive {
            val before = workspace.working()!!
            File(workspace.home, "before-start.zip").writeText("broken ZIP") // The single checkpoint older versions kept.
            workspace.recoveryRequired.writeText("simulated interrupted server")
            assertTrue(runCatching { workspace.restoreCheckpoint(poc) {} }.isFailure)
            assertEquals(before, workspace.working())
            assertTrue(workspace.recoveryRequired.exists())
            File(workspace.imports.current()!!.runtime, "server.jar").appendText("corrupt")
            assertTrue(runCatching { workspace.restoreOriginal {} }.isFailure)
            assertEquals(before, workspace.working())
            assertArrayEquals(byteArrayOf(1, 2, 3), File(before, "Adventure/sqlite/items.db").readBytes())
        }
    }
    @Test fun exportContainsRuntimeRelativePathsAndRejectsLinksWithoutReplacingCheckpoint() {
        val workspace = workspace()
        workspace.exclusive {
            workspace.saveCheckpoint {}
            val saved = workspace.checkpoints().single().file.readBytes()
            val out = ByteArrayOutputStream()
            workspace.export(workspace.working()!!, out)
            val names = mutableListOf<String>()
            ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                while (true) { val entry = zip.nextEntry ?: break; names.add(entry.name) }
            }
            assertTrue("server.jar" in names)
            assertTrue("Adventure/sqlite/items.db" in names)
            assertFalse(names.any { it.startsWith("/") || "original/" in it })
            val outside = temp.newFile().apply { writeText("outside data must not be exported") }
            Files.createSymbolicLink(File(workspace.working(), "outside").toPath(), outside.toPath())
            assertTrue(runCatching { workspace.saveCheckpoint {} }.isFailure)
            assertArrayEquals(saved, workspace.checkpoints().single().file.readBytes())
            assertFalse(File(workspace.home, "checkpoint.pending").exists())
        }
    }
    private fun ManagedWorkspace.database() = File(working()!!, "Adventure/sqlite/items.db")
    private fun ManagedWorkspace.pointer() = File(home, "working")
    private fun ManagedWorkspace.worldFolders() = home.listFiles().orEmpty().filter { it.name.startsWith("work-") }.map { it.name }.sorted()

    @Test fun repeatedInterruptionsNeverRotateOutTheLastConfirmedCheckpoint() {
        val workspace = workspace()
        workspace.exclusive {
            workspace.database().writeText("good evening")
            workspace.saveCheckpoint {}; workspace.sessionStarting(); workspace.sessionEnded()
            workspace.saveCheckpoint {}
            for (night in 1..5) {
                workspace.sessionStarting() // The server ran and the phone died.
                assertTrue(workspace.recoveryRequired.exists())
                workspace.database().writeText("interrupted $night")
                workspace.keepCurrentWorld()
                assertFalse(workspace.recoveryRequired.exists())
                workspace.saveCheckpoint {}
            }
            val saved = workspace.checkpoints()
            assertEquals(listOf(7, 6, 5, 2), saved.map { it.sequence })
            assertEquals(listOf(false, false, false, true), saved.map { it.confirmed })
            val recovered = workspace.restoreCheckpoint(poc, saved.last()) {}
            assertEquals("good evening", File(recovered, "Adventure/sqlite/items.db").readText())
            workspace.saveCheckpoint {} // Restored from a confirmed state, so confirmed again.
            assertTrue(workspace.checkpoints().first().confirmed)
            assertEquals(ManagedWorkspace.KEEP_CHECKPOINTS, workspace.checkpoints().size)
        }
    }
    @Test fun normalShutdownConfirmsAWorldThatWasKept() {
        val workspace = workspace()
        workspace.exclusive {
            workspace.saveCheckpoint {}; workspace.sessionStarting(); workspace.keepCurrentWorld()
            workspace.saveCheckpoint {}; workspace.sessionStarting(); workspace.sessionEnded()
            workspace.saveCheckpoint {}
            assertEquals(listOf(true, false, true), workspace.checkpoints().map { it.confirmed })
            assertFalse(workspace.unconfirmed.exists())
        }
    }
    @Test fun worldFilesCutShortSinceTheCheckpointAreFoundWithoutFlaggingNormalPlay() {
        val workspace = workspace()
        workspace.exclusive {
            val world = File(workspace.working(), "Adventure")
            File(world, "top_layer.map").writeBytes(ByteArray(4096)); File(world, "sqlite/wurmitems.db").writeBytes(ByteArray(100) { 1 })
            File(world, "server.log").writeText("old log"); File(world, "sqlite/wurmitems.db-journal").writeText("journal")
            workspace.saveCheckpoint {}
            val checkpoint = workspace.checkpoints().first()
            File(world, "top_layer.map").writeBytes(ByteArray(4096) { 7 }); File(world, "sqlite/wurmitems.db").writeBytes(ByteArray(300))
            File(world, "server.log").delete(); File(world, "sqlite/wurmitems.db-journal").delete()
            assertEquals(emptyList<String>(), workspace.filesLostSince(checkpoint))
            File(world, "top_layer.map").writeBytes(ByteArray(1024)); File(world, "sqlite/wurmitems.db").writeText(""); File(world, "wurm.ini").delete()
            assertEquals(setOf("Adventure/top_layer.map", "Adventure/sqlite/wurmitems.db", "Adventure/wurm.ini"), workspace.filesLostSince(checkpoint).toSet())
        }
    }
    @Test fun pointerEmptiedOrLostByAPowerCutSelectsTheOnlyWorldInsteadOfDeletingIt() {
        for (damage in listOf<(File) -> Unit>({ it.writeText("") }, { it.delete() }, { it.writeText("work-00000000-0000-0000-0000-000000000000") })) {
            val workspace = workspace()
            workspace.exclusive { workspace.database().writeText("months of play") }
            damage(workspace.pointer())
            workspace.exclusive { assertEquals("months of play", workspace.database().readText()) }
            assertEquals("months of play", ManagedWorkspace(workspace.home).database().readText())
        }
    }
    @Test fun unidentifiableWorldIsReportedNeverDeletedAndRestoringStillWorks() {
        for (damage in listOf<(File) -> Unit>({ it.writeText("") }, { it.delete() })) {
            val workspace = workspace()
            workspace.exclusive { workspace.saveCheckpoint {} }
            val second = File(workspace.home, "work-11111111-1111-1111-1111-111111111111").apply { mkdirs(); File(this, "world").writeText("maybe current") }
            damage(workspace.pointer())
            val before = workspace.worldFolders()
            workspace.exclusive {
                assertTrue(runCatching { workspace.working() }.exceptionOrNull()!!.message!!.contains("nothing was changed or deleted"))
                assertTrue(runCatching { workspace.ensureWorking {} }.isFailure)
            }
            assertEquals(2, before.size); assertEquals(before, workspace.worldFolders())
            assertEquals("maybe current", File(second, "world").readText())
            workspace.exclusive { workspace.restoreCheckpoint(poc) {} }
            assertArrayEquals(byteArrayOf(1, 2, 3), workspace.database().readBytes())
        }
    }
    @Test fun damagedImportRecordIsRepairedOrReplacedWithoutTouchingTheWorld() {
        val workspace = workspace()
        val record = File(workspace.home, "original/current")
        workspace.exclusive { workspace.database().writeText("months of play") }
        for (damage in listOf<(File) -> Unit>({ it.writeText("") }, { it.delete() })) {
            damage(record)
            workspace.exclusive { assertEquals(listOf("Adventure"), workspace.imports.current()!!.worlds) }
        }
        // Two candidate imports can't be told apart: importing again must work and keep the world.
        File(workspace.home, "original").listFiles()!!.single { it.isDirectory }.copyRecursively(File(workspace.home, "original/22222222-2222-2222-2222-222222222222"))
        record.writeText("")
        val archive = ByteArrayOutputStream().also { workspace.export(workspace.working()!!, it) }.toByteArray()
        workspace.exclusive {
            assertTrue(runCatching { workspace.imports.current() }.isFailure)
            workspace.importRuntime(archive.inputStream(), poc, {}) {}
            assertEquals("months of play", workspace.database().readText())
            assertEquals(1, File(workspace.home, "original").listFiles()!!.count { it.isDirectory })
        }
    }
    @Test fun exportedWorldCanBeEditedAndImportedAgainWithTheReplacedWorldStillRestorable() {
        val workspace = workspace()
        workspace.exclusive {
            workspace.database().writeText("edited on a PC")
            val archive = ByteArrayOutputStream().also { workspace.export(workspace.working()!!, it) }.toByteArray()
            workspace.database().writeText("still on the phone")
            workspace.sessionStarting() // Importing is also a way out of an interrupted session.
            workspace.importRuntime(archive.inputStream(), poc, {}) {}
            assertEquals("edited on a PC", workspace.database().readText())
            assertEquals("edited on a PC", File(workspace.imports.current()!!.runtime, "Adventure/sqlite/items.db").readText())
            assertFalse(workspace.recoveryRequired.exists())
            assertFalse("the replaced world had no confirmed shutdown", workspace.checkpoints().single().confirmed)
            workspace.restoreCheckpoint(poc) {}
            assertEquals("still on the phone", workspace.database().readText())
        }
    }
    @Test fun failedReplacementImportKeepsTheCurrentServerAndWorld() {
        val workspace = workspace()
        workspace.exclusive {
            val before = workspace.imports.current()!!.generation
            workspace.database().writeText("still on the phone")
            assertTrue(runCatching { workspace.importRuntime(zip(mapOf("readme.txt" to byteArrayOf(1))).inputStream(), poc, {}) {} }.isFailure)
            assertEquals(before, workspace.imports.current()!!.generation)
            assertEquals("still on the phone", workspace.database().readText())
        }
    }
    @Test fun worldListFollowsACheckpointFromAnotherImport() {
        val workspace = workspace()
        workspace.exclusive {
            workspace.saveCheckpoint {}
            val adventure = workspace.checkpoints().single()
            val fixtureJar = zip(mapOf("fixture" to byteArrayOf(1)))
            workspace.importRuntime(zip(ManagedRuntimeStore.REQUIRED_JARS.associateWith { fixtureJar } +
                mapOf("lib/a.jar" to fixtureJar, "Creative/wurm.ini" to byteArrayOf(1))).inputStream(), poc, {}) {}
            assertEquals(listOf("Creative"), workspace.worlds())
            workspace.restoreCheckpoint(poc, adventure) {}
            assertEquals(listOf("Adventure"), workspace.worlds())
        }
    }
    @Test fun simultaneousWorkspaceOperationIsRejectedAndLockReleasesAfterFailure() {
        val workspace = workspace()
        workspace.exclusive {
            assertTrue(runCatching { ManagedWorkspace(workspace.home).exclusive { error("must not run") } }.isFailure)
        }
        assertTrue(runCatching { workspace.exclusive { error("operation failed") } }.isFailure)
        assertEquals("released", workspace.exclusive { "released" })
    }
    @Test fun worldAndArgumentBoundariesCannotEscapeTheImportedRuntime() {
        listOf("../Adventure", "/Adventure", "Adventure/../other", "Adventure\n").forEach { world ->
            assertTrue(runCatching { ManagedLaunch(world).validate(listOf(world)) }.isFailure)
        }
        val config = ManagedLaunch("My Adventure", 4096, 3724)
        config.validate(listOf("My Adventure"))
        val args = config.arguments(File("/native"), File("/java"), File("/session/tmp"), File("/work"), File("/helper.jar"), false)
        assertEquals("My Adventure", args.last())
        val cp = args[args.indexOf("-cp") + 1].split(':')
        assertEquals("wurm-arm64-poc.jar", cp.first())
        assertTrue(cp.indexOf("poc-lib/sqlite-jdbc-3.53.2.1.jar") < cp.indexOf("lib/*"))
        assertFalse("-Dwurm.probe.network=true" in args)
        val probe = config.arguments(File("/native"), File("/java"), File("/session/tmp"), File("/work"), File("/helper.jar"), true)
        assertTrue("-Dwurm.probe.network=true" in probe)
        val probeCp = probe[probe.indexOf("-cp") + 1]
        assertFalse("server.jar" in probeCp)
        assertFalse("common.jar" in probeCp)
        val audit = config.auditArguments(File("/native"), File("/java"), File("/session/tmp"), File("/work"), File("/helper.jar"), File("/audit"), ServerTask.CHECK)
        assertEquals(listOf("persistence.StorageAudit", "/work", "/audit", "My Adventure", "check"), audit.takeLast(5))
        assertFalse("-Dwurm.probe.network=true" in audit)
        assertEquals(probeCp, audit[audit.indexOf("-cp") + 1])
        assertFalse("server.ManagedServerMain" in audit)
    }
}
