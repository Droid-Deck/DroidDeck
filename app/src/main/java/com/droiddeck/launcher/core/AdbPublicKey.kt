package com.droiddeck.launcher.core

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The adb_keys line adbd trusts for an RSA key: AOSP's android_pubkey_encode layout (word count, -1/n mod 2^32,
 * the modulus and R^2 mod n as little-endian words, the exponent), base64, then a name.
 */
object AdbPublicKey {
    fun line(privateKeyPem: ByteArray, name: String): String {
        val body = String(privateKeyPem, Charsets.US_ASCII).lineSequence().filter { !it.startsWith("-----") }.joinToString("").trim()
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(body))) as RSAPrivateCrtKey
        return Base64.getEncoder().encodeToString(encode(key.modulus, key.publicExponent)) + " " + name
    }

    internal fun encode(modulus: BigInteger, exponent: BigInteger): ByteArray {
        val words = (modulus.bitLength() + 31) / 32
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32.subtract(modulus.mod(r32).modInverse(r32)).mod(r32)
        val rr = BigInteger.ONE.shiftLeft(32 * words * 2).mod(modulus)
        return ByteBuffer.allocate(4 + 4 + words * 8 + 4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(words).putInt(n0inv.toInt())
            .put(littleEndian(modulus, words * 4)).put(littleEndian(rr, words * 4))
            .putInt(exponent.toInt())
            .array()
    }

    private fun littleEndian(value: BigInteger, size: Int): ByteArray {
        val big = value.toByteArray()
        return ByteArray(size) { i -> big.getOrNull(big.size - 1 - i) ?: 0.toByte() }
    }
}
