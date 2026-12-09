package com.stayconnect.app.crypto

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.net.Uri
import com.stayconnect.app.data.Contact

/** Ссылка-визитка для QR: stayconnect://contact?k=<ключ подписи>&b=<ключ шифрования>&n=<имя> */
object ContactLink {
    fun build(identity: Identity, name: String): String =
        Uri.Builder().scheme("stayconnect").authority("contact")
            .appendQueryParameter("k", identity.id)
            .appendQueryParameter("b", identity.boxId)
            .appendQueryParameter("n", name)
            .build().toString()

    fun parse(text: String): Contact? {
        val uri = runCatching { Uri.parse(text.trim()) }.getOrNull() ?: return null
        if (uri.scheme != "stayconnect" || uri.host != "contact") return null
        val k = uri.getQueryParameter("k") ?: return null
        val b = uri.getQueryParameter("b") ?: return null
        val ok = runCatching { B64.dec(k).size == 32 && B64.dec(b).size == 32 }.getOrDefault(false)
        if (!ok) return null
        val name = uri.getQueryParameter("n").orEmpty().ifBlank { str(R.string.s_ba074798, fingerprint(k).take(4)) }
        return Contact(signKey = k, boxKey = b, name = name.take(64))
    }
}
