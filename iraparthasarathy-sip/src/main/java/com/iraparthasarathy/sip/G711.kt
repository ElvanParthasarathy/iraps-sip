package com.iraparthasarathy.sip

/**
 * Standard ITU-T G.711 A-law (PCMA, PT=8) and mu-law (PCMU, PT=0) codec.
 */
object G711 {
    private val aLawDecode = ShortArray(256) { i -> decodeALawByte(i.toByte()) }
    private val uLawDecode = ShortArray(256) { i -> decodeULawByte(i.toByte()) }

    fun encodeALaw(sample: Short): Byte {
        var pcm = sample.toInt()
        val sign = if (pcm >= 0) {
            0xD5
        } else {
            pcm = -pcm - 1
            0x55
        }
        if (pcm > 32767) pcm = 32767
        val encoded = if (pcm >= 256) {
            var exp = 7
            var expMask = 0x4000
            while (exp > 1 && (pcm and expMask) == 0) {
                exp--
                expMask = expMask shr 1
            }
            val mantissa = (pcm shr (exp + 3)) and 0x0F
            (exp shl 4) or mantissa
        } else {
            pcm shr 4
        }
        return (encoded xor sign).toByte()
    }

    fun decodeALaw(value: Byte): Short = aLawDecode[value.toInt() and 0xFF]

    fun encodeULaw(sample: Short): Byte {
        var pcm = sample.toInt()
        val mask = if (pcm < 0) {
            pcm = -pcm
            0x7F
        } else {
            0xFF
        }
        if (pcm > 32635) pcm = 32635
        pcm += 0x84
        var exp = 7
        var expMask = 0x4000
        while (exp > 0 && (pcm and expMask) == 0) {
            exp--
            expMask = expMask shr 1
        }
        val mantissa = (pcm shr (exp + 3)) and 0x0F
        return (((exp shl 4) or mantissa) xor mask).toByte()
    }

    fun decodeULaw(value: Byte): Short = uLawDecode[value.toInt() and 0xFF]

    private fun decodeALawByte(value: Byte): Short {
        var a = value.toInt() xor 0x55
        val sign = a and 0x80
        a = a and 0x7F
        val exp = (a and 0x70) shr 4
        var data = ((a and 0x0F) shl 4) + 8
        if (exp > 0) {
            data += 0x100
            if (exp > 1) data = data shl (exp - 1)
        }
        return (if (sign != 0) data else -data).toShort()
    }

    private fun decodeULawByte(value: Byte): Short {
        val u = value.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exp = (u and 0x70) shr 4
        val mant = u and 0x0F
        var data = ((mant shl 3) + 0x84) shl exp
        data -= 0x84
        return (if (sign != 0) -data else data).toShort()
    }
}
