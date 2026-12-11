package com.anectico.sdk

import java.security.SecureRandom
import java.util.UUID

internal object Ids {
    private val random = SecureRandom()

    fun uuid(): String = UUID.randomUUID().toString()

    fun errorId(): String = UUID.randomUUID().toString().replace("-", "")

    fun traceId(): String = randomHex(16)

    fun spanId(): String = randomHex(8)

    private fun randomHex(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        random.nextBytes(bytes)
        val sb = StringBuilder(numBytes * 2)
        for (b in bytes) {
            sb.append(HEX[(b.toInt() ushr 4) and 0xF])
            sb.append(HEX[b.toInt() and 0xF])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
