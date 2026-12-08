package app.novavpn.core.firefox

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts/decrypts Firefox account backups exported by libfxcore.so.
 *
 * File layout (compatible with 8VPN):
 *   "8VPNBK1" | salt (16) | iv (12) | AES-256-GCM(zip)
 *   key = PBKDF2-HMAC-SHA256(password, salt, 200_000 iterations)
 */
object FxBackupCrypto {
    private val MAGIC = "8VPNBK1".toByteArray(Charsets.US_ASCII)
    private const val SALT = 16
    private const val IV = 12
    private const val ROUNDS = 200_000

    fun isEncrypted(b: ByteArray): Boolean =
        b.size > MAGIC.size + SALT + IV + 16 && b.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)

    /** A zip file starts with "PK". */
    fun isZip(b: ByteArray): Boolean = b.size > 4 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, ROUNDS, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    fun encrypt(plain: ByteArray, password: String): ByteArray {
        val rnd = SecureRandom()
        val salt = ByteArray(SALT).also { rnd.nextBytes(it) }
        val iv = ByteArray(IV).also { rnd.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        cipher.updateAAD(MAGIC)
        return MAGIC + salt + iv + cipher.doFinal(plain)
    }

    /** Returns the zip payload inside, or null when the password is wrong or the file is damaged. */
    fun decrypt(blob: ByteArray, password: String): ByteArray? = try {
        if (!isEncrypted(blob)) {
            null
        } else {
            val salt = blob.copyOfRange(MAGIC.size, MAGIC.size + SALT)
            val iv = blob.copyOfRange(MAGIC.size + SALT, MAGIC.size + SALT + IV)
            val body = blob.copyOfRange(MAGIC.size + SALT + IV, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
            cipher.updateAAD(MAGIC)
            cipher.doFinal(body)
        }
    } catch (_: Exception) {
        null
    }
}
