package com.laserremote.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 12-Byte Ultra-Low-Latency Binary UDP Packet for 100Hz Laser Pointer Streaming.
 *
 * Packet Layout (Little-Endian, 12 Bytes total):
 * - Byte 0     (1B): Header Magic & Mode (0xA5 = Relative IMU delta, 0xA6 = Absolute Homography coordinate)
 * - Bytes 1..2 (2B): Sequence Number (UInt16, wraps at 65535; TV drops out-of-order packets)
 * - Bytes 3..6 (4B): Float32 X (Delta X in pixels for 0xA5, or Normalized [0.0..1.0] X for 0xA6)
 * - Bytes 7..10(4B): Float32 Y (Delta Y in pixels for 0xA5, or Normalized [0.0..1.0] Y for 0xA6)
 * - Byte 11    (1B): Bitmask Flags:
 *                    Bit 0 (0x01): Clutch Active (Laser beam visible)
 *                    Bit 1 (0x02): Primary Trigger Down (Touch/Drag active)
 *                    Bit 2 (0x04): Click Freeze Triggered (Snap-to-80ms-ago coordinate)
 *                    Bit 3 (0x08): Re-center / Reset Cursor to (960, 540)
 */
object LaserPacketCodec {
    const val PACKET_SIZE = 12
    const val MAGIC_RELATIVE: Byte = 0xA5.toByte()
    const val MAGIC_ABSOLUTE: Byte = 0xA6.toByte()

    const val FLAG_CLUTCH_ACTIVE = 0x01
    const val FLAG_TRIGGER_DOWN  = 0x02
    const val FLAG_CLICK_FREEZE  = 0x04
    const val FLAG_RECENTER      = 0x08

    data class LaserUdpFrame(
        val isAbsolute: Boolean,
        val sequenceNumber: Int,
        val x: Float,
        val y: Float,
        val flags: Int
    ) {
        val isClutchActive: Boolean get() = (flags and FLAG_CLUTCH_ACTIVE) != 0
        val isTriggerDown: Boolean get() = (flags and FLAG_TRIGGER_DOWN) != 0
        val isClickFrozen: Boolean get() = (flags and FLAG_CLICK_FREEZE) != 0
        val isRecenter: Boolean get() = (flags and FLAG_RECENTER) != 0
    }

    fun encode(frame: LaserUdpFrame, targetBuffer: ByteArray = ByteArray(PACKET_SIZE)): ByteArray {
        require(targetBuffer.size >= PACKET_SIZE) { "Buffer must be at least 12 bytes" }
        val buf = ByteBuffer.wrap(targetBuffer, 0, PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(if (frame.isAbsolute) MAGIC_ABSOLUTE else MAGIC_RELATIVE)
        buf.putShort((frame.sequenceNumber and 0xFFFF).toShort())
        buf.putFloat(frame.x)
        buf.putFloat(frame.y)
        buf.put((frame.flags and 0xFF).toByte())
        return targetBuffer
    }

    fun decode(bytes: ByteArray, length: Int = bytes.size): LaserUdpFrame? {
        if (length < PACKET_SIZE) return null
        val buf = ByteBuffer.wrap(bytes, 0, PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.get()
        if (magic != MAGIC_RELATIVE && magic != MAGIC_ABSOLUTE) return null
        val seq = buf.short.toInt() and 0xFFFF
        val x = buf.float
        val y = buf.float
        val flags = buf.get().toInt() and 0xFF
        return LaserUdpFrame(
            isAbsolute = (magic == MAGIC_ABSOLUTE),
            sequenceNumber = seq,
            x = x,
            y = y,
            flags = flags
        )
    }

    fun isSequenceNewer(newSeq: Int, lastSeq: Int): Boolean {
        if (lastSeq < 0) return true
        val diff = (newSeq - lastSeq) and 0xFFFF
        return diff in 1..32767
    }
}
