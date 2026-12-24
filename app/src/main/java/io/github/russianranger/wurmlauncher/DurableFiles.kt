package io.github.russianranger.wurmlauncher

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption

/** Write ordering for the files that select or protect a world.
 * A rename can survive a power cut that the renamed file's own bytes do not, which leaves
 * an empty pointer. Sync the bytes first, then publish, then sync the directory entry. */
object DurableFiles {
    fun write(target: File, text: String) = write(target, text.toByteArray())
    fun write(target: File, bytes: ByteArray) {
        val pending = File(target.parentFile, target.name + ".pending")
        try {
            FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
            publish(pending, target)
        } finally { pending.delete() }
    }

    /** The source must already be synced. */
    fun publish(pending: File, target: File) {
        Files.move(pending.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        syncDirectory(target.parentFile!!)
    }

    fun delete(target: File) { if (target.delete()) syncDirectory(target.parentFile!!) }

    fun sync(file: File) = FileInputStream(file).use { it.fd.sync() }

    /** Best effort: the rename is already ordered after the file's own bytes. */
    fun syncDirectory(directory: File) {
        try { FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        catch (_: IOException) { }
    }

    /** Persist a complete new tree before anything may delete the tree it replaces. */
    fun syncTree(root: File) = root.walkBottomUp().forEach { file ->
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
        if (file.isDirectory) syncDirectory(file) else sync(file)
    }

    /** Earlier versions did not sync pointers. An empty or missing one still has a single
     * possible meaning when exactly one complete directory exists. Call under the owner's lock. */
    fun repairPointer(pointer: File, candidates: List<File>): Boolean {
        val selected = pointer.takeIf { it.isFile }?.let { runCatching { it.readText().trim() }.getOrNull() }
        if (candidates.any { it.name == selected }) return false
        val only = candidates.singleOrNull() ?: return false
        write(pointer, only.name)
        return true
    }
}
