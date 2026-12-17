package com.modtools.rpfeditor.rpf

import android.content.Context
import java.io.File

/**
 * Menyimpan AES-256 key (32 byte) milik pengguna sendiri di penyimpanan internal aplikasi.
 * Tidak ada key bawaan Rockstar yang disertakan di dalam proyek ini.
 */
object RpfKeyManager {
    private const val KEY_FILE = "user_aes_key.bin"

    fun hasAesKey(context: Context): Boolean {
        val f = File(context.filesDir, KEY_FILE)
        return f.exists() && f.length() == 32L
    }

    fun saveAesKey(context: Context, keyBytes: ByteArray): Boolean {
        if (keyBytes.size != 32) return false
        File(context.filesDir, KEY_FILE).writeBytes(keyBytes)
        return true
    }

    fun loadAesKey(context: Context): ByteArray? {
        val f = File(context.filesDir, KEY_FILE)
        if (!f.exists() || f.length() != 32L) return null
        return f.readBytes()
    }

    fun clearAesKey(context: Context) {
        File(context.filesDir, KEY_FILE).delete()
    }
}
