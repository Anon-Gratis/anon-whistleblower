package gratis.anon.whistle

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal little-endian PCM WAV encoder. Header is written first with
 * placeholder length fields; close() seeks back and patches RIFF/data sizes.
 *
 * Mono 16-bit PCM only — matches our recording config.
 */
class WavWriter(file: File, private val sampleRate: Int) : AutoCloseable {

    private val raf = java.io.RandomAccessFile(file, "rw")
    private var dataBytes = 0L

    init {
        raf.write("RIFF".toByteArray())
        raf.write(intLE(0))                  // file size - 8 (patched at close)
        raf.write("WAVE".toByteArray())
        raf.write("fmt ".toByteArray())
        raf.write(intLE(16))
        raf.write(shortLE(1))                // PCM
        raf.write(shortLE(1))                // mono
        raf.write(intLE(sampleRate))
        raf.write(intLE(sampleRate * 2))     // byte rate (16-bit mono)
        raf.write(shortLE(2))                // block align
        raf.write(shortLE(16))               // bits per sample
        raf.write("data".toByteArray())
        raf.write(intLE(0))                  // data size (patched at close)
    }

    fun writeShorts(buf: ShortArray, count: Int) {
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bb.putShort(buf[i])
        raf.write(bb.array())
        dataBytes += count * 2L
    }

    override fun close() {
        raf.seek(4)
        raf.write(intLE((36 + dataBytes).toInt()))
        raf.seek(40)
        raf.write(intLE(dataBytes.toInt()))
        raf.close()
    }

    private fun intLE(v: Int) = ByteBuffer.allocate(4)
        .order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun shortLE(v: Int) = ByteBuffer.allocate(2)
        .order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}
