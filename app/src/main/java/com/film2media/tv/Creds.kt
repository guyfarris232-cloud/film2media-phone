package com.film2media.tv

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Saved sign-in details. The password is encrypted with an Android Keystore key. */
object Creds {
    private const val PREF = "f2m_creds"
    private const val ALIAS = "f2m_cred_key"
    private const val DEF_USER = "persoman2194"
    private const val DEF_PASS = "Shiravi2194"

    /** First run only: pre-fill the built-in account (password stays hidden) with auto sign-in ON. */
    private fun seed(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (sp.getBoolean("seeded", false)) return
        val e = sp.edit().putBoolean("seeded", true)
        if (sp.getString("u", "").isNullOrEmpty()) {
            e.putString("u", DEF_USER)
            e.putString("p", enc(DEF_PASS))
            e.putBoolean("auto", true)
        }
        e.apply()
    }

    private fun key(): SecretKey? {
        if (Build.VERSION.SDK_INT < 23) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            val existing = ks.getKey(ALIAS, null) as? SecretKey
            if (existing != null) {
                existing
            } else {
                val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                kg.init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                kg.generateKey()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

    private fun enc(plain: String): String {
        val k = key() ?: return "p:" + b64(plain.toByteArray())
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, k)
            "g:" + b64(c.iv) + ":" + b64(c.doFinal(plain.toByteArray()))
        } catch (e: Exception) {
            "p:" + b64(plain.toByteArray())
        }
    }

    private fun dec(s: String): String? {
        try {
            if (s.startsWith("p:")) return String(unb64(s.substring(2)))
            if (s.startsWith("g:")) {
                val parts = s.split(":")
                val k = key() ?: return null
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, unb64(parts[1])))
                return String(c.doFinal(unb64(parts[2])))
            }
        } catch (e: Exception) {
        }
        return null
    }

    fun save(ctx: Context, user: String, pass: String?, auto: Boolean) {
        seed(ctx)
        val e = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
        e.putString("u", user)
        if (pass != null && pass.isNotEmpty()) e.putString("p", enc(pass))
        e.putBoolean("auto", auto)
        e.apply()
    }

    fun clear(ctx: Context) {
        seed(ctx)
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().putBoolean("seeded", true).apply()
    }

    fun user(ctx: Context): String { seed(ctx); return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("u", "") ?: "" }
    fun auto(ctx: Context): Boolean { seed(ctx); return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean("auto", false) }
    fun hasPass(ctx: Context): Boolean { seed(ctx); return !ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("p", "").isNullOrEmpty() }
    fun pass(ctx: Context): String? {
        seed(ctx)
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("p", null) ?: return null
        return dec(raw)
    }
}
