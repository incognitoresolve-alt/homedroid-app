package dev.homedroid

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The game village's code and sealed messages (see [VillageServer] for the exchange). Standard
 * pieces only, all from javax.crypto: PBKDF2-HMAC-SHA256 turns the code into a master key,
 * HMAC-SHA256 derives one key per use, direction and session, and a message is AES-256-CBC then
 * HMAC-SHA256 over everything sent (encrypt, then authenticate). The game does the same in
 * GDScript; both are checked against village-vectors.json, computed by a third implementation.
 */
object VillageCryptoCore {
    /** Letters and digits that can't be mistaken for one another (Crockford's base32). */
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    /** Twelve symbols of five bits: 60 bits of chance, unlike a password someone made up. */
    const val CODE_LENGTH = 12
    const val ITERATIONS = 120_000
    const val SALT_BYTES = 16
    private const val IV_BYTES = 16
    private const val MAC_BYTES = 32
    /** Number, IV, at least one AES block, and the seal. */
    const val MIN_BOX = 8 + IV_BYTES + 16 + MAC_BYTES
    private val rnd = SecureRandom()

    fun random(size: Int) = ByteArray(size).also(rnd::nextBytes)

    fun newCode(): String = random(CODE_LENGTH).map { ALPHABET[it.toInt() and 31] }.joinToString("")

    /** "K7QM-2XRT-9DHW", as shown to people. */
    fun display(code: String) = code.chunked(4).joinToString("-")

    /** What someone typed, as a code: spaces and dashes go, O reads as 0, I and L as 1. Null if it can't be one. */
    fun normalize(typed: String): String? = typed.uppercase().filter { it != '-' && !it.isWhitespace() }
        .replace('O', '0').replace('I', '1').replace('L', '1')
        .takeIf { it.length == CODE_LENGTH && it.all { c -> c in ALPHABET } }

    fun master(code: String, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(code.toCharArray(), salt, iterations, 256)).encoded

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach(::update) }.doFinal()

    /** One session's keys, one direction each, and the public number that names the session. */
    class Keys(master: ByteArray, challenge: ByteArray, nonce: ByteArray) {
        private val session = hmac(master, "latraque-village-1|session|".toByteArray(), challenge, nonce)
        internal val clientCipher = hmac(session, "client-chiffre".toByteArray())
        internal val clientSeal = hmac(session, "client-sceau".toByteArray())
        internal val serverCipher = hmac(session, "serveur-chiffre".toByteArray())
        internal val serverSeal = hmac(session, "serveur-sceau".toByteArray())
        val id: ByteArray = hmac(session, "numero".toByteArray()).copyOf(16)
    }

    /** number (8) | IV (16) | ciphertext | HMAC of [header] and all of these (32). */
    fun seal(k: Keys, fromServer: Boolean, number: Long, header: ByteArray, plain: ByteArray, iv: ByteArray = random(IV_BYTES)): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(if (fromServer) k.serverCipher else k.clientCipher, "AES"), IvParameterSpec(iv))
        val body = ByteBuffer.allocate(8).putLong(number).array() + iv + cipher.doFinal(plain)
        return body + hmac(if (fromServer) k.serverSeal else k.clientSeal, header, body)
    }

    class Opened(val number: Long, val plain: ByteArray)

    /** The message, or null for anything that isn't exactly what the other side sealed. The seal is checked first, in constant time. */
    fun open(k: Keys, fromServer: Boolean, header: ByteArray, box: ByteArray): Opened? {
        if (box.size < MIN_BOX || (box.size - 8 - IV_BYTES - MAC_BYTES) % 16 != 0) return null
        val body = box.copyOf(box.size - MAC_BYTES)
        val seal = box.copyOfRange(body.size, box.size)
        if (!MessageDigest.isEqual(seal, hmac(if (fromServer) k.serverSeal else k.clientSeal, header, body))) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(if (fromServer) k.serverCipher else k.clientCipher, "AES"), IvParameterSpec(body, 8, IV_BYTES))
            Opened(ByteBuffer.wrap(body).long, cipher.doFinal(body, 8 + IV_BYTES, body.size - 8 - IV_BYTES))
        } catch (_: java.security.GeneralSecurityException) { null }
    }
}
