package com.retraktor.spike

data class MidiMessage(val bytes: ByteArray, val decoded: String) {
    val hex: String
        get() = bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}

/** Stateful MIDI 1.0 byte-stream parser supporting multi-message packets, running status, and SysEx. */
class MidiStreamParser {
    private var runningStatus = 0
    private var inSysEx = false
    private val data = ArrayList<Byte>(4)
    private val sysEx = ArrayList<Byte>(32)

    fun parse(buf: ByteArray, offset: Int, count: Int): List<MidiMessage> {
        val out = ArrayList<MidiMessage>()
        val end = (offset + count).coerceAtMost(buf.size)
        for (i in offset until end) {
            val b = buf[i].toInt() and 0xFF
            when {
                // Real-time messages (0xF8..0xFF) can occur anywhere without affecting running status.
                b >= 0xF8 -> out += MidiMessage(byteArrayOf(b.toByte()), decodeRealtime(b))
                b == 0xF0 -> {
                    inSysEx = true
                    runningStatus = 0
                    data.clear()
                    sysEx.clear()
                    sysEx += b.toByte()
                }
                b == 0xF7 -> {
                    if (inSysEx) {
                        sysEx += b.toByte()
                        out += MidiMessage(sysEx.toByteArray(), "SysEx len=${sysEx.size}")
                        sysEx.clear()
                        inSysEx = false
                    }
                }
                b >= 0x80 -> {
                    if (inSysEx) {
                        out += MidiMessage(sysEx.toByteArray(), "SysEx(unterminated) len=${sysEx.size}")
                        sysEx.clear()
                        inSysEx = false
                    }
                    data.clear()
                    if (b >= 0xF1) {
                        runningStatus = if (expectedDataLen(b) == 0) 0 else b
                        if (expectedDataLen(b) == 0) {
                            out += MidiMessage(byteArrayOf(b.toByte()), decodeMessage(b, 0, 0))
                        }
                    } else {
                        runningStatus = b
                    }
                }
                inSysEx -> {
                    if (sysEx.size < 256) sysEx += b.toByte()
                }
                runningStatus != 0 -> {
                    data += b.toByte()
                    val needed = expectedDataLen(runningStatus)
                    if (data.size >= needed) {
                        val d1 = if (needed >= 1) data[0].toInt() and 0x7F else 0
                        val d2 = if (needed >= 2) data[1].toInt() and 0x7F else 0
                        val raw = when (needed) {
                            1 -> byteArrayOf(runningStatus.toByte(), data[0])
                            else -> byteArrayOf(runningStatus.toByte(), data[0], data[1])
                        }
                        out += MidiMessage(raw, decodeMessage(runningStatus, d1, d2))
                        data.clear()
                        if (runningStatus >= 0xF0) runningStatus = 0
                    }
                }
            }
        }
        return out
    }

    private fun expectedDataLen(status: Int): Int = when (status and 0xF0) {
        0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 2
        0xC0, 0xD0 -> 1
        else -> when (status) {
            0xF1, 0xF3 -> 1
            0xF2 -> 2
            else -> 0
        }
    }

    private fun decodeMessage(status: Int, d1: Int, d2: Int): String {
        val ch = (status and 0x0F) + 1
        return when (status and 0xF0) {
            0x80 -> "NoteOff ch=$ch note=$d1 vel=$d2"
            0x90 -> if (d2 == 0) "NoteOff ch=$ch note=$d1 vel=0" else "NoteOn ch=$ch note=$d1 vel=$d2"
            0xA0 -> "PolyAT ch=$ch note=$d1 val=$d2"
            0xB0 -> "CC ch=$ch cc=$d1 val=$d2"
            0xC0 -> "ProgChg ch=$ch prog=$d1"
            0xD0 -> "ChanAT ch=$ch val=$d1"
            0xE0 -> {
                val raw = (d2 shl 7) or d1
                val signed = raw - 8192
                val signStr = if (signed >= 0) "+$signed" else "$signed"
                "PitchBend ch=$ch val=$raw ($signStr)"
            }
            else -> when (status) {
                0xF1 -> "MTC qf=$d1"
                0xF2 -> "SongPos val=${(d2 shl 7) or d1}"
                0xF3 -> "SongSel song=$d1"
                0xF6 -> "TuneReq"
                else -> "Sys 0x%02X".format(status)
            }
        }
    }

    private fun decodeRealtime(status: Int): String = when (status) {
        0xF8 -> "Clock"
        0xFA -> "Start"
        0xFB -> "Continue"
        0xFC -> "Stop"
        0xFE -> "ActiveSensing"
        0xFF -> "Reset"
        else -> "RT 0x%02X".format(status)
    }
}
