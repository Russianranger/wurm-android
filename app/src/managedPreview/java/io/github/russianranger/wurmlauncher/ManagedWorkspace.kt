package io.github.russianranger.wurmlauncher

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** All callers hold exclusive() while copying/exporting, and serialize child launches. */
class ManagedWorkspace(val home: File) {
    /** The world as it was just before one server start. [confirmed] means the session before it
     * ended with a normal shutdown, rather than being kept after an interruption. */
    data class Checkpoint(val file: File, val sequence: Int, val savedAt: Instant, val confirmed: Boolean)

    val imports = ManagedRuntimeStore(File(home, "original"))
    val lockFile get() = File(home, "server.lock")
    val recoveryRequired get() = File(home, "recovery-required")
    /** Present from keeping an interrupted world until its next normal shutdown. */
    val unconfirmed get() = File(home, "world-unconfirmed")
    val auditDirectory get() = File(home, "storage-audit")
    val auditReport get() = File(auditDirectory, "report.txt")
    val worldReport get() = File(home, "world-report.txt")

    fun storageReport(): String = if (auditReport.isFile) auditReport.readText() else "No storage audit completed yet."

    fun <T> exclusive(action: () -> T): T {
        check(home.isDirectory || home.mkdirs())
        RandomAccessFile(lockFile, "rw").channel.use { channel ->
            val lock = channel.tryLock() ?: error("A server still owns this workspace. Wait for it to stop.")
            lock.use {
                repairPointers()
                // Recover storage left by process death before atomic publication. A finished world
                // copy is only a leftover when another one is known to be the selected world.
                val selected = runCatching { working() }.getOrNull()?.name
                home.listFiles().orEmpty().filter { file ->
                    file.name.matches(STAGING) || (selected != null && file.name != selected && file.name.matches(WORK))
                }.forEach { it.deleteRecursively() }
                return action()
            }
        }
    }

    private fun copies() = home.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(WORK) }

    /** Call under the workspace lock. Selects the import and world again if a power cut lost their pointer. */
    fun repairPointers() {
        imports.repairPointer()
        DurableFiles.repairPointer(File(home, "working"), copies())
    }

    fun working(): File? {
        val pointer = File(home, "working")
        if (!pointer.isFile && copies().size < 2) return null
        val name = if (pointer.isFile) pointer.readText().trim() else ""
        val root = File(home, name)
        check(name.matches(WORK) && root.isDirectory) {
            "The working world could not be identified, so nothing was changed or deleted. Restore a checkpoint or the original import."
        }
        return root
    }

    /** The import's worlds that this working copy still has; its own if it came from another import. */
    fun worlds(): List<String> {
        val imported = imports.current()?.worlds.orEmpty()
        val root = working() ?: return imported
        return imported.filter { File(root, it).isDirectory }.ifEmpty { ManagedRuntimeStore.worldsIn(root) }
    }

    fun ensureWorking(progress: (String) -> Unit): File = working() ?: restoreOriginal(progress)

    /** Publish a complete independent copy; failure leaves the old working pointer intact. */
    fun restoreOriginal(progress: (String) -> Unit): File {
        val original = requireNotNull(imports.current()) { "Import your stopped runtime ZIP first." }
        return replaceWorking(original, true, progress)
    }

    /** Newest first. Versions before 0.11 kept a single before-start.zip. */
    fun checkpoints(): List<Checkpoint> = home.listFiles().orEmpty().filter { it.isFile }.mapNotNull { file ->
        if (file.name == LEGACY_CHECKPOINT) Checkpoint(file, 0, Instant.ofEpochMilli(file.lastModified()), true)
        else CHECKPOINT.matchEntire(file.name)?.destructured?.let { (sequence, time, state) ->
            runCatching { Checkpoint(file, sequence.toInt(), CHECKPOINT_TIME.parse(time, Instant::from), state == "confirmed") }.getOrNull()
        }
    }.sortedByDescending { it.sequence }

    /** Enough to undo the last start and to return to the last normal shutdown. */
    fun backupCheckpoints(): List<Checkpoint> = checkpoints().let { all ->
        listOfNotNull(all.firstOrNull(), all.firstOrNull { it.confirmed }).distinct()
    }

    fun restoreCheckpoint(poc: ByteArray, selected: Checkpoint? = null, progress: (String) -> Unit): File {
        val checkpoint = checkNotNull(selected ?: checkpoints().firstOrNull()) { "No checkpoint exists yet. Each server start saves one." }
        check(checkpoint.file.isFile) { "That checkpoint is no longer available." }
        val stage = File(home, "restore-${UUID.randomUUID()}")
        try {
            val restored = checkpoint.file.inputStream().use { ManagedRuntimeStore(stage).importZip(it, poc, progress) }
            return replaceWorking(restored, checkpoint.confirmed, progress)
        } finally { stage.deleteRecursively() }
    }

    /** A first import never touches a world that already exists. Importing over an active import
     * replaces the world too, after saving the current one as a checkpoint. */
    fun importRuntime(input: InputStream, poc: ByteArray, prepare: (File) -> Unit, progress: (String) -> Unit): File {
        val replacing = runCatching { imports.current() }.getOrNull() != null
        if (replacing && runCatching { working() }.getOrNull() != null) saveCheckpoint(progress)
        imports.importPreparedZip(input, poc, prepare, progress)
        return if (replacing) restoreOriginal(progress) else ensureWorking(progress)
    }

    private fun replaceWorking(original: ManagedRuntimeStore.Installed, confirmed: Boolean, progress: (String) -> Unit): File {
        val name = "work-${UUID.randomUUID()}"
        val stage = File(home, "$name.pending")
        val target = File(home, name)
        // Replacing a world is also the way out when the current one can't be identified.
        val old = runCatching { working() }.getOrNull()
        var committed = false
        try {
            check(stage.mkdirs())
            var bytes = 0L
            var next = 0L
            visit(original.runtime) { source, relative ->
                val dest = File(stage, relative)
                if (source.isDirectory) check(dest.mkdirs() || dest.isDirectory) else {
                    check(home.usableSpace > source.length() + RESERVE) { "Not enough space for a protected working copy." }
                    val digest = MessageDigest.getInstance("SHA-256")
                    source.inputStream().use { input -> dest.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            interrupted()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n); digest.update(buffer, 0, n); bytes += n
                        }
                    } }
                    original.jarHashes[relative]?.let { expected ->
                        check(digest.digest().joinToString("") { "%02x".format(it) } == expected) {
                            "Original JAR changed: $relative. Working copy was not replaced."
                        }
                    }
                    if (bytes >= next) { progress("Preparing working copy: ${bytes / 1024 / 1024} MiB"); next = bytes + 16L * 1024 * 1024 }
                }
            }
            progress("Saving working copy to storage…")
            DurableFiles.syncTree(stage) // The tree it replaces is deleted below.
            DurableFiles.publish(stage, target)
            DurableFiles.write(File(home, "working"), name)
            committed = true
            markUnconfirmed(!confirmed)
            DurableFiles.delete(recoveryRequired)
            // Only our previous generated tree is removed, after publication.
            runCatching { old?.deleteRecursively() }
            return target
        } finally {
            stage.deleteRecursively()
            if (!committed) target.deleteRecursively()
        }
    }

    fun saveCheckpoint(progress: (String) -> Unit) {
        val root = requireNotNull(working()) { "No working copy yet." }
        var size = 0L
        visit(root) { file, _ -> if (file.isFile) size += file.length() }
        // Free space from older generations, never from the last one known to follow a normal shutdown.
        val existing = checkpoints()
        val protected = existing.firstOrNull { it.confirmed } ?: existing.firstOrNull()
        for (old in existing.filter { it != protected }.reversed()) {
            if (home.usableSpace > size + RESERVE) break
            if (old.file.delete()) progress("Removed an older checkpoint to make space.")
        }
        check(home.usableSpace > size + RESERVE) { "Free more space for the before-start checkpoint ($size bytes plus reserve)." }
        val pending = File(home, "checkpoint.pending")
        try {
            pending.outputStream().use { export(root, it, progress) }
            DurableFiles.sync(pending) // It must outlive a power cut in the session it protects.
            val state = if (unconfirmed.exists() || recoveryRequired.exists()) "kept" else "confirmed"
            val sequence = ((existing.firstOrNull()?.sequence ?: 0) + 1).toString().padStart(6, '0')
            DurableFiles.publish(pending, File(home, "checkpoint-$sequence-${CHECKPOINT_TIME.format(Instant.now())}-$state.zip"))
            val all = checkpoints()
            val keep = (all.take(KEEP_CHECKPOINTS) + listOfNotNull(all.firstOrNull { it.confirmed })).distinct()
            all.filter { it !in keep }.forEach { it.file.delete() }
            progress("Before-start checkpoint complete; ${keep.size} available. Original import is also retained.")
        } finally { pending.delete() }
    }

    /** World files a normal session never empties, compared with the checkpoint taken before it.
     * Catches files a power cut truncated, which no database check would notice. */
    fun filesLostSince(checkpoint: Checkpoint): List<String> {
        val root = requireNotNull(working()) { "No working copy yet." }
        val worlds = worlds()
        return ZipFile(checkpoint.file).use { zip ->
            zip.entries().asSequence().filter { !it.isDirectory && it.size > 0 }.filter { entry ->
                val file = File(root, entry.name)
                when {
                    // Wurm rewrites its map layers in place; their size never changes.
                    file.extension.equals("map", true) && entry.name.substringBefore('/') in worlds -> file.length() != entry.size
                    file.extension.equals("jar", true) || file.name == "wurm.ini" || file.name.matches(GAME_DATABASE) -> file.length() == 0L
                    else -> false
                }
            }.map { it.name }.toList()
        }
    }

    /** Only after every check of the interrupted world has passed. The earlier checkpoints stay. */
    fun keepCurrentWorld() {
        checkNotNull(working()) { "No working copy yet." }
        markUnconfirmed(true)
        DurableFiles.delete(recoveryRequired)
    }

    /** Before the server can write: the world is unconfirmed until sessionEnded(). */
    fun sessionStarting() = DurableFiles.write(recoveryRequired,
        "Wurm may have opened this working world. Clear only after requested normal exit, a passed world check or a successful restore.\n")

    fun sessionEnded() {
        markUnconfirmed(false)
        DurableFiles.delete(recoveryRequired)
    }

    private fun markUnconfirmed(value: Boolean) {
        if (value) DurableFiles.write(unconfirmed, "Kept after an interrupted session; no normal shutdown since.\n")
        else DurableFiles.delete(unconfirmed)
    }

    fun export(root: File, output: OutputStream, progress: (String) -> Unit = {}) {
        var count = 0
        ZipOutputStream(output.buffered()).use { zip ->
            visit(root) { file, relative ->
                zip.putNextEntry(ZipEntry(relative + if (file.isDirectory) "/" else ""))
                if (file.isFile) file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) { interrupted(); val n = input.read(buffer); if (n < 0) break; zip.write(buffer, 0, n) }
                }
                zip.closeEntry()
                if (++count % 500 == 0) progress("Archiving $count entries…")
            }
        }
    }

    private fun visit(root: File, action: (File, String) -> Unit) {
        require(!Files.isSymbolicLink(root.toPath()) && root.isDirectory)
        fun walk(dir: File) {
            for (file in requireNotNull(dir.listFiles()) { "Cannot read ${dir.name}" }.sortedBy { it.name }) {
                interrupted()
                require(!Files.isSymbolicLink(file.toPath())) { "Refusing a symbolic link in runtime: ${file.name}" }
                require(file.isFile || file.isDirectory) { "Unsupported runtime entry: ${file.name}" }
                action(file, file.relativeTo(root).invariantSeparatorsPath)
                if (file.isDirectory) walk(file)
            }
        }
        walk(root)
    }

    private fun interrupted() { if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled") }
    companion object {
        const val KEEP_CHECKPOINTS = 3
        private const val RESERVE = 128L * 1024 * 1024
        private const val LEGACY_CHECKPOINT = "before-start.zip"
        private val WORK = Regex("work-[a-f0-9-]{36}")
        private val STAGING = Regex("work-[a-f0-9-]{36}\\.pending|restore-[a-f0-9-]{36}|(?:before-start|checkpoint)\\.pending")
        private val CHECKPOINT = Regex("checkpoint-(\\d{6,9})-(\\d{8}T\\d{6}Z)-(confirmed|kept)\\.zip")
        private val CHECKPOINT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)
        private val GAME_DATABASE = Regex("wurm[a-z]+\\.db")
    }
}
