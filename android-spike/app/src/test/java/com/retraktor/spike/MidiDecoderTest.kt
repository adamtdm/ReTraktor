package com.retraktor.spike

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MidiDecoderTest {

    @Test
    fun decodesNoteCcPitchBendAndRunningStatus() {
        val parser = MidiStreamParser()
        val packet = byteArrayOf(
            // Note On ch1 note 60 vel 127
            0x90.toByte(), 60, 127,
            // Running status Note On ch1 note 60 vel 0 -> NoteOff
            60, 0,
            // Explicit Note Off ch2 note 36 vel 64
            0x81.toByte(), 36, 64,
            // CC ch3 cc 16 val 65 (jog wheel relative tick)
            0xB2.toByte(), 16, 65,
            // Interleaved real-time Clock
            0xF8.toByte(),
            // Running status CC ch3 cc 16 val 63
            16, 63,
            // Pitch Bend ch1 center (LSB=0, MSB=64 -> 8192 / +0)
            0xE0.toByte(), 0x00, 0x40,
            // Pitch Bend ch1 max (LSB=127, MSB=127 -> 16383 / +8191)
            0xE0.toByte(), 0x7F, 0x7F,
        )

        val msgs = parser.parse(packet, 0, packet.size)
        assertEquals(
            listOf(
                "90 3C 7F | NoteOn ch=1 note=60 vel=127",
                "90 3C 00 | NoteOff ch=1 note=60 vel=0",
                "81 24 40 | NoteOff ch=2 note=36 vel=64",
                "B2 10 41 | CC ch=3 cc=16 val=65",
                "F8 | Clock",
                "B2 10 3F | CC ch=3 cc=16 val=63",
                "E0 00 40 | PitchBend ch=1 val=8192 (+0)",
                "E0 7F 7F | PitchBend ch=1 val=16383 (+8191)",
            ),
            msgs.map { "${it.hex} | ${it.decoded}" }
        )
    }

    @Test
    fun decodesSysExAcrossPackets() {
        val parser = MidiStreamParser()
        val part1 = byteArrayOf(0xF0.toByte(), 0x00, 0x21, 0x09)
        val part2 = byteArrayOf(0x01, 0xF7.toByte())
        assertEquals(emptyList<MidiMessage>(), parser.parse(part1, 0, part1.size))
        val msgs = parser.parse(part2, 0, part2.size)
        assertEquals(1, msgs.size)
        assertEquals("F0 00 21 09 01 F7", msgs[0].hex)
        assertEquals("SysEx len=6", msgs[0].decoded)
    }
}
