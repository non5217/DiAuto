package com.andrerinas.openheadunit.decoder

/** Expands little-endian mono PCM16 into stereo with silence on the left. */
internal object MonoRightPcm16 {
    fun expand(input: ByteArray, size: Int, output: ByteArray): Int {
        val samples = size / 2
        require(output.size >= samples * 4)
        for (sample in 0 until samples) {
            val source = sample * 2
            val target = sample * 4
            output[target] = 0
            output[target + 1] = 0
            output[target + 2] = input[source]
            output[target + 3] = input[source + 1]
        }
        return samples * 4
    }
}
