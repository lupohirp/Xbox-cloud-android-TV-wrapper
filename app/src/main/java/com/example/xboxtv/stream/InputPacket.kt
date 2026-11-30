package com.example.xboxtv.stream

import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.math.roundToInt

/** One gamepad snapshot. Axis Y uses Android convention (up = negative); triggers 0..1. */
data class GamepadFrame(
    val index: Int = 0,
    val a: Boolean = false, val b: Boolean = false, val x: Boolean = false, val y: Boolean = false,
    val leftShoulder: Boolean = false, val rightShoulder: Boolean = false,
    val leftThumb: Boolean = false, val rightThumb: Boolean = false,
    val view: Boolean = false, val menu: Boolean = false, val nexus: Boolean = false,
    val dpadUp: Boolean = false, val dpadDown: Boolean = false, val dpadLeft: Boolean = false, val dpadRight: Boolean = false,
    val leftX: Float = 0f, val leftY: Float = 0f, val rightX: Float = 0f, val rightY: Float = 0f,
    val leftTrigger: Float = 0f, val rightTrigger: Float = 0f,
)

/** Binary input report for the `input` data channel (port of XStreaming `webrtc/Packet`). */
object InputPacket {
    private const val CLIENT_METADATA = 8
    private const val GAMEPAD = 2

    private fun now(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0

    private fun header(size: Int, reportType: Int, sequence: Int): ByteBuffer =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(reportType.toShort())
            putInt(sequence)
            putDouble(now())
        }

    fun clientMetadata(sequence: Int, maxTouchPoints: Int = 0): ByteBuffer =
        header(15, CLIENT_METADATA, sequence).apply {
            put(maxTouchPoints.toByte())
            flip()
        }

    fun gamepad(sequence: Int, frames: List<GamepadFrame>): ByteBuffer {
        val size = 14 + 1 + 23 * frames.size
        val buf = header(size, GAMEPAD, sequence)
        buf.put(frames.size.toByte())
        for (f in frames) {
            buf.put(f.index.toByte())
            var mask = 0
            if (f.nexus) mask = mask or 2
            if (f.menu) mask = mask or 4
            if (f.view) mask = mask or 8
            if (f.a) mask = mask or 16
            if (f.b) mask = mask or 32
            if (f.x) mask = mask or 64
            if (f.y) mask = mask or 128
            if (f.dpadUp) mask = mask or 256
            if (f.dpadDown) mask = mask or 512
            if (f.dpadLeft) mask = mask or 1024
            if (f.dpadRight) mask = mask or 2048
            if (f.leftShoulder) mask = mask or 4096
            if (f.rightShoulder) mask = mask or 8192
            if (f.leftThumb) mask = mask or 16384
            if (f.rightThumb) mask = mask or 32768
            buf.putShort(mask.toShort())
            buf.putShort(axis(f.leftX))
            buf.putShort(axis(-f.leftY))
            buf.putShort(axis(f.rightX))
            buf.putShort(axis(-f.rightY))
            buf.putShort(trigger(f.leftTrigger))
            buf.putShort(trigger(f.rightTrigger))
            buf.putInt(physicality(f))
            buf.putInt(0) // virtual physicality
        }
        buf.flip()
        return buf
    }

    private fun axis(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()

    private fun trigger(v: Float): Short = (v.coerceIn(0f, 1f) * 65535f).roundToInt().toShort()

    private fun physicality(f: GamepadFrame): Int {
        var p = 0
        if (f.dpadUp) p = p or 0x1
        if (f.dpadDown) p = p or 0x2
        if (f.dpadLeft) p = p or 0x4
        if (f.dpadRight) p = p or 0x8
        if (f.menu) p = p or 0x10
        if (f.view) p = p or 0x20
        if (f.leftThumb) p = p or 0x40
        if (f.rightThumb) p = p or 0x80
        if (f.leftShoulder) p = p or 0x100
        if (f.rightShoulder) p = p or 0x200
        if (f.nexus) p = p or 0x400
        if (f.a) p = p or 0x1000
        if (f.b) p = p or 0x2000
        if (f.x) p = p or 0x4000
        if (f.y) p = p or 0x8000
        if (f.leftTrigger > 0f) p = p or 0x10000
        if (f.rightTrigger > 0f) p = p or 0x20000
        if (hypot(f.leftX, f.leftY) > 0f) p = p or 0x40000 or 0x80000
        if (hypot(f.rightX, f.rightY) > 0f) p = p or 0x100000 or 0x200000
        return p
    }
}
