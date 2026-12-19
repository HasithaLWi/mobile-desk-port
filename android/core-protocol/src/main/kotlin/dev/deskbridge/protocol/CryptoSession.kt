package dev.deskbridge.protocol

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val HKDF_INFO_UDP_H2C = "deskbridge-v1-udp-h2c".toByteArray(Charsets.UTF_8)
private val HKDF_INFO_UDP_C2H = "deskbridge-v1-udp-c2h".toByteArray(Charsets.UTF_8)
private val HKDF_INFO_SAS = "deskbridge-v1-sas-6digit".toByteArray(Charsets.UTF_8)

enum class SessionRole {
    HOST,
    CLIENT,
}

class DeviceIdentity(private val keyPair: KeyPair) {
    fun publicKeySpkiDer(): ByteArray = keyPair.public.encoded

    fun sign(message: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(keyPair.private)
        sig.update(message)
        return sig.sign()
    }

    companion object {
        fun generate(): DeviceIdentity {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"))
            return DeviceIdentity(gen.generateKeyPair())
        }

        fun verifySpki(spkiDer: ByteArray, message: ByteArray, signatureDer: ByteArray): Boolean {
            val kf = KeyFactory.getInstance("EC")
            val pub = kf.generatePublic(X509EncodedKeySpec(spkiDer))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pub)
            sig.update(message)
            return sig.verify(signatureDer)
        }
    }
}

class EphemeralExchange {
    private val keyPair: KeyPair
    private val sec1Uncompressed: ByteArray

    init {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        keyPair = gen.generateKeyPair()
        sec1Uncompressed = encodeUncompressedPoint(keyPair.public as ECPublicKey)
    }

    fun publicBytes(): ByteArray = sec1Uncompressed.copyOf()

    fun deriveSession(
        peerSec1Uncompressed: ByteArray,
        salt: ByteArray,
        role: SessionRole,
    ): Pair<UdpCipherSession, String> {
        val peerPub = decodeUncompressedPoint(peerSec1Uncompressed)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(peerPub, true)
        val sharedSecret = agreement.generateSecret()
        return deriveKeysFromShared(sharedSecret, salt, role)
    }

    companion object {
        private fun p256Params(): ECParameterSpec {
            val params = AlgorithmParameters.getInstance("EC")
            params.init(ECGenParameterSpec("secp256r1"))
            return params.getParameterSpec(ECParameterSpec::class.java)
        }

        private fun encodeUncompressedPoint(pub: ECPublicKey): ByteArray {
            val x = toFixed32(pub.w.affineX)
            val y = toFixed32(pub.w.affineY)
            return byteArrayOf(0x04) + x + y
        }

        private fun decodeUncompressedPoint(sec1: ByteArray): ECPublicKey {
            require(sec1.size == 65 && sec1[0] == 0x04.toByte()) {
                "Expected 65-byte uncompressed SEC1 P-256 point"
            }
            val x = BigInteger(1, sec1.copyOfRange(1, 33))
            val y = BigInteger(1, sec1.copyOfRange(33, 65))
            val spec = ECPublicKeySpec(ECPoint(x, y), p256Params())
            return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
        }

        private fun toFixed32(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            return when {
                raw.size == 32 -> raw
                raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
                else -> ByteArray(32 - raw.size) + raw
            }
        }
    }
}

fun deriveKeysFromShared(
    sharedSecret: ByteArray,
    salt: ByteArray,
    role: SessionRole,
): Pair<UdpCipherSession, String> {
    val prk = hkdfExtract(salt, sharedSecret)
    val h2cKey = hkdfExpand(prk, HKDF_INFO_UDP_H2C, 32)
    val c2hKey = hkdfExpand(prk, HKDF_INFO_UDP_C2H, 32)
    val sasBytes = hkdfExpand(prk, HKDF_INFO_SAS, 4)
    val numeric = ByteBuffer.wrap(sasBytes).order(ByteOrder.BIG_ENDIAN).int.toUInt() % 1_000_000u
    val sas = numeric.toString().padStart(6, '0')
    val (sendKey, recvKey) = when (role) {
        SessionRole.HOST -> h2cKey to c2hKey
        SessionRole.CLIENT -> c2hKey to h2cKey
    }
    return UdpCipherSession(sendKey, recvKey) to sas
}

fun transcriptHash(parts: List<ByteArray>): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
    for (part in parts) {
        lenBuf.clear()
        lenBuf.putInt(part.size)
        md.update(lenBuf.array())
        md.update(part)
    }
    return md.digest()
}

fun sha256Digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
    mac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
    return mac.doFinal(ikm)
}

private fun hkdfExpand(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(prk, "HmacSHA256"))
    val result = ByteArray(outLen)
    var prev = ByteArray(0)
    var offset = 0
    var counter = 1
    while (offset < outLen) {
        mac.reset()
        mac.update(prev)
        mac.update(info)
        mac.update(counter.toByte())
        prev = mac.doFinal()
        val copyLen = minOf(prev.size, outLen - offset)
        System.arraycopy(prev, 0, result, offset, copyLen)
        offset += copyLen
        counter++
    }
    return result
}

/**
 * Directional AES-256-GCM UDP datagram cipher matching Rust `UdpCipherSession` byte-for-byte.
 */
class UdpCipherSession(sendKey: ByteArray, recvKey: ByteArray) {
    private val sendKeySpec = SecretKeySpec(sendKey, "AES")
    private val recvKeySpec = SecretKeySpec(recvKey, "AES")
    private var sendSeq: ULong = 0u
    private var recvHighestSeq: ULong = 0u
    private var recvWindowMask: ULong = 0u

    init {
        require(sendKey.size == 32 && recvKey.size == 32) { "AES-256 keys must be 32 bytes" }
    }

    @Synchronized
    fun seal(aad: ByteArray, plaintext: ByteArray): ByteArray {
        sendSeq += 1u
        val seq = sendSeq
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sendKeySpec, GCMParameterSpec(128, seqToNonce(seq)))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        val seqBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(seq.toLong()).array()
        return seqBytes + ciphertext
    }

    @Synchronized
    fun open(aad: ByteArray, datagram: ByteArray): ByteArray {
        require(datagram.size >= 8 + 16) { "Datagram too short" }
        val seq = ByteBuffer.wrap(datagram, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long.toULong()
        require(seq > 0u) { "Invalid sequence 0" }
        checkReplay(seq)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, recvKeySpec, GCMParameterSpec(128, seqToNonce(seq)))
        cipher.updateAAD(aad)
        val plaintext = cipher.doFinal(datagram, 8, datagram.size - 8)
        acceptSeq(seq)
        return plaintext
    }

    private fun checkReplay(seq: ULong) {
        if (seq > recvHighestSeq) return
        val delta = (recvHighestSeq - seq).toInt()
        if (delta >= 64 || (recvWindowMask and (1uL shl delta)) != 0uL) {
            throw SecurityException("Replay detected for seq=$seq (highest=$recvHighestSeq)")
        }
    }

    private fun acceptSeq(seq: ULong) {
        if (seq > recvHighestSeq) {
            val shift = (seq - recvHighestSeq).toInt()
            recvWindowMask = if (shift >= 64) 1uL else (recvWindowMask shl shift) or 1uL
            recvHighestSeq = seq
        } else {
            val delta = (recvHighestSeq - seq).toInt()
            recvWindowMask = recvWindowMask or (1uL shl delta)
        }
    }

    private fun seqToNonce(seq: ULong): ByteArray {
        val nonce = ByteArray(12)
        val buf = ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(seq.toLong())
        return nonce
    }
}
