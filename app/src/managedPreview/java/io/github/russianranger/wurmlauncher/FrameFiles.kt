package io.github.russianranger.wurmlauncher

import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** The names one session's frames appear under. The window child rotates through ROTATION names
 * (FrameFile.RawWriter); the separate graphics diagnostic replaces the plain [base] file. */
class FrameFiles(private val base: File) {
    private val rotated = List(ROTATION) { File(base.path + ".$it") }
    private val all = rotated + base
    fun exists() = all.any { it.isFile }

    /** Highest sequence above [after]. An unreadable file matters only when nothing else is there. */
    fun newest(after: Int = 0): File? {
        var best: File? = null
        var bestSequence = after
        var unreadable: File? = null
        var readable = false
        for (file in all) {
            val sequence = try { sequence(file) } catch (_: IOException) {
                // Between removal and replacement of the oldest name there is simply no file.
                if (file.isFile) unreadable = file
                continue
            }
            readable = true
            if (sequence > bestSequence) { best = file; bestSequence = sequence }
        }
        return best ?: unreadable?.takeIf { !readable }
    }

    fun clear() {
        all.forEach { it.delete() }
        File(base.path + ".pending").delete()
    }

    private fun sequence(file: File): Int = FileInputStream(file).use { input ->
        val header = ByteArray(20)
        var size = 0
        while (size < header.size) {
            val count = input.read(header, size, header.size - size)
            if (count < 0) throw IOException("Truncated graphics frame header")
            size += count
        }
        fun int(at: Int) = (header[at].toInt() and 255 shl 24) or (header[at + 1].toInt() and 255 shl 16) or
            (header[at + 2].toInt() and 255 shl 8) or (header[at + 3].toInt() and 255)
        if (int(0) != GraphicsFrame.MAGIC || int(16) < 1) throw IOException("Invalid graphics frame header")
        int(16)
    }

    companion object { const val ROTATION = 3 }
}
