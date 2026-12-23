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

private data class ZipModItem(
    val zipPathLower: String,
    val fileName: String,
    val fileNameLower: String,
    val folderHintFromPath: String?,
    val bytes: ByteArray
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

    private fun isResourceName(name: String): Boolean {
        val low = name.lowercase(Locale.ROOT)
        return low.endsWith(".yft") ||
            low.endsWith(".ytd") ||
            low.endsWith(".ydd") ||
            low.endsWith(".ydr")
    }

    private fun isSkinMetaName(name: String): Boolean =
        name.lowercase(Locale.ROOT).endsWith(".ymt")

    private fun isSupportedModName(name: String): Boolean =
        isResourceName(name) || isSkinMetaName(name)

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun extractFolderHint(normalizedZipPath: String): String? {
        val parts = normalizedZipPath.split('/').filter { it.isNotBlank() }
        if (parts.size < 2) return null
        val parentDir = parts[parts.size - 2].lowercase(Locale.ROOT)
        if (parentDir in setOf("player_zero", "player_one", "player_two")) return parentDir
        if (parentDir.startsWith("ig_") || parentDir.startsWith("cs_") || parentDir.startsWith("a_") ||
            parentDir.startsWith("g_") || parentDir.startsWith("s_") || parentDir.startsWith("u_") ||
            parentDir.startsWith("mp_")
        ) {
            return parentDir
        }
        // Cek apakah ada segment player_zero / player_one / player_two lebih di atas
        return parts.dropLast(1).lastOrNull {
            it in setOf("player_zero", "player_one", "player_two")
        }
    }

    private fun loadModItemsFromZip(
        context: Context,
        zipUri: Uri
    ): Pair<List<ZipModItem>, List<String>> {
        val valid = mutableListOf<ZipModItem>()
        val skipped = mutableListOf<String>()

        val stream = context.contentResolver.openInputStream(zipUri)
            ?: throw IllegalStateException("Gagal membuka file .ZIP.")

        ZipInputStream(stream).use { zis ->
            while (true) {
                val ze = zis.nextEntry ?: break
                if (ze.isDirectory) continue

                val normPath = ze.name.replace('\\', '/').trimStart('/').trim()
                val fileName = normPath.substringAfterLast('/').trim()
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
                val zipPathLow = normPath.lowercase(Locale.ROOT)
                valid.add(
                    ZipModItem(
                        zipPathLower = zipPathLow,
                        fileName = fileName,
                        fileNameLower = fileName.lowercase(Locale.ROOT),
                        folderHintFromPath = extractFolderHint(zipPathLow),
                        bytes = bytes
                    )
                )
            }
        }
        return valid to skipped
    }

    private fun backupKeyName(entryName: String, folderTag: String?): String {
        val cleanName = entryName.lowercase(Locale.ROOT)
        return if (!folderTag.isNullOrBlank()) {
            "${folderTag.lowercase(Locale.ROOT)}__${cleanName}"
        } else {
            cleanName
        }
    }

    private fun applyItemsToArchive(
        context: Context,
        archive: Rpf7Archive,
        items: List<ZipModItem>,
        backupFolderName: String,
        targetTag: String,
        explicitFolderHint: String?,
        notes: MutableList<String>
    ): Triple<List<String>, Set<String>, Int> {
        val safeLabel = backupFolderName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val backupDir = File(context.filesDir, "vehicle_backups/$safeLabel")
        if (!backupDir.exists()) backupDir.mkdirs()

        val pathMap = archive.buildEntryPathMap()
        val replaced = mutableListOf<String>()
        val matchedKeys = mutableSetOf<String>()
        var backedUpCount = 0

        for (item in items) {
            val effectiveHint = explicitFolderHint?.takeIf { it.isNotBlank() } ?: item.folderHintFromPath
            val displayHint = effectiveHint?.let { "$it/" }.orEmpty()

            if (isSkinMetaName(item.fileNameLower)) {
                val binEntry: RpfEntry.BinaryFile? = when {
                    !effectiveHint.isNullOrBlank() ->
                        archive.findBinaryByNameInFolder(item.fileNameLower, effectiveHint, pathMap)
                    else -> {
                        val allMatches = archive.findBinariesByName(item.fileNameLower)
                        when {
                            allMatches.size == 1 -> allMatches.first()
                            allMatches.size > 1 -> {
                                notes.add("Dilewati ${item.fileName}: nama kembar di ${allMatches.size} folder (pilih karakter/folder manual).")
                                null
                            }
                            else -> null
                        }
                    }
                }
                if (binEntry == null) continue

                matchedKeys.add(item.zipPathLower)
                val bkFile = File(backupDir, backupKeyName(binEntry.name, effectiveHint))
                if (!bkFile.exists() || bkFile.length() == 0L) {
                    runCatching {
                        val orig = archive.readEntryBytes(binEntry)
                        if (orig.isNotEmpty()) {
                            bkFile.writeBytes(orig)
                            backedUpCount++
                        }
                    }
                }

                val res = archive.replaceBinaryBytes(binEntry, item.bytes, compress = binEntry.isCompressed)
                val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                val relPath = pathMap[binEntry.index] ?: "$displayHint${binEntry.name}"
                replaced.add("$relPath -> $targetTag (${formatSize(item.bytes.size.toLong())}, META/$mode)")
                continue
            }

            val entry: RpfEntry.ResourceFile? = when {
                !effectiveHint.isNullOrBlank() ->
                    archive.findResourceByNameInFolder(item.fileNameLower, effectiveHint, pathMap)
                else -> {
                    val allMatches = archive.findResourcesByName(item.fileNameLower)
                    when {
                        allMatches.size == 1 -> allMatches.first()
                        allMatches.size > 1 -> {
                            notes.add("Dilewati ${item.fileName}: nama kembar di ${allMatches.size} folder (pilih karakter/folder manual).")
                            null
                        }
                        else -> null
                    }
                }
            }
            if (entry == null) continue

            matchedKeys.add(item.zipPathLower)

            val bkFile = File(backupDir, backupKeyName(entry.name, effectiveHint))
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

            val res = archive.replaceResourceBytes(entry, item.bytes)
            val mode = buildString {
                append(if (res.inPlace) "IN-PLACE" else "APPEND")
                if (item.bytes.size >= 0xFFFFFF) append(", EXT>16MB")
            }
            val relPath = pathMap[entry.index] ?: "$displayHint${entry.name}"
            replaced.add("$relPath -> $targetTag (${formatSize(item.bytes.size.toLong())}, $mode)")
        }

        return Triple(replaced, matchedKeys, backedUpCount)
    }

    fun replaceFromZip(
        context: Context,
        archive: Rpf7Archive,
        zipUri: Uri,
        archiveLabel: String
    ): VehicleReplaceReport = autoDetectAndReplaceFromZip(context, archive, zipUri, archiveLabel, isSkinMode = false, folderHint = null)

    fun replaceSkinFromZip(
        context: Context,
        archive: Rpf7Archive,
        zipUri: Uri,
        archiveLabel: String,
        folderHint: String? = null
    ): VehicleReplaceReport = autoDetectAndReplaceFromZip(context, archive, zipUri, archiveLabel, isSkinMode = true, folderHint = folderHint)

    fun autoDetectAndReplaceFromZip(
        context: Context,
        archive: Rpf7Archive,
        zipUri: Uri,
        archiveLabel: String,
        isSkinMode: Boolean = false,
        folderHint: String? = null
    ): VehicleReplaceReport {
        if (!archive.canWrite()) {
            throw IllegalStateException("Arsip target harus bertipe OPEN / NONE (Direct R/W).")
        }

        val (zipItems, skipped) = loadModItemsFromZip(context, zipUri)
        if (zipItems.isEmpty()) {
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

        if (!folderHint.isNullOrBlank()) {
            notes.add("Filter folder aktif: $folderHint/")
        }

        // Langkah 1: Replace langsung di arsip yang sedang terbuka
        val (directReplaced, directMatched, directBackup) = applyItemsToArchive(
            context = context,
            archive = archive,
            items = zipItems,
            backupFolderName = archiveLabel,
            targetTag = archiveLabel,
            explicitFolderHint = folderHint,
            notes = notes
        )
        if (directReplaced.isNotEmpty()) {
            allReplaced.addAll(directReplaced)
            matchedKeys.addAll(directMatched)
            totalBackup += directBackup
            targetArchives.add(archiveLabel)
        }

        // Langkah 2: Jika masih ada file yang belum cocok, auto-scan nested .rpf di dalamnya
        val remaining = zipItems.filter { it.zipPathLower !in matchedKeys }
        if (remaining.isNotEmpty()) {
            val nestedCandidates = archive.searchAll(".rpf")
                .filterIsInstance<RpfEntry.BinaryFile>()
                .filter { it.name.lowercase(Locale.ROOT).endsWith(".rpf") }
                .sortedBy {
                    val low = it.name.lowercase(Locale.ROOT)
                    val looksLikeSkin = isSkinMode || remaining.any { item ->
                        item.fileNameLower.endsWith(".ydd") || item.fileNameLower.endsWith(".ymt") ||
                            item.folderHintFromPath != null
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
                val pending = zipItems.filter { it.zipPathLower !in matchedKeys }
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
                        val (rep, mat, bak) = applyItemsToArchive(
                            context = context,
                            archive = nestedArch,
                            items = pending,
                            backupFolderName = "${archiveLabel}_${nested.name}",
                            targetTag = nested.name,
                            explicitFolderHint = folderHint,
                            notes = notes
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
                notes.add("Sudah auto-scan ${nestedCandidates.size} arsip nested .rpf, belum ada file yang cocok.")
            }
            if (skippedTooLarge > 0) {
                notes.add("$skippedTooLarge nested .rpf dilewati (>128 MB). Buka manual (mis. streamedpeds_players.rpf) lalu pencet Replace Skin.")
            }
        }

        val unmatched = zipItems
            .filter { it.zipPathLower !in matchedKeys }
            .map { if (it.folderHintFromPath != null) "${it.folderHintFromPath}/${it.fileName}" else it.fileName }
            .distinct()
            .sorted()

        return VehicleReplaceReport(
            replaced = allReplaced,
            skipped = skipped,
            unmatched = unmatched,
            backedUpCount = totalBackup,
            targetArchives = targetArchives,
            notes = notes.distinct()
        )
    }
}
