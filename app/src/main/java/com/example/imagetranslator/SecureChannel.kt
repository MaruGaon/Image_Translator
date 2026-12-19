package com.example.imagetranslator

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 암호화 채널 프로토콜 오류를 일반 소켓 종료와 구분하기 위한 예외. */
internal class SecureProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** 복호화 및 길이 검증이 완료된 내부 패킷. */
internal data class SecurePacket(val kind: Int, val body: ByteArray)

/**
 * Bluetooth RFCOMM 바이트 스트림 위에 AES-GCM 인증 암호화 레코드를 제공하는 채널.
 *
 * `pcPython/secure_channel.py`와 동일한 `PHRENC01` 프로토콜 및 HKDF-SHA256 키 파생을 사용합니다.
 */
internal class SecureChannel private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val inbound: RecordCipher,
    private val outbound: RecordCipher
) {
    private val writeLock = Any()

    /** 암호화 레코드 1개를 읽고 인증 태그와 내부 길이를 검증해 반환합니다. */
    fun readPacket(maxBody: Int): SecurePacket {
        val length = input.readInt()
        if (length !in HEADER_SIZE + TAG_SIZE..HEADER_SIZE + TAG_SIZE + maxBody) {
            throw SecureProtocolException("Invalid encrypted record length: $length")
        }
        val sealed = ByteArray(length).also(input::readFully)
        val packet = ByteBuffer.wrap(inbound.crypt(sealed, length))
        val kind = packet.get().toInt() and 0xff
        val bodyLength = packet.int
        if (bodyLength != packet.remaining()) {
            throw SecureProtocolException("Invalid inner packet length")
        }
        val body = ByteArray(bodyLength).also(packet::get)
        return SecurePacket(kind, body)
    }

    /** 패킷을 AES-GCM으로 암호화해 전송합니다. 멀티스레드 안전합니다. */
    fun writePacket(kind: Int, body: ByteArray) {
        val plain = ByteBuffer.allocate(HEADER_SIZE + body.size)
            .put(kind.toByte())
            .putInt(body.size)
            .put(body)
            .array()
        synchronized(writeLock) {
            val sealed = outbound.crypt(plain, plain.size + TAG_SIZE)
            output.writeInt(sealed.size)
            output.write(sealed)
            output.flush()
        }
    }

    private class RecordCipher(key: ByteArray, private val mode: Int) {
        private val secret = SecretKeySpec(key, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var sequence = 0

        fun crypt(data: ByteArray, recordLength: Int): ByteArray {
            if (sequence >= RECORD_LIMIT) {
                throw SecureProtocolException("Maximum encrypted record count reached")
            }
            val nonce = ByteBuffer.allocate(12).putLong(0L).putInt(sequence++).array()
            val aad = ByteBuffer.allocate(4).putInt(recordLength).array()
            return try {
                cipher.init(mode, secret, GCMParameterSpec(TAG_SIZE * 8, nonce))
                cipher.updateAAD(aad)
                cipher.doFinal(data)
            } catch (error: GeneralSecurityException) {
                throw SecureProtocolException("Encrypted record authentication failed", error)
            }
        }
    }

    companion object {
        private val MAGIC = "PHRENC01".toByteArray(Charsets.US_ASCII)
        private const val CODE_SIZE = 16
        private const val NONCE_SIZE = 32
        private const val HEADER_SIZE = 5
        private const val TAG_SIZE = 16
        private const val RECORD_LIMIT = 1 shl 24
        private val random = SecureRandom()

        /** 16바이트(32자리 16진수) 일회용 암호화 코드를 생성합니다. */
        fun newCode(): ByteArray = ByteArray(CODE_SIZE).also(random::nextBytes)

        /** 16바이트 코드를 사용자 표시용 `XXXX XXXX ...` 형식으로 변환합니다. */
        fun formatCode(code: ByteArray): String =
            code.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
                .chunked(4)
                .joinToString(" ")

        /**
         * 서버(Android) 측 핸드셰이크를 수행해 양방향 암호화 채널을 수립합니다.
         *
         * 1. `MAGIC + serverNonce(32B)` 전송 → `clientNonce(32B)` 수신
         * 2. HKDF-SHA256으로 32바이트 키 파생 (앞 16B: Android 송신, 뒤 16B: Android 수신)
         * 3. PC가 보낸 빈 확인 패킷(`kind == 0`) 검증 후 동일 빈 패킷 응답
         */
        fun accept(input: DataInputStream, output: DataOutputStream, code: ByteArray): SecureChannel {
            val serverNonce = ByteArray(NONCE_SIZE).also(random::nextBytes)
            output.write(MAGIC)
            output.write(serverNonce)
            output.flush()
            val clientNonce = ByteArray(NONCE_SIZE).also(input::readFully)

            val channel = try {
                val key = hmac(hmac(serverNonce + clientNonce, code), MAGIC + byteArrayOf(1))
                try {
                    SecureChannel(
                        input,
                        output,
                        RecordCipher(key.copyOfRange(16, 32), Cipher.DECRYPT_MODE),
                        RecordCipher(key.copyOfRange(0, 16), Cipher.ENCRYPT_MODE)
                    )
                } finally {
                    key.fill(0)
                }
            } catch (error: GeneralSecurityException) {
                throw SecureProtocolException("Could not initialize encryption", error)
            }

            if (channel.readPacket(0).kind != 0) {
                throw SecureProtocolException("Invalid authentication packet")
            }
            channel.writePacket(0, ByteArray(0))
            return channel
        }

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(data)
            }
    }
}
