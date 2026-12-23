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
    val backedUpCount: Int,
    val targetArchives: List<String> = emptyList(),
    val notes: List<String> = emptyList()
)

object VehicleReplacer {

    private const val MAX_RSC7_SIZE = 64 * 1024 * 1024
    private const val MAX_NESTED_RPF_BYTES = 128L * 1024L * 1024L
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
        return low.endsWith(".yft") ||
            low.endsWith(".ytd") ||
            low.endsWith(".ydd") ||
            low.endsWith(".ydr")
    }

    private fun isSkinMetaName(name: String): Boolean =
        name.lowercase(Locale.ROOT).endsWith(".ymt")

    private fun isSupportedModName(name: String): Boolean =
        isVehicleResourceName(name) || isSkinMetaName(name)

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun loadVehicleEntriesFromZip(
        context: Context,
        zipUri: Uri
    ): Pair<Map<String, ByteArray>, List<String>> {
        val valid = linkedMapOf<String, ByteArray>()
        val skipped = mutableListOf<String>()

        val stream = context.contentResolver.openInputStream(zipUri)
            ?: throw IllegalStateException("Gagal membuka file .ZIP.")

        ZipInputStream(stream).use { zis ->
            while (true) {
                val ze = zis.nextEntry ?: break
                if (ze.isDirectory) continue

                val fileName = ze.name.substringAfterLast('/').substringAfterLast('\\').trim()
                if (!isSupportedModName(fileName)) continue

                val bytes = zis.readBytes()
                if (bytes.isEmpty()) {
                    skipped.add("$fileName (kosong)")
                    continue
                }
                if (bytes.size > MAX_RSC7_SIZE) {
                    skipped.add("$fileName (${formatSize(bytes.size.toLong())} > batas aman 64 MB)")
                    continue
                }
                if (!isSkinMetaName(fileName) && readMagicLE(bytes) != MAGIC_RSC7) {
                    skipped.add("$fileName (bukan header RSC7)")
                    continue
                }
                valid[fileName.lowercase(Locale.ROOT)] = bytes
            }
        }
        return valid to skipped
    }

    private fun applyMapToArchive(
        context: Context,
        archive: Rpf7Archive,
        zipFiles: Map<String, ByteArray>,
        backupFolderName: String,
        targetTag: String
    ): Triple<List<String>, Set<String>, Int> {
        val safeLabel = backupFolderName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val backupDir = File(context.filesDir, "vehicle_backups/$safeLabel")
        if (!backupDir.exists()) backupDir.mkdirs()

        val replaced = mutableListOf<String>()
        val matchedKeys = mutableSetOf<String>()
        var backedUpCount = 0

        for ((lowName, bytes) in zipFiles) {
            if (isSkinMetaName(lowName)) {
                val binEntry = archive.findBinaryByName(lowName) ?: continue
                matchedKeys.add(lowName)

                val bkFile = File(backupDir, binEntry.name.lowercase(Locale.ROOT))
                if (!bkFile.exists() || bkFile.length() == 0L) {
                    runCatching {
                        val orig = archive.readEntryBytes(binEntry)
                        if (orig.isNotEmpty()) {
                            bkFile.writeBytes(orig)
                            backedUpCount++
                        }
                    }
                }

                val res = archive.replaceBinaryBytes(binEntry, bytes, compress = binEntry.isCompressed)
                val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                replaced.add("${binEntry.name} -> $targetTag (${formatSize(bytes.size.toLong())}, META/$mode)")
                continue
            }

            val entry = archive.findResourceByName(lowName) ?: continue
            matchedKeys.add(lowName)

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
            val mode = buildString {
                append(if (res.inPlace) "IN-PLACE" else "APPEND")
                if (bytes.size >= 0xFFFFFF) append(", EXT>16MB")
            }
            replaced.add("${entry.name} -> $targetTag (${formatSize(bytes.size.toLong())}, $mode)")
        }

        return Triple(replaced, matchedKeys, backedUpCount)
    }

    fun replaceFromZip(
        context: Context,
        archive: Rpf7Archive,
        zipUri: Uri,
        archiveLabel: String
    ): VehicleReplaceReport = autoDetectAndReplaceFromZip(context, archive, zipUri, archiveLabel)

    /**
     * Auto-detect file mobil (.yft/.ytd) dari dalam .ZIP:
     * 1) Jika arsip yang terbuka langsung berisi .yft/.ytd yang cocok -> replace langsung.
     * 2) Jika tidak ketemu di level utama (mis. root update.rpf / dlc.rpf), otomatis scan
     *    nested .rpf di dalamnya (prioritas: vehicles.rpf, vehshare.rpf, lalu lainnya).
     */
    fun autoDetectAndReplaceFromZip(
        context: Context,
        archive: Rpf7Archive,
        zipUri: Uri,
        archiveLabel: String
    ): VehicleReplaceReport {
        if (!archive.canWrite()) {
            throw IllegalStateException("Arsip target harus bertipe OPEN / NONE (Direct R/W).")
        }

        val (zipFiles, skipped) = loadVehicleEntriesFromZip(context, zipUri)
        if (zipFiles.isEmpty()) {
            return VehicleReplaceReport(
                replaced = emptyList(),
                skipped = skipped,
                unmatched = emptyList(),
                backedUpCount = 0,
                targetArchives = emptyList(),
                notes = listOf("Tidak ditemukan file mobil/skin (.yft/.ydd/.ydr/.ytd/.ymt) valid di dalam .ZIP.")
            )
        }

        val allReplaced = mutableListOf<String>()
        val matchedKeys = mutableSetOf<String>()
        val targetArchives = mutableListOf<String>()
        val notes = mutableListOf<String>()
        var totalBackup = 0

        // Langkah 1: Coba replace langsung di arsip yang sedang terbuka
        val (directReplaced, directMatched, directBackup) = applyMapToArchive(
            context = context,
            archive = archive,
            zipFiles = zipFiles,
            backupFolderName = archiveLabel,
            targetTag = archiveLabel
        )
        if (directReplaced.isNotEmpty()) {
            allReplaced.addAll(directReplaced)
            matchedKeys.addAll(directMatched)
            totalBackup += directBackup
            targetArchives.add(archiveLabel)
        }

        // Langkah 2: Jika masih ada file yang belum cocok, auto-scan nested .rpf di dalamnya
        val remaining = zipFiles.filterKeys { it !in matchedKeys }
        if (remaining.isNotEmpty()) {
            val nestedCandidates = archive.searchAll(".rpf")
                .filterIsInstance<RpfEntry.BinaryFile>()
                .filter { it.name.lowercase(Locale.ROOT).endsWith(".rpf") }
                .sortedBy {
                    val low = it.name.lowercase(Locale.ROOT)
                    val looksLikeSkin = remaining.keys.any { k ->
                        k.endsWith(".ydd") || k.endsWith(".ymt")
                    }
                    if (looksLikeSkin) {
                        when {
                            low.contains("streamedpeds") -> 0
                            low.contains("componentpeds") -> 1
                            low.contains("ped") -> 2
                            low == "vehicles.rpf" -> 4
                            else -> 3
                        }
                    } else {
                        when {
                            low == "vehicles.rpf" -> 0
                            low.contains("vehicle") -> 1
                            low.contains("vehshare") -> 2
                            low.contains("ped") -> 3
                            else -> 4
                        }
                    }
                }

            var skippedTooLarge = 0
            for (nested in nestedCandidates) {
                val pending = zipFiles.filterKeys { it !in matchedKeys }
                if (pending.isEmpty()) break

                val approxSize = maxOf(nested.uncompressedSize, nested.storedSize)
                if (approxSize > MAX_NESTED_RPF_BYTES) {
                    skippedTooLarge++
                    continue
                }

                val tmpFile = File.createTempFile("rpf_auto_", ".rpf", context.cacheDir)
                try {
                    tmpFile.outputStream().use { out ->
                        archive.extractEntry(nested, out)
                    }
                    if (tmpFile.length() < 16L) continue

                    var nestedMatchedCount = 0
                    Rpf7Archive(tmpFile).use { nestedArch ->
                        if (!nestedArch.canReadToc || !nestedArch.canWrite()) return@use
                        val (rep, mat, bak) = applyMapToArchive(
                            context = context,
                            archive = nestedArch,
                            zipFiles = pending,
                            backupFolderName = "${archiveLabel}_${nested.name}",
                            targetTag = nested.name
                        )
                        if (rep.isNotEmpty()) {
                            nestedMatchedCount = rep.size
                            allReplaced.addAll(rep)
                            matchedKeys.addAll(mat)
                            totalBackup += bak
                            targetArchives.add(nested.name)
                        }
                    }

                    if (nestedMatchedCount > 0) {
                        archive.replaceBinaryFromFileStreaming(nested, tmpFile)
                    }
                } catch (e: Exception) {
                    notes.add("Lewati nested ${nested.name}: ${e.message ?: "error baca"}")
                } finally {
                    runCatching { tmpFile.delete() }
                }
            }

            if (nestedCandidates.isNotEmpty() && allReplaced.isEmpty()) {
                notes.add("Sudah auto-scan ${nestedCandidates.size} arsip nested .rpf, belum ada nama .yft/.ydd/.ydr/.ytd/.ymt yang cocok.")
            }
            if (skippedTooLarge > 0) {
                notes.add("$skippedTooLarge nested .rpf dilewati (>128 MB). Buka file tersebut secara manual untuk replace.")
            }
        }

        val unmatched = zipFiles.keys.filter { it !in matchedKeys }.sorted()
        return VehicleReplaceReport(
            replaced = allReplaced,
            skipped = skipped,
            unmatched = unmatched,
            backedUpCount = totalBackup,
            targetArchives = targetArchives,
            notes = notes
        )
    }
}
