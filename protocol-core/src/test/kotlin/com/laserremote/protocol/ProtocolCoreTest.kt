package com.laserremote.protocol

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProtocolCoreTest {

    @Test
    fun `test 12-byte UDP packet encode and decode roundtrip`() {
        val original = LaserPacketCodec.LaserUdpFrame(
            isAbsolute = false,
            sequenceNumber = 48123,
            x = -14.75f,
            y = 8.25f,
            flags = LaserPacketCodec.FLAG_CLUTCH_ACTIVE or LaserPacketCodec.FLAG_CLICK_FREEZE
        )
        val encoded = LaserPacketCodec.encode(original)
        assertEquals(12, encoded.size)

        val decoded = LaserPacketCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(original.isAbsolute, decoded.isAbsolute)
        assertEquals(original.sequenceNumber, decoded.sequenceNumber)
        assertEquals(original.x, decoded.x, 1e-4f)
        assertEquals(original.y, decoded.y, 1e-4f)
        assertTrue(decoded.isClutchActive)
        assertTrue(decoded.isClickFrozen)
    }

    @Test
    fun `test 1 Euro filter attenuates high frequency tremor while tracking fast flick`() {
        val filter = OneEuroFilter(minCutoff = 1.0, beta = 0.05)
        var tNs = 0L
        val dtNs = 10_000_000L // 100Hz (10ms per sample)

        var maxTremorOutput = 0.0
        for (i in 0 until 50) {
            tNs += dtNs
            val noisy = if (i % 2 == 0) 0.15 else -0.15
            val out = filter.filter(noisy, tNs)
            if (i > 10) maxTremorOutput = maxOf(maxTremorOutput, abs(out))
        }
        assertTrue(maxTremorOutput < 0.08, "1 Euro filter should suppress stationary hand tremor (was $maxTremorOutput)")

        // Fast wrist flick to 15.0 over two 10ms samples (20ms total)
        tNs += dtNs
        val flickFrame1 = filter.filter(15.0, tNs)
        tNs += dtNs
        val flickFrame2 = filter.filter(15.0, tNs)
        assertTrue(flickFrame1 > 2.5, "1 Euro filter should jump immediately on frame 1 (was $flickFrame1)")
        assertTrue(flickFrame2 > 6.0, "1 Euro filter should converge rapidly by frame 2 (was $flickFrame2)")
    }

    @Test
    fun `test 80ms click freeze buffer recovers pre-dip coordinate`() {
        val buffer = ClickFreezeBuffer(capacity = 32, lookbackMs = 80L)
        for (t in 0L..120L step 10L) {
            buffer.record(500f, 300f, t)
        }
        buffer.record(501f, 312f, 130L)
        buffer.record(502f, 328f, 140L)
        buffer.record(504f, 340f, 160L)
        buffer.record(505f, 348f, 180L)

        val frozen = buffer.getFrozenCoordinate(180L)
        assertNotNull(frozen)
        assertEquals(500f, frozen.x, 0.1f)
        assertEquals(300f, frozen.y, 0.1f)
    }
}
