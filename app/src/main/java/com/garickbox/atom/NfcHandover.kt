package com.garickbox.atom

data class NfcHandover(val ssid: String, val passphrase: String, val ip: String) {
    fun toUri(): String = "atom://wfd?ssid=${enc(ssid)}&pwd=${enc(passphrase)}&ip=$ip"
    companion object {
        private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String) = java.net.URLDecoder.decode(s, "UTF-8")
        fun parse(uri: String): NfcHandover? {
            if (!uri.startsWith("atom://wfd?")) return null
            val q = uri.substringAfter("?", "")
            val map = q.split("&").mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
            }.toMap()
            val ssid = map["ssid"]?.let { dec(it) } ?: return null
            val pwd = map["pwd"]?.let { dec(it) } ?: return null
            val ip = map["ip"] ?: return null
            return NfcHandover(ssid, pwd, ip)
        }

        fun encodeNdefUriRecord(uri: String): ByteArray {
            if (uri.isBlank()) return ByteArray(0)
            val ub = uri.toByteArray(Charsets.UTF_8)
            val payloadLen = 1 + ub.size
            if (payloadLen > 851) return ByteArray(0)
            return if (payloadLen <= 255) {
                ByteArray(5 + ub.size).apply {
                    this[0] = 0xD1.toByte()
                    this[1] = 0x01
                    this[2] = payloadLen.toByte()
                    this[3] = 'U'.code.toByte()
                    this[4] = 0x00
                    System.arraycopy(ub, 0, this, 5, ub.size)
                }
            } else {
                ByteArray(8 + ub.size).apply {
                    this[0] = 0xC1.toByte()
                    this[1] = 0x01
                    this[2] = ((payloadLen ushr 24) and 0xFF).toByte()
                    this[3] = ((payloadLen ushr 16) and 0xFF).toByte()
                    this[4] = ((payloadLen ushr 8) and 0xFF).toByte()
                    this[5] = (payloadLen and 0xFF).toByte()
                    this[6] = 'U'.code.toByte()
                    this[7] = 0x00
                    System.arraycopy(ub, 0, this, 8, ub.size)
                }
            }
        }

        fun decodeNdefUriRecord(ndef: ByteArray): String? {
            if (ndef.size < 5) return null
            val hdr = ndef[0].toInt() and 0xFF
            if ((hdr and 0x07) != 0x01) return null
            val isShort = (hdr and 0x10) != 0
            val typeLen = ndef[1].toInt() and 0xFF
            if (typeLen != 1) return null
            val payloadLen: Int
            val hdrSize: Int
            if (isShort) {
                payloadLen = ndef[2].toInt() and 0xFF
                hdrSize = 3
            } else {
                if (ndef.size < 8) return null
                payloadLen = ((ndef[2].toInt() and 0xFF) shl 24) or
                    ((ndef[3].toInt() and 0xFF) shl 16) or
                    ((ndef[4].toInt() and 0xFF) shl 8) or
                    (ndef[5].toInt() and 0xFF)
                hdrSize = 6
            }
            if (payloadLen < 1 || ndef.size < hdrSize + typeLen + payloadLen) return null
            if (ndef[hdrSize] != 'U'.code.toByte()) return null
            val prefixCode = ndef[hdrSize + 1].toInt() and 0xFF
            if (prefixCode != 0x00) return null
            return String(ndef, hdrSize + 2, payloadLen - 1, Charsets.UTF_8)
        }
    }
}

