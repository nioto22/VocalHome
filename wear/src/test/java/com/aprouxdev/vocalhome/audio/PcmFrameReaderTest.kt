package com.aprouxdev.vocalhome.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PcmFrameReaderTest {

    /**
     * A fake AudioRecord: serves [total] bytes whose value is their position (mod 256), at most
     * [chunk] bytes per read, then keeps "running" false or returns [endResult].
     */
    private class FakeSource(
        private val total: Int,
        private val chunk: Int = Int.MAX_VALUE,
        private val endResult: Int? = null,
        private val throwAtEnd: Exception? = null,
        var running: Boolean = true,
        private val stopWhenDrained: Boolean = true,
    ) {
        var position = 0
            private set

        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= total) {
                throwAtEnd?.let { throw it }
                endResult?.let { return it }
                if (stopWhenDrained) running = false
                return 0
            }
            val n = minOf(length, chunk, total - position)
            for (i in 0 until n) buffer[offset + i] = (position + i).toByte()
            position += n
            return n
        }
    }

    private class Sink {
        val frames = mutableListOf<ByteArray>()
        val errors = mutableListOf<Throwable>()
    }

    private fun run(source: FakeSource, frameSize: Int = 3200): Sink {
        val sink = Sink()
        readPcmFrames(
            frameSizeBytes = frameSize,
            isRunning = { source.running },
            read = source::read,
            onFrame = { sink.frames += it },
            onError = { sink.errors += it },
        )
        return sink
    }

    private fun expectedBytes(from: Int, size: Int) = ByteArray(size) { (from + it).toByte() }

    @Test
    fun fullFrames_areDistinctArraysWithTheirOwnContent() {
        val sink = run(FakeSource(total = 3 * 3200))

        assertEquals(3, sink.frames.size)
        assertNotSame(sink.frames[0], sink.frames[1])
        assertNotSame(sink.frames[1], sink.frames[2])
        for (i in 0 until 3) assertArrayEquals(expectedBytes(i * 3200, 3200), sink.frames[i])
        assertTrue(sink.errors.isEmpty())
    }

    @Test
    fun shortReads_areStitchedIntoFullFrames() {
        val sink = run(FakeSource(total = 2 * 3200, chunk = 1000))

        assertEquals(listOf(3200, 3200), sink.frames.map { it.size })
        assertArrayEquals(expectedBytes(0, 3200), sink.frames[0])
        assertArrayEquals(expectedBytes(3200, 3200), sink.frames[1])
    }

    @Test
    fun tail_isDeliveredRoundedDownToAnEvenSize() {
        val sink = run(FakeSource(total = 3200 + 1001, chunk = 700))

        assertEquals(listOf(3200, 1000), sink.frames.map { it.size })
        assertArrayEquals(expectedBytes(3200, 1000), sink.frames[1])
    }

    @Test
    fun singleByteTail_isNotDelivered() {
        val sink = run(FakeSource(total = 3200 + 1))

        assertEquals(listOf(3200), sink.frames.map { it.size })
    }

    @Test
    fun negativeReadWhileRunning_reportsOnce_andNoTailFollows() {
        val source = FakeSource(total = 3200 + 1000, endResult = -3, stopWhenDrained = false)
        val sink = run(source)

        assertEquals(listOf(3200), sink.frames.map { it.size })
        assertEquals(1, sink.errors.size)
        val error = sink.errors.single() as AudioCaptureException
        assertEquals("read=-3", error.message)
    }

    @Test
    fun negativeReadAfterStop_isNotAnError_andTheTailIsKept() {
        val source = FakeSource(total = 3200 + 1000, endResult = -3, stopWhenDrained = false)
        val sink = Sink()
        readPcmFrames(
            frameSizeBytes = 3200,
            isRunning = { source.running },
            read = { buffer, offset, length ->
                val n = source.read(buffer, offset, length)
                // AudioRecord.stop() from another thread makes the pending read return an error.
                if (n < 0) source.running = false
                n
            },
            onFrame = { sink.frames += it },
            onError = { sink.errors += it },
        )

        assertTrue(sink.errors.isEmpty())
        assertEquals(listOf(3200, 1000), sink.frames.map { it.size })
    }

    @Test
    fun exceptionWhileRunning_isReported_andNoTailFollows() {
        val failure = IOException("dead")
        val sink = run(FakeSource(total = 3200 + 1000, throwAtEnd = failure, stopWhenDrained = false))

        assertEquals(listOf(3200), sink.frames.map { it.size })
        assertEquals(listOf<Throwable>(failure), sink.errors)
    }
}
