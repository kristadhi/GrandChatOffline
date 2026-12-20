package com.grandy.grandchatoffline.crypto

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.grandy.grandchatoffline.model.IdentityInfo
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CryptoManager {
    private val random = SecureRandom()

    fun generateIdentity(displayName: String): IdentityInfo {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), random)
        val kp = kpg.generateKeyPair()
        val pubB64 = Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)
        val privB64 = Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP)
        return IdentityInfo("GCO-" + sha256Hex(kp.public.encoded).take(8).uppercase(), displayName, pubB64, privB64)
    }

    fun computeSafetyNumber(pubKeyA: String, pubKeyB: String): String {
        val hash = sha256Bytes(listOf(pubKeyA, pubKeyB).sorted().joinToString(":").toByteArray(StandardCharsets.UTF_8))
        return buildString {
            for (i in 0 until 12) {
                append((hash[i].toInt() and 0xFF) % 10)
                if (i == 3 || i == 7) append('-')
            }
        }
    }

    fun currentEpochHour(): Long = System.currentTimeMillis() / 3_600_000L
    fun computeRoutingToken(nodeId: String, epochHour: Long): String = sha256Hex("GCO_TOK:$nodeId:$epochHour".toByteArray(StandardCharsets.UTF_8)).take(16)

    fun deriveAesKey(myPrivB64: String, peerPubB64: String): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(myPrivB64, Base64.NO_WRAP)))
        val pub = kf.generatePublic(X509EncodedKeySpec(Base64.decode(peerPubB64, Base64.NO_WRAP)))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv); ka.doPhase(pub, true)
        return sha256Bytes(ka.generateSecret())
    }

    fun encryptAesGcm(keyBytes: ByteArray, plain: ByteArray): Pair<String, ByteArray> {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        return Base64.encodeToString(iv, Base64.NO_WRAP) to cipher.doFinal(plain)
    }

    fun decryptAesGcm(keyBytes: ByteArray, ivB64: String, cipherBytes: ByteArray): ByteArray {
        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(cipherBytes)
    }

    fun minePow(seed: String, bits: Int): Long {
        if (bits <= 0) return 0L
        var nonce = 0L
        while (nonce < 5_000_000L) {
            if (verifyPow(seed, nonce, bits)) return nonce
            nonce++
        }
        return nonce
    }

    fun verifyPow(seed: String, nonce: Long, bits: Int): Boolean {
        if (bits <= 0) return true
        val digest = sha256Bytes("$seed:$nonce".toByteArray(StandardCharsets.UTF_8))
        var rem = bits
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (rem >= 8) { if (v != 0) return false; rem -= 8 }
            else return (v and ((0xFF shl (8 - rem)) and 0xFF)) == 0
            if (rem == 0) return true
        }
        return true
    }

    fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun sha256Hex(bytes: ByteArray): String = sha256Bytes(bytes).joinToString("") { "%02x".format(it) }

    fun encryptLocalSecret(@Suppress("UNUSED_PARAMETER") ctx: Context, plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateVaultKey())
            "KS:${Base64.encodeToString(cipher.iv, Base64.NO_WRAP)}:${Base64.encodeToString(cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP)}"
        } catch (_: Exception) {
            "FB:" + Base64.encodeToString(plain.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun decryptLocalSecret(@Suppress("UNUSED_PARAMETER") ctx: Context, enc: String): String {
        if (enc.isEmpty()) return ""
        return try {
            when {
                enc.startsWith("KS:") -> {
                    val p = enc.split(":")
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, getOrCreateVaultKey(), GCMParameterSpec(128, Base64.decode(p[1], Base64.NO_WRAP)))
                    String(cipher.doFinal(Base64.decode(p[2], Base64.NO_WRAP)), StandardCharsets.UTF_8)
                }
                enc.startsWith("FB:") -> String(Base64.decode(enc.removePrefix("FB:"), Base64.NO_WRAP), StandardCharsets.UTF_8)
                else -> enc
            }
        } catch (_: Exception) { "" }
    }

    private fun getOrCreateVaultKey(): SecretKey {
        val alias = "gco_vault_key_v1"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    fun defaultDeviceName(): String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL.take(14)}".trim()
}
