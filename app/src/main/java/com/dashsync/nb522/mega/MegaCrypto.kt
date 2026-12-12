package com.dashsync.nb522.mega

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Primitives cryptographiques du protocole MEGA (chiffrement de bout en bout côté client).
 * Tout le chiffrement/déchiffrement des fichiers, clés et attributs se fait sur le téléphone :
 * MEGA ne reçoit jamais ni le mot de passe ni les clés en clair.
 */
object MegaCrypto {

    val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also(random::nextBytes)

    fun b64e(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    fun b64d(s: String): ByteArray =
        Base64.getUrlDecoder().decode(s.trim().replace('+', '-').replace('/', '_').replace(",", "").trimEnd('='))

    // --- AES -------------------------------------------------------------------------------------

    private fun aes(mode: String, op: Int, key: ByteArray, data: ByteArray, iv: ByteArray? = null): ByteArray {
        val c = Cipher.getInstance("AES/$mode/NoPadding")
        if (iv == null) c.init(op, SecretKeySpec(key, "AES")) else c.init(op, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    fun ecbEncrypt(key: ByteArray, data: ByteArray) = aes("ECB", Cipher.ENCRYPT_MODE, key, data)
    fun ecbDecrypt(key: ByteArray, data: ByteArray) = aes("ECB", Cipher.DECRYPT_MODE, key, data)
    fun cbcEncrypt(key: ByteArray, data: ByteArray, iv: ByteArray = ByteArray(16)) = aes("CBC", Cipher.ENCRYPT_MODE, key, data, iv)
    fun cbcDecrypt(key: ByteArray, data: ByteArray, iv: ByteArray = ByteArray(16)) = aes("CBC", Cipher.DECRYPT_MODE, key, data, iv)

    fun padTo(data: ByteArray, multiple: Int): ByteArray {
        val rem = data.size % multiple
        return if (rem == 0) data else data.copyOf(data.size + multiple - rem)
    }

    fun xor(a: ByteArray, b: ByteArray): ByteArray = ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }

    // --- Dérivation de la clé de mot de passe ----------------------------------------------------

    /** Ancienne dérivation (comptes « v1 ») : 65 536 tours d'AES. */
    fun prepareKeyV1(password: ByteArray): ByteArray {
        val padded = padTo(password, 16)
        val ciphers = (0 until padded.size / 16).map { i ->
            Cipher.getInstance("AES/ECB/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(padded.copyOfRange(i * 16, i * 16 + 16), "AES"))
            }
        }
        var pkey = ints(0x93C467E3.toInt(), 0x7DB0C7A4, 0xD1BE3F81.toInt(), 0x0152CB56)
        repeat(0x10000) { for (c in ciphers) pkey = c.doFinal(pkey) }
        return pkey
    }

    /** Hachage de l'e-mail pour la connexion v1. */
    fun stringHashV1(email: String, key: ByteArray): String {
        val s = padTo(email.toByteArray(Charsets.UTF_8), 4)
        var h = ByteArray(16)
        for (i in s.indices) h[i % 16] = (h[i % 16].toInt() xor s[i].toInt()).toByte()
        val c = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        repeat(0x4000) { h = c.doFinal(h) }
        return b64e(h.copyOfRange(0, 4) + h.copyOfRange(8, 12))
    }

    /** PBKDF2-HMAC-SHA512 (comptes « v2 », 100 000 itérations). */
    fun pbkdf2Sha512(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        // Une clé HMAC vide équivaut à une clé de zéros (complétée à la taille de bloc) ; SecretKeySpec refuse le vide.
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(64) else password, "HmacSHA512"))
        val out = ByteArray(dkLen)
        var block = 1
        var offset = 0
        while (offset < dkLen) {
            mac.update(salt)
            mac.update(ByteBuffer.allocate(4).putInt(block).array())
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val n = minOf(t.size, dkLen - offset)
            System.arraycopy(t, 0, out, offset, n)
            offset += n
            block++
        }
        return out
    }

    // --- RSA (déchiffrement de l'identifiant de session) -----------------------------------------

    /** Lit une suite d'entiers MPI (2 octets de longueur en bits + valeur big-endian). */
    fun readMpis(data: ByteArray, count: Int): List<BigInteger> {
        val out = ArrayList<BigInteger>(count)
        var p = 0
        repeat(count) {
            val bits = ((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff)
            val len = (bits + 7) / 8
            out += BigInteger(1, data.copyOfRange(p + 2, p + 2 + len))
            p += 2 + len
        }
        return out
    }

    fun decryptSessionId(csid: String, privateKey: ByteArray): String {
        val (p, q, d) = readMpis(privateKey, 4)
        val c = readMpis(b64d(csid), 1)[0]
        val m = c.modPow(d, p.multiply(q))
        var bytes = m.toByteArray()
        while (bytes.size > 1 && bytes[0] == 0.toByte()) bytes = bytes.copyOfRange(1, bytes.size)
        return b64e(bytes.copyOfRange(0, minOf(43, bytes.size)))
    }

    // --- Clés de nœuds et attributs ---------------------------------------------------------------

    /** Clé AES effective d'un fichier (32 octets -> 16 octets par XOR des deux moitiés). */
    fun foldFileKey(k: ByteArray): ByteArray =
        if (k.size >= 32) ByteArray(16) { (k[it].toInt() xor k[it + 16].toInt()).toByte() } else k.copyOf(16)

    /** Nonce CTR d'un fichier (octets 16..24 de la clé complète). */
    fun fileNonce(k: ByteArray): ByteArray = k.copyOfRange(16, 24)

    fun encryptAttributes(json: String, key16: ByteArray): ByteArray =
        cbcEncrypt(key16, padTo(("MEGA$json").toByteArray(Charsets.UTF_8), 16))

    /** Renvoie le JSON des attributs, ou null si la clé ne correspond pas. */
    fun decryptAttributes(data: ByteArray, key16: ByteArray): String? = runCatching {
        val plain = String(cbcDecrypt(key16, padTo(data, 16)), Charsets.UTF_8).trimEnd('\u0000')
        if (plain.startsWith("MEGA{")) plain.substring(4) else null
    }.getOrNull()

    // --- Transfert de fichiers --------------------------------------------------------------------

    /** Découpage MEGA : 128 Ko, 256 Ko, ... jusqu'à 1 Mo, puis blocs de 1 Mo. Renvoie (début, taille). */
    fun chunks(size: Long): List<Pair<Long, Int>> {
        val out = mutableListOf<Pair<Long, Int>>()
        var p = 0L
        var s = 0x20000
        while (p + s < size) {
            out += p to s
            p += s
            if (s < 0x100000) s += 0x20000
        }
        out += p to (size - p).toInt()
        return out
    }

    /**
     * Chiffre/déchiffre en AES-CTR à partir de l'octet [position] d'un fichier (lecture en streaming avec saut).
     * Le compteur 128 bits vaut nonce(8 octets) || (position / 16).
     */
    fun ctrCipher(key16: ByteArray, nonce8: ByteArray, position: Long, encrypt: Boolean = false): Cipher {
        val iv = ByteBuffer.allocate(16).put(nonce8, 0, 8).putLong(position / 16).array()
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(iv))
        val skip = (position % 16).toInt()
        if (skip > 0) c.update(ByteArray(skip))
        return c
    }

    /** MAC CBC d'un bloc MEGA : dernier bloc d'un AES-CBC (IV = nonce||nonce) sur le clair complété de zéros. */
    fun chunkMac(key16: ByteArray, nonce8: ByteArray, plain: ByteArray, len: Int): ByteArray {
        val c = Cipher.getInstance("AES/CBC/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(nonce8 + nonce8))
        val padded = if (len % 16 == 0 && len > 0) plain.copyOf(len) else plain.copyOf(len + (16 - len % 16))
        val out = c.doFinal(padded)
        return out.copyOfRange(out.size - 16, out.size)
    }

    private fun ints(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 4).apply { v.forEach { putInt(it) } }.array()
}
