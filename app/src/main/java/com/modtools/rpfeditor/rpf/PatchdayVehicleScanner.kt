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

data class PatchdayScanResult(
    val hits: List<PatchdayHit>,
    val scannedArchives: Int,
    val skippedLocked: Int,
    val totalCandidates: Int,
    val gameDirPath: String
)

object PatchdayVehicleScanner {

    private const val MAX_SCAN_NESTED_BYTES = 4096L * 1024L * 1024L
    private const val MAX_WALK_DEPTH = 7
    private val PATCHDAY_REGEX = Regex("patchday(\\d+)", RegexOption.IGNORE_CASE)

    private val SKIP_DIRS = setOf(
        "audio", "sfx", "movies", "shaders", "anim", "animations",
        "cutscenes", "cache", "crash", ".git", "screenshots", "logs"
    )

    private val SKIP_NESTED_TOKENS = listOf(
        "ped", "audio", "sfx", "radio", "music", "weapon", "anim",
        "cutscene", "clip", "script", "texture", "metadata", "movie",
        "prop", "building", "road", "city", "cloud", "water"
    )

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

    private fun parsePatchdayNumber(text: String): Int {
        val m = PATCHDAY_REGEX.find(text) ?: return -1
        return m.groupValues[1].toIntOrNull() ?: -1
    }

    private data class Candidate(
        val file: File,
        val displayTitle: String,
        val patchdayNumber: Int,
        val isMods: Boolean,
        val relPath: String
    )

    private fun shouldSkipDir(dir: File): Boolean {
        val low = dir.name.lowercase(Locale.ROOT)
        return low in SKIP_DIRS
    }

    private fun collectAllDlcAndVehicleArchives(gameDir: File, onProgress: ((String) -> Unit)?): List<Candidate> {
        val seenPaths = mutableSetOf<String>()
        val candidates = mutableListOf<Candidate>()

        fun addCandidate(f: File) {
            if (!f.exists() || !f.isFile || f.length() < 16L) return
            val abs = f.absolutePath
            if (!seenPaths.add(abs)) return
            val rel = abs.removePrefix(gameDir.absolutePath).trimStart('/')
            val relLow = rel.lowercase(Locale.ROOT)
            val fileLow = f.name.lowercase(Locale.ROOT)
            val parentName = f.parentFile?.name ?: f.nameWithoutExtension
            val isMods = relLow.contains("/mods/") || relLow.startsWith("mods/")
            val rawPd = parsePatchdayNumber(rel)

            val (pdNum, label) = when {
                rawPd >= 0 -> rawPd to "${if (isMods) "MODS • " else ""}$parentName"
                fileLow == "androide.rpf" || fileLow == "x64e.rpf" -> -1 to "${if (isMods) "MODS • " else ""}${f.name} (base)"
                else -> 0 to "${if (isMods) "MODS • " else ""}$parentName (${f.name})"
            }
            candidates.add(Candidate(f, label, pdNum, isMods, rel))
        }

        fun walk(dir: File, depth: Int) {
            if (depth > MAX_WALK_DEPTH || !dir.isDirectory) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.isDirectory) {
                    if (!shouldSkipDir(child)) {
                        walk(child, depth + 1)
                    }
                } else if (child.isFile) {
                    val nameLow = child.name.lowercase(Locale.ROOT)
                    if (!nameLow.endsWith(".rpf")) continue
                    val pathLow = child.absolutePath.lowercase(Locale.ROOT)
                    val isDlcFolder = pathLow.contains("dlc") || pathLow.contains("patchday")
                    val isVehicleRpf = nameLow == "dlc.rpf" ||
                        nameLow == "vehicles.rpf" ||
                        nameLow.contains("vehicle") ||
                        nameLow == "androide.rpf" ||
                        nameLow == "x64e.rpf"
                    if (isVehicleRpf || isDlcFolder) {
                        addCandidate(child)
                    }
                }
            }
        }

        onProgress?.invoke("Mengumpulkan seluruh arsip dlcpacks & vehicles...")
        walk(gameDir, 0)

        return candidates.sortedWith(
            compareByDescending<Candidate> { it.patchdayNumber }
                .thenByDescending { it.isMods }
                .thenBy { it.displayTitle.lowercase(Locale.ROOT) }
        )
    }

    fun scan(
        context: Context,
        gameDir: File,
        targetFileNames: List<String>,
        aesKey: ByteArray?,
        onProgress: ((String) -> Unit)? = null
    ): PatchdayScanResult {
        if (targetFileNames.isEmpty() || !gameDir.exists() || !gameDir.isDirectory) {
            return PatchdayScanResult(emptyList(), 0, 0, 0, gameDir.absolutePath)
        }

        val wanted = targetFileNames.map { it.lowercase(Locale.ROOT) }.toSet()
        val sorted = collectAllDlcAndVehicleArchives(gameDir, onProgress)

        val hits = mutableListOf<PatchdayHit>()
        var scannedArchives = 0
        var skippedLocked = 0

        for ((idx, cand) in sorted.withIndex()) {
            onProgress?.invoke("Memindai (${idx + 1}/${sorted.size}): ${cand.displayTitle}...")
            try {
                Rpf7Archive(cand.file, aesKey).use { arch ->
                    if (!arch.canReadToc) {
                        skippedLocked++
                        return@use
                    }
                    scannedArchives++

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

                    // 2) Cek seluruh nested .rpf di dalam dlc.rpf (prioritas vehicles.rpf / *vehicle*.rpf)
                    val nestedList = arch.searchAll(".rpf")
                        .filterIsInstance<RpfEntry.BinaryFile>()
                        .filter { entry ->
                            val low = entry.name.lowercase(Locale.ROOT)
                            val isVeh = low == "vehicles.rpf" || low.contains("vehicle")
                            isVeh || SKIP_NESTED_TOKENS.none { tok -> low.contains(tok) }
                        }
                        .sortedBy { entry ->
                            val low = entry.name.lowercase(Locale.ROOT)
                            when {
                                low == "vehicles.rpf" -> 0
                                low.contains("vehicle") -> 1
                                else -> 2
                            }
                        }

                    for (nested in nestedList) {
                        val approx = maxOf(nested.uncompressedSize, nested.storedSize)
                        if (approx > MAX_SCAN_NESTED_BYTES || approx < 16L) continue

                        val tmp = File.createTempFile("rpf_pdscan_", ".rpf", context.cacheDir)
                        try {
                            tmp.outputStream().use { out ->
                                arch.extractEntry(nested, out)
                            }
                            if (tmp.length() < 16L) continue
                            Rpf7Archive(tmp, aesKey).use { nestedArch ->
                                if (!nestedArch.canReadToc) {
                                    skippedLocked++
                                    return@use
                                }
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
                skippedLocked++
            }
        }

        val ranked = hits.mapIndexed { i, h -> h.copy(isHighestPriority = (i == 0)) }
        return PatchdayScanResult(
            hits = ranked,
            scannedArchives = scannedArchives,
            skippedLocked = skippedLocked,
            totalCandidates = sorted.size,
            gameDirPath = gameDir.absolutePath
        )
    }
}
