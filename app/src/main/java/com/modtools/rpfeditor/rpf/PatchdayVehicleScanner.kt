package com.modtools.rpfeditor.rpf

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.zip.ZipInputStream

data class PatchdayHit(
    val archiveFile: File,
    val relativePath: String,
    val displayTitle: String,
    val nestedRpfName: String?,
    val matchedFiles: List<String>,
    val patchdayNumber: Int,
    val isModsFolder: Boolean,
    val isHighestPriority: Boolean = false
)

object PatchdayVehicleScanner {

    private const val MAX_SCAN_NESTED_BYTES = 512L * 1024L * 1024L
    private val PATCHDAY_REGEX = Regex("patchday(\\d+)", RegexOption.IGNORE_CASE)

    fun extractTargetNamesFromZip(context: Context, zipUri: Uri): List<String> {
        val names = linkedSetOf<String>()
        val stream = context.contentResolver.openInputStream(zipUri)
            ?: throw IllegalStateException("Gagal membuka file .ZIP.")
        ZipInputStream(stream).use { zis ->
            while (true) {
                val ze = zis.nextEntry ?: break
                if (ze.isDirectory) continue
                val fileName = ze.name.substringAfterLast('/').substringAfterLast('\\').trim()
                val low = fileName.lowercase(Locale.ROOT)
                if (low.endsWith(".yft") || low.endsWith(".ytd")) {
                    names.add(low)
                }
            }
        }
        return names.toList().sorted()
    }

    fun normalizeQueryToFileNames(rawQuery: String): List<String> {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return emptyList()
        if (q.endsWith(".yft") || q.endsWith(".ytd")) {
            val stem = q.removeSuffix(".yft").removeSuffix(".ytd").removeSuffix("_hi").removeSuffix("+hi")
            return listOf("$stem.yft", "$stem.ytd", "${stem}_hi.yft").distinct()
        }
        return listOf("$q.yft", "$q.ytd", "${q}_hi.yft")
    }

    private fun parsePatchdayNumber(folderName: String): Int {
        val m = PATCHDAY_REGEX.find(folderName) ?: return -1
        return m.groupValues[1].toIntOrNull() ?: -1
    }

    private data class Candidate(
        val file: File,
        val displayTitle: String,
        val patchdayNumber: Int,
        val isMods: Boolean,
        val relPath: String
    )

    fun scan(
        context: Context,
        gameDir: File,
        targetFileNames: List<String>,
        aesKey: ByteArray?,
        onProgress: ((String) -> Unit)? = null
    ): List<PatchdayHit> {
        if (targetFileNames.isEmpty() || !gameDir.exists() || !gameDir.isDirectory) {
            return emptyList()
        }

        val wanted = targetFileNames.map { it.lowercase(Locale.ROOT) }.toSet()
        val seenPaths = mutableSetOf<String>()
        val candidates = mutableListOf<Candidate>()

        fun addCandidate(f: File, title: String, pdNum: Int, isMods: Boolean) {
            if (!f.exists() || !f.isFile || f.length() < 16L) return
            val abs = f.absolutePath
            if (!seenPaths.add(abs)) return
            val rel = abs.removePrefix(gameDir.absolutePath).trimStart('/')
            candidates.add(Candidate(f, title, pdNum, isMods, rel))
        }

        val dlcBases = listOf(
            File(gameDir, "mods/update/android/dlcpacks") to true,
            File(gameDir, "mods/update/x64/dlcpacks") to true,
            File(gameDir, "update/android/dlcpacks") to false,
            File(gameDir, "update/x64/dlcpacks") to false
        )

        for ((baseDir, isMods) in dlcBases) {
            if (!baseDir.exists() || !baseDir.isDirectory) continue
            baseDir.listFiles()?.forEach { sub ->
                if (!sub.isDirectory) return@forEach
                val dlcName = sub.name
                val pdNum = parsePatchdayNumber(dlcName)
                if (pdNum < 0) return@forEach
                val dlcRpf = File(sub, "dlc.rpf")
                val prefix = if (isMods) "MODS • " else ""
                addCandidate(dlcRpf, "$prefix$dlcName", pdNum, isMods)
            }
        }

        // Base archives (prioritas paling rendah)
        addCandidate(File(gameDir, "mods/androide.rpf"), "MODS • androide.rpf (base)", -1, true)
        addCandidate(File(gameDir, "androide.rpf"), "androide.rpf (base)", -1, false)
        addCandidate(File(gameDir, "mods/x64e.rpf"), "MODS • x64e.rpf (base)", -1, true)
        addCandidate(File(gameDir, "x64e.rpf"), "x64e.rpf (base)", -1, false)

        // Urutkan dari prioritas tertinggi: patchday terbesar dulu, mods/ lebih unggul
        val sorted = candidates.sortedWith(
            compareByDescending<Candidate> { it.patchdayNumber }
                .thenByDescending { it.isMods }
                .thenBy { it.displayTitle.lowercase(Locale.ROOT) }
        )

        val hits = mutableListOf<PatchdayHit>()
        for ((idx, cand) in sorted.withIndex()) {
            onProgress?.invoke("Memindai (${idx + 1}/${sorted.size}): ${cand.displayTitle}...")
            try {
                Rpf7Archive(cand.file, aesKey).use { arch ->
                    if (!arch.canReadToc) return@use

                    // 1) Cek langsung di level arsip utama
                    val directMatched = wanted.filter { arch.findResourceByName(it) != null }
                    if (directMatched.isNotEmpty()) {
                        hits.add(
                            PatchdayHit(
                                archiveFile = cand.file,
                                relativePath = cand.relPath,
                                displayTitle = cand.displayTitle,
                                nestedRpfName = null,
                                matchedFiles = directMatched.sorted(),
                                patchdayNumber = cand.patchdayNumber,
                                isModsFolder = cand.isMods
                            )
                        )
                        return@use
                    }

                    // 2) Cek nested vehicles.rpf / *vehicle*.rpf
                    val nestedList = arch.searchAll(".rpf")
                        .filterIsInstance<RpfEntry.BinaryFile>()
                        .filter {
                            val low = it.name.lowercase(Locale.ROOT)
                            low == "vehicles.rpf" || low.contains("vehicle")
                        }
                        .sortedBy { if (it.name.equals("vehicles.rpf", ignoreCase = true)) 0 else 1 }

                    for (nested in nestedList) {
                        val approx = maxOf(nested.uncompressedSize, nested.storedSize)
                        if (approx > MAX_SCAN_NESTED_BYTES) continue

                        val tmp = File.createTempFile("rpf_pdscan_", ".rpf", context.cacheDir)
                        try {
                            tmp.outputStream().use { out ->
                                arch.extractEntry(nested, out)
                            }
                            if (tmp.length() < 16L) continue
                            Rpf7Archive(tmp, aesKey).use { nestedArch ->
                                if (!nestedArch.canReadToc) return@use
                                val nestedMatched = wanted.filter { nestedArch.findResourceByName(it) != null }
                                if (nestedMatched.isNotEmpty()) {
                                    hits.add(
                                        PatchdayHit(
                                            archiveFile = cand.file,
                                            relativePath = cand.relPath,
                                            displayTitle = cand.displayTitle,
                                            nestedRpfName = nested.name,
                                            matchedFiles = nestedMatched.sorted(),
                                            patchdayNumber = cand.patchdayNumber,
                                            isModsFolder = cand.isMods
                                        )
                                    )
                                }
                            }
                        } catch (_: Exception) {
                            // Lewati nested yang gagal dibaca
                        } finally {
                            runCatching { tmp.delete() }
                        }
                    }
                }
            } catch (_: Exception) {
                // Lewati arsip yang terkunci/error
            }
        }

        // Tandai hit teratas sebagai prioritas tertinggi
        return hits.mapIndexed { i, h -> h.copy(isHighestPriority = (i == 0)) }
    }
}
