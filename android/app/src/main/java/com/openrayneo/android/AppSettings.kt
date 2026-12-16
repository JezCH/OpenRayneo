// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class AppSettings(context: Context, private val namespace: String = "settings") {
    private val localContext = context.applicationContext
    private val preferences = context.getSharedPreferences(namespace, Context.MODE_PRIVATE)
    // Local-only opaque receipt references; not part of the exported general settings.
    fun selectedTurnCheckpointStore() = AppSettings(localContext, "selected-turn-checkpoint")
    private val alias = "openrayneo.$namespace"
    // Local presentation preference only. Never changes the authoritative receipt or its proof.
    private val receiptAttention = context.getSharedPreferences("agent_receipt_attention", Context.MODE_PRIVATE)
    fun dismissedReceiptAttention(): Set<String> = receiptAttention.getStringSet("dismissed", emptySet()).orEmpty().toSet()
    fun saveDismissedReceiptAttention(keys: Set<String>) {
        check(receiptAttention.edit().putStringSet("dismissed", keys).commit()) { "재확인 알림 설정을 저장하지 못했습니다." }
    }
    private val transaction = SettingsTransaction(namespace, ::readStoredUnlocked, ::saveUnlocked) { it.toString() }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun read(): JSONObject = effective(readStored())

    fun effective(stored: JSONObject): JSONObject = JSONObject(stored.toString()).also { effective ->
        if (namespace == "settings") FeatureDefaults.missingDefaults(effective::has).forEach { (key, value) -> effective.put(key, value) }
    }

    fun readStored(): JSONObject = transaction.read()

    /** Mutate the latest explicit settings; defaults remain a read-time projection. */
    fun editStored(change: (JSONObject) -> Unit): JSONObject = transaction.edit(change)

    private fun readStoredUnlocked(): JSONObject {
        val encrypted = preferences.getString("data", null) ?: return JSONObject()
        val bytes = Base64.decode(encrypted, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
    }

    /** Whole replacement for dedicated stores; shared settings writers use editStored. */
    fun save(settings: JSONObject) = transaction.replace(settings)

    private fun saveUnlocked(settings: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(settings.toString().toByteArray(Charsets.UTF_8))
        check(preferences.edit().putString("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
    }
}
