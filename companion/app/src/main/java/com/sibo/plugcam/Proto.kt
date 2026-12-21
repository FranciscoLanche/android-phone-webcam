package com.sibo.plugcam

import java.io.OutputStream

/**
 * Wire protocol shared with the Plugcam desktop fork (`src-tauri/src/scrcpy/protocol.rs`).
 * It is the same packet layout scrcpy-server uses, so the desktop side needs no new parser.
 */
object Proto {
    const val CODEC_H264: Int = 0x68323634 // "h264"
    const val CODEC_H265: Int = 0x68323635 // "h265"

    private const val FLAG_SESSION: Int = 0x80000000.toInt()
    private const val FLAG_CONFIG: Long = 1L shl 62
    private const val FLAG_KEY_FRAME: Long = 1L shl 61
    private const val PTS_MASK: Long = FLAG_KEY_FRAME - 1

    fun codecId(codec: String): Int = if (codec == "h265" || codec == "hevc") CODEC_H265 else CODEC_H264

    /** 64 bytes of UTF-8 padded with zeros: the device name sent once on the first socket. */
    fun writeDeviceName(out: OutputStream, name: String) {
        val bytes = name.toByteArray(Charsets.UTF_8)
        val buf = ByteArray(64)
        System.arraycopy(bytes, 0, buf, 0, minOf(bytes.size, 64))
        out.write(buf)
    }

    /** Big-endian u32 codec id, sent once at the start of the media stream. */
    fun writeCodecId(out: OutputStream, codec: String) {
        writeU32(out, codecId(codec))
    }

    /** 12-byte session packet: 4-byte flags (0x80000000) + width + height, as scrcpy writes it. */
    fun writeSession(out: OutputStream, width: Int, height: Int) {
        writeU32(out, FLAG_SESSION)
        writeU32(out, width)
        writeU32(out, height)
    }

    /** Config (SPS/PPS) or frame packet: 8-byte flags|pts, 4-byte length, payload. */
    fun writePacket(out: OutputStream, data: ByteArray, ptsUs: Long, keyFrame: Boolean, config: Boolean) {
        var head = ptsUs and PTS_MASK
        if (config) head = head or FLAG_CONFIG
        if (keyFrame) head = head or FLAG_KEY_FRAME
        writeU64(out, head)
        writeU32(out, data.size)
        out.write(data)
    }

    private fun writeU32(out: OutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU64(out: OutputStream, v: Long) {
        for (shift in 56 downTo 0 step 8) {
            out.write(((v ushr shift) and 0xFF).toInt())
        }
    }
}
