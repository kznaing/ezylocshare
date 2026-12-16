package app.ezylocshare.android

import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for location payloads and invite messages.
 *
 * - Each device has a random 256-bit key; location/presence payloads are
 *   AES-256-GCM encrypted under it before publishing to the broker.
 * - People exchange device keys by scanning each other's My-code QR
 *   (or share link); only people who hold your device key can decrypt
 *   your location. Removing a person rotates your device key.
 * - Subscribe requests and control messages are encrypted to the
 *   recipient's X25519 public key (native on Android 13+, pure-Kotlin
 *   RFC 7748 fallback on older Android versions).
 */
object Crypto {
    private val random = SecureRandom()

    fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    fun unb64(text: String): ByteArray? =
        try { Base64.decode(text, Base64.NO_WRAP) } catch (_: Exception) { null }

    fun generateKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Encrypt bytes -> JSON envelope {v, alg, nonce, ct} (base64 fields). */
    fun encrypt(key: ByteArray, plaintext: ByteArray): JSONObject {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce),
        )
        val ct = cipher.doFinal(plaintext)
        return JSONObject()
            .put("v", 1)
            .put("alg", "AES-GCM")
            .put("nonce", b64(nonce))
            .put("ct", b64(ct))
    }

    fun encryptJson(key: ByteArray, json: JSONObject): JSONObject =
        encrypt(key, json.toString().toByteArray(Charsets.UTF_8))

    fun isEnvelope(o: JSONObject): Boolean =
        o.optString("alg") == "AES-GCM" && o.has("ct") && o.has("nonce")

    fun decrypt(key: ByteArray, envelope: JSONObject): ByteArray? {
        return try {
            val nonce = unb64(envelope.getString("nonce")) ?: return null
            val ct = unb64(envelope.getString("ct")) ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce),
            )
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        }
    }

    fun decryptJson(key: ByteArray, envelope: JSONObject): JSONObject? {
        val plain = decrypt(key, envelope) ?: return null
        return try { JSONObject(String(plain, Charsets.UTF_8)) } catch (_: Exception) { null }
    }

    // ---- Password-encrypted backup ----

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
    }

    /** Encrypt a JSON payload under a password -> backup envelope JSON. */
    fun encryptWithPassword(password: String, payload: JSONObject): JSONObject {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iterations = 200_000
        val envelope = encryptJson(deriveKey(password, salt, iterations), payload)
        envelope.put("type", "kzn-location-backup")
        envelope.put("salt", b64(salt))
        envelope.put("iter", iterations)
        return envelope
    }

    fun decryptWithPassword(password: String, envelope: JSONObject): JSONObject? {
        val salt = unb64(envelope.optString("salt")) ?: return null
        val iterations = envelope.optInt("iter", 200_000)
        if (iterations !in 10_000..2_000_000) return null
        return decryptJson(deriveKey(password, salt, iterations), envelope)
    }

    // ---- X25519 invite encryption (native API 33+, pure-Kotlin RFC 7748 fallback < 33) ----

    val x25519Available: Boolean get() = true

    // ASN.1 DER prefixes for X25519 X.509 SPKI (44 bytes total) and PKCS#8 (48 bytes total).
    private val X25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E, 0x03, 0x21, 0x00
    )
    private val X25519_PKCS8_PREFIX = byteArrayOf(
        0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E,
        0x04, 0x22, 0x04, 0x20
    )

    private val P_25519 = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24_25519 = BigInteger.valueOf(121665)
    private val BASE_U_25519 = ByteArray(32).apply { this[0] = 9 }

    private fun x25519Mul(scalar: ByteArray, uBytes: ByteArray): ByteArray {
        val kBytes = scalar.copyOf(32)
        kBytes[0] = (kBytes[0].toInt() and 248).toByte()
        kBytes[31] = (kBytes[31].toInt() and 127).toByte()
        kBytes[31] = (kBytes[31].toInt() or 64).toByte()
        val k = BigInteger(1, kBytes.reversedArray())

        val uClean = uBytes.copyOf(32)
        uClean[31] = (uClean[31].toInt() and 127).toByte()
        val u = BigInteger(1, uClean.reversedArray()).mod(P_25519)

        val x1 = u
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = u
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = if (k.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P_25519)
            val aa = a.multiply(a).mod(P_25519)
            val b = x2.subtract(z2).mod(P_25519)
            val bb = b.multiply(b).mod(P_25519)
            val e = aa.subtract(bb).mod(P_25519)
            val c = x3.add(z3).mod(P_25519)
            val d = x3.subtract(z3).mod(P_25519)
            val da = d.multiply(a).mod(P_25519)
            val cb = c.multiply(b).mod(P_25519)
            val daPlusCb = da.add(cb).mod(P_25519)
            val daMinusCb = da.subtract(cb).mod(P_25519)
            x3 = daPlusCb.multiply(daPlusCb).mod(P_25519)
            z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(P_25519)).mod(P_25519)
            x2 = aa.multiply(bb).mod(P_25519)
            z2 = e.multiply(aa.add(A24_25519.multiply(e).mod(P_25519)).mod(P_25519)).mod(P_25519)
        }
        if (swap != 0) {
            x2 = x3
            z2 = z3
        }
        val res = x2.multiply(z2.modPow(P_25519.subtract(BigInteger.valueOf(2)), P_25519)).mod(P_25519)
        val be = res.toByteArray()
        val out = ByteArray(32)
        val srcStart = (be.size - 32).coerceAtLeast(0)
        val count = (be.size - srcStart).coerceAtMost(32)
        for (i in 0 until count) {
            out[i] = be[be.size - 1 - i]
        }
        return out
    }

    private fun extractRawPriv(pkcs8: ByteArray): ByteArray? =
        if (pkcs8.size >= 48 && pkcs8.copyOfRange(0, 16).contentEquals(X25519_PKCS8_PREFIX)) {
            pkcs8.copyOfRange(16, 48)
        } else if (pkcs8.size == 32) {
            pkcs8
        } else null

    private fun extractRawPub(spki: ByteArray): ByteArray? =
        if (spki.size == 44 && spki.copyOfRange(0, 12).contentEquals(X25519_SPKI_PREFIX)) {
            spki.copyOfRange(12, 44)
        } else if (spki.size == 32) {
            spki
        } else null

    /** Returns (privateKeyB64 PKCS8, publicKeyB64 X509). */
    fun generateInviteKeyPair(): Pair<String, String>? {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val kp = KeyPairGenerator.getInstance("X25519").generateKeyPair()
                return Pair(b64(kp.private.encoded), b64(kp.public.encoded))
            } catch (_: Exception) {}
        }
        return try {
            val privRaw = ByteArray(32).also { random.nextBytes(it) }
            val pubRaw = x25519Mul(privRaw, BASE_U_25519)
            Pair(b64(X25519_PKCS8_PREFIX + privRaw), b64(X25519_SPKI_PREFIX + pubRaw))
        } catch (_: Exception) {
            null
        }
    }

    private fun sharedAesKey(privateKeyB64: String, publicKeyB64: String): ByteArray? {
        val privBytes = unb64(privateKeyB64) ?: return null
        val pubBytes = unb64(publicKeyB64) ?: return null
        var secret: ByteArray? = null
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val kf = KeyFactory.getInstance("X25519")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privBytes))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubBytes))
                val agreement = KeyAgreement.getInstance("X25519")
                agreement.init(priv)
                agreement.doPhase(pub, true)
                secret = agreement.generateSecret()
            } catch (_: Exception) {}
        }
        if (secret == null) {
            val privRaw = extractRawPriv(privBytes) ?: return null
            val pubRaw = extractRawPub(pubBytes) ?: return null
            secret = x25519Mul(privRaw, pubRaw)
        }
        // Reject all-zero shared secret (low-order / invalid public key per RFC 7748).
        if (secret.all { it == 0.toByte() }) return null
        return MessageDigest.getInstance("SHA-256").digest(secret)
    }

    /**
     * Encrypt an invite JSON to the recipient's public key.
     * Returns envelope {type:"kzn-invite-enc", pub: ephemeralPublicKey, nonce, ct}.
     */
    fun encryptInvite(recipientPublicKeyB64: String, inviteJson: JSONObject): JSONObject? {
        val ephemeral = generateInviteKeyPair() ?: return null
        val aesKey = sharedAesKey(ephemeral.first, recipientPublicKeyB64) ?: return null
        val envelope = encryptJson(aesKey, inviteJson)
        envelope.put("type", "kzn-invite-enc")
        envelope.put("pub", ephemeral.second)
        return envelope
    }

    fun decryptInvite(privateKeyB64: String, envelope: JSONObject): JSONObject? {
        val senderPub = envelope.optString("pub").ifEmpty { return null }
        val aesKey = sharedAesKey(privateKeyB64, senderPub) ?: return null
        return decryptJson(aesKey, envelope)
    }
}
