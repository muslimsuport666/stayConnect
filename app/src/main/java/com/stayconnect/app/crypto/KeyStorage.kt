package com.stayconnect.app.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Шифрует секреты ключом из Android Keystore — он не покидает защищённое хранилище телефона. */
object KeystoreBox {
    private const val ALIAS = "stayconnect_master"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return B64.enc(cipher.iv + cipher.doFinal(plain))
    }

    fun open(sealed: String): ByteArray {
        val raw = B64.dec(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        return cipher.doFinal(raw.copyOfRange(12, raw.size))
    }
}

object IdentityStore {
    @Volatile private var cached: Identity? = null

    fun get(context: Context): Identity = cached ?: synchronized(this) {
        cached ?: load(context).also { cached = it }
    }

    private fun load(context: Context): Identity {
        val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
        val sign = prefs.getString("sign", null)
        val box = prefs.getString("box", null)
        if (sign != null && box != null) {
            return Identity.fromPrivate(KeystoreBox.open(sign), KeystoreBox.open(box))
        }
        val (signPriv, boxPriv) = Identity.generate()
        prefs.edit()
            .putString("sign", KeystoreBox.seal(signPriv))
            .putString("box", KeystoreBox.seal(boxPriv))
            .apply()
        return Identity.fromPrivate(signPriv, boxPriv)
    }
}
