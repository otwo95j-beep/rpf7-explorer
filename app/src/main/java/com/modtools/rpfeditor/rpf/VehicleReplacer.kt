package com.modtools.rpfeditor.rpf

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.zip.ZipInputStream

data class VehicleReplaceReport(
    val replaced: List<String>,
    val skipped: List<String>,
    val unmatched: List<String>,
    val backedUpCount: Int
)

object VehicleReplacer {

    private const val MAX_RSC7_SIZE = 0xFFFFFF
    private const val MAGIC_RSC7 = 0x37435352

    private fun readMagicLE(bytes: ByteArray): Int {
        if (bytes.size < 4) return 0
        return (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
    }

    private fun isVehicleResourceName(name: String): Boolean {
        val low = name.lowercase(Locale.ROOT)
        return low.endsWith(".yft") || low.endsWith(".ytd")
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    fun replaceFromZip(
        context: Context,
        archive: Rpf7Archive,
        zipUri: Uri,
        archiveLabel: String
    ): VehicleReplaceReport {
        if (!archive.canWrite()) {
            throw IllegalStateException("Arsip target harus bertipe OPEN / NONE (Direct R/W).")
        }

        val safeLabel = archiveLabel.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val backupDir = File(context.filesDir, "vehicle_backups/$safeLabel")
        if (!backupDir.exists()) backupDir.mkdirs()

        val replaced = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val unmatched = mutableListOf<String>()
        var backedUpCount = 0

        val stream = context.contentResolver.openInputStream(zipUri)
            ?: throw IllegalStateException("Gagal membuka file .ZIP.")

        ZipInputStream(stream).use { zis ->
            while (true) {
                val ze = zis.nextEntry ?: break
                if (ze.isDirectory) continue

                val fileName = ze.name.substringAfterLast('/').substringAfterLast('\\').trim()
                if (!isVehicleResourceName(fileName)) continue

                val entry = archive.findResourceByName(fileName)
                if (entry == null) {
                    unmatched.add(fileName)
                    continue
                }

                val bytes = zis.readBytes()
                if (bytes.isEmpty()) {
                    skipped.add("$fileName (kosong)")
                    continue
                }
                if (bytes.size > MAX_RSC7_SIZE) {
                    skipped.add("$fileName (${formatSize(bytes.size.toLong())} > batas 16 MB)")
                    continue
                }
                if (readMagicLE(bytes) != MAGIC_RSC7) {
                    skipped.add("$fileName (bukan header RSC7)")
                    continue
                }

                // Auto-backup file asli sekali saja sebelum ditimpa
                val bkFile = File(backupDir, entry.name.lowercase(Locale.ROOT))
                if (!bkFile.exists() || bkFile.length() == 0L) {
                    if (!entry.isExtendedSize) {
                        runCatching {
                            val orig = archive.readEntryBytes(entry)
                            if (orig.isNotEmpty()) {
                                bkFile.writeBytes(orig)
                                backedUpCount++
                            }
                        }
                    }
                }

                val res = archive.replaceResourceBytes(entry, bytes)
                val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                replaced.add("${entry.name} (${formatSize(bytes.size.toLong())}, $mode)")
            }
        }

        return VehicleReplaceReport(replaced, skipped, unmatched, backedUpCount)
    }
}
