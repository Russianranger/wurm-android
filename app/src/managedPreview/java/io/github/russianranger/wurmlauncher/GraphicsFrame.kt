package io.github.russianranger.wurmlauncher

import java.io.DataInputStream
import java.io.File

/** Reads the bounded atomic frame format produced by the OpenJDK child. */
data class GraphicsFrame(val width: Int, val height: Int, val sequence: Int, val argb: IntArray, val pointer: Pointer? = null,
                         val rawRgba: ByteArray? = null) {
    data class Pointer(val x: Int, val y: Int, val visible: Boolean, val applied: Int)
    /** Opaque, top-left pixels for platforms that cannot directly copy RGBA bytes. */
    fun decodedArgb(destination: IntArray? = null): IntArray {
        val raw = rawRgba ?: return argb
        val pixels = destination ?: IntArray(width * height)
        require(pixels.size >= width * height)
        for (i in 0 until width * height) {
            val k = ((height - 1 - i / width) * width + i % width) * 4
            pixels[i] = (0xff shl 24) or ((raw[k].toInt() and 255) shl 16) or
                ((raw[k+1].toInt() and 255) shl 8) or (raw[k+2].toInt() and 255)
        }
        return pixels
    }
    companion object {
        const val MAGIC = 0x57554746
        fun read(file: File): GraphicsFrame = requireNotNull(readNewer(file, 0))
        /** Sequence is authoritative. Android 13 File.lastModified() drops sub-second precision. */
        fun readNewer(file: File, afterSequence: Int): GraphicsFrame? = readNewer(file, afterSequence, null)
        internal fun readNewer(file: File, afterSequence: Int, storage: FrameBuffers.Storage?): GraphicsFrame? = DataInputStream(file.inputStream().buffered()).use { input ->
            require(afterSequence >= 0) { "Invalid prior frame sequence" }
            require(input.readInt() == MAGIC) { "Unknown graphics frame magic" }
            val version = input.readInt()
            require(version in 1..3) { "Unknown graphics frame format" }
            val width = input.readInt(); val height = input.readInt(); val sequence = input.readInt()
            require(width in 16..1280 && height in 16..1024 && sequence > 0) { "Invalid graphics frame bounds" }
            // Read header and pixels from the same open file, even across atomic replacement.
            // Skip duplicate payload allocation/copy without consulting mtime or file size.
            if (sequence <= afterSequence) return@use null
            val pointer = if (version >= 2) {
                val x = input.readInt(); val y = input.readInt(); val visible = input.readInt(); val applied = input.readInt()
                require(x in 0 until width && y in 0 until height && visible in 0..1 && applied >= 0) { "Invalid pointer metadata" }
                Pointer(x, y, visible == 1, applied)
            } else null
            val size = width * height
            val bytes = storage?.bytes(size * 4) ?: ByteArray(size * 4)
            input.readFully(bytes, 0, size * 4)
            val pixels = if (version == 3) EMPTY_PIXELS else (storage?.ints(size) ?: IntArray(size)).also {
                java.nio.ByteBuffer.wrap(bytes, 0, size * 4).asIntBuffer().get(it, 0, size)
            }
            require(input.read() == -1) { "Trailing graphics frame bytes" }
            GraphicsFrame(width, height, sequence, pixels, pointer, if (version == 3) bytes else null)
        }
        private val EMPTY_PIXELS = IntArray(0)
    }
}
