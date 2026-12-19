package com.andrerinas.openheadunit.decoder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MonoRightPcm16Test {
    @Test
    fun `mono samples go to right channel and left stays silent`() {
        val input = byteArrayOf(0x34, 0x12, 0xFE.toByte(), 0xFF.toByte())
        val output = ByteArray(8) { 0x55 }

        val written = MonoRightPcm16.expand(input, input.size, output)

        assertEquals(8, written)
        assertArrayEquals(byteArrayOf(0, 0, 0x34, 0x12, 0, 0, 0xFE.toByte(), 0xFF.toByte()), output)
    }

    @Test
    fun `odd trailing byte is not treated as a sample`() {
        val output = ByteArray(4)
        assertEquals(4, MonoRightPcm16.expand(byteArrayOf(1, 2, 3), 3, output))
        assertArrayEquals(byteArrayOf(0, 0, 1, 2), output)
    }
}
