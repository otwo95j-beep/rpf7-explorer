package com.modtools.rpfeditor.rpf

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream

data class ModInstallReport(
    val replacedFiles: List<String>,
    val registeredDlcPacks: List<String>,
    val copiedDlcFiles: List<String>,
    val skippedFiles: List<String>,
    val notes: List<String>
)

object ModPackageInstaller {

    private const val MAGIC_RSC7 = 0x37435352

    private val TEXT_EXTENSIONS = setOf(
        ".xml", ".meta", ".dat", ".gxt2", ".ini", ".cfg", ".txt", ".ymt", ".pso"
    )

    private val RESOURCE_EXTENSIONS = setOf(
        ".yft", ".ytd", ".ydr", ".ydd", ".ybn", ".ycd", ".ypt", ".ymap", ".ytyp"
    )

    /**
     * File dari paket .OIV PC yang sering memicu crash / allocator guard overrun
     * (sysMemSimpleAllocator) di port GTA V Android bila ditimpa otomatis.
     */
    private val UNSAFE_AUTO_REPLACE_FILES = setOf(
        "rockstar_logos.bik",
        "graphics.ytd"
    )

    private fun readMagicLE(bytes: ByteArray): Int {
        if (bytes.size < 4) return 0
        return (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
    }

    /**
     * Membaca paket mod .ZIP atau .OIV secara langsung via ZipInputStream:
     * 1. Validasi header RSC7 untuk file resource & hindari overwrite file berisiko (.bik, graphics.ytd).
     * 2. Pertahankan mode kompresi asli entri target (match.isCompressed) agar struktur RPF tetap stabil.
     * 3. Cegah duplikasi file dari folder optional/preset .OIV agar tidak saling menimpa.
     * 4. Jika ditemukan dlc.rpf (add-on mobil), otomatis salin ke dlcpacks/<nama>/ dan daftarkan di dlclist.xml.
     */
    fun installFromZip(
        archive: Rpf7Archive,
        zipStream: InputStream,
        gtaBaseDir: File?
    ): ModInstallReport {
        if (!archive.canWrite()) {
            throw IllegalStateException("Install mod langsung hanya mendukung arsip OPEN / NONE.")
        }

        val replaced = mutableListOf<String>()
        val registeredDlc = mutableListOf<String>()
        val copiedDlc = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val notes = mutableListOf<String>()

        var hasAssemblyXml = false
        val detectedDlcNames = linkedSetOf<String>()
        val seenFileNames = mutableSetOf<String>()
        var duplicateCount = 0
        var unsafeSkippedCount = 0

        ZipInputStream(zipStream.buffered()).use { zis ->
            var zipEntry = zis.nextEntry
            while (zipEntry != null) {
                val rawPath = zipEntry.name.replace("\\", "/")
                if (!zipEntry.isDirectory && !rawPath.startsWith("__MACOSX/") && !rawPath.endsWith(".DS_Store")) {
                    val fileName = rawPath.substringAfterLast('/')
                    val lowerName = fileName.lowercase(Locale.ROOT)
                    val lowerPath = rawPath.lowercase(Locale.ROOT)

                    if (lowerName == "assembly.xml") {
                        hasAssemblyXml = true
                        notes.add("Paket .OIV terdeteksi (assembly.xml ditemukan).")
                        zis.closeEntry()
                        zipEntry = zis.nextEntry
                        continue
                    }

                    // Deteksi add-on mobil dlc.rpf
                    if (lowerName == "dlc.rpf") {
                        val dlcName = extractDlcFolderName(rawPath)
                        if (dlcName != null) {
                            detectedDlcNames.add(dlcName)
                            if (gtaBaseDir != null && gtaBaseDir.exists() && gtaBaseDir.canWrite()) {
                                val targetDir = File(gtaBaseDir, "android/dlcpacks/$dlcName")
                                if (!targetDir.exists()) targetDir.mkdirs()
                                val targetFile = File(targetDir, "dlc.rpf")
                                FileOutputStream(targetFile).use { fos ->
                                    zis.copyTo(fos, bufferSize = 64 * 1024)
                                }
                                copiedDlc.add("android/dlcpacks/$dlcName/dlc.rpf")
                                try {
                                    Rpf7Archive(targetFile).use { dlcArch ->
                                        if (dlcArch.canReadToc && dlcArch.canWrite()) {
                                            if (dlcArch.findDirectoriesByName("x64").isNotEmpty()) {
                                                val convLog = convertX64ToAndroid(dlcArch)
                                                notes.add("Auto-convert $dlcName: ${convLog.joinToString("; ")}")
                                            } else if (dlcArch.hasUnsortedDirectories()) {
                                                val fixed = dlcArch.fixTocOrderAndAlignment()
                                                notes.add("Auto-sort TOC $dlcName: $fixed direktori dirapikan.")
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    notes.add("Auto-convert $dlcName dilewati: ${e.message}")
                                }
                            } else {
                                notes.add("Folder dlcpacks belum bisa ditulis langsung; salin manual dlc.rpf ke dlcpacks/$dlcName/.")
                            }
                        } else {
                            skipped.add("$rawPath (nama folder dlcpack tidak terdeteksi)")
                        }
                        zis.closeEntry()
                        zipEntry = zis.nextEntry
                        continue
                    }

                    // Lewati folder backup/optional/readme umum di dalam .OIV agar tidak salah timpa
                    val isOptionalSubfolder = lowerPath.contains("/optional/") ||
                        lowerPath.contains("/optionals/") ||
                        lowerPath.contains("/backup/") ||
                        lowerPath.contains("/uninstall/") ||
                        lowerPath.contains("/uninstaller/")
                    if (isOptionalSubfolder) {
                        skipped.add("$fileName (folder optional/backup)")
                        zis.closeEntry()
                        zipEntry = zis.nextEntry
                        continue
                    }

                    val ext = if (lowerName.contains('.')) "." + lowerName.substringAfterLast('.') else ""

                    // Cegah overwrite otomatis file .OIV PC yang rawan bikin crash di Android
                    if (lowerName in UNSAFE_AUTO_REPLACE_FILES) {
                        unsafeSkippedCount++
                        skipped.add("$fileName (dilewati: rawan crash di Android)")
                        zis.closeEntry()
                        zipEntry = zis.nextEntry
                        continue
                    }

                    val matches = archive.findEntriesByName(fileName)
                    if (matches.isEmpty()) {
                        if (ext in TEXT_EXTENSIONS || ext in RESOURCE_EXTENSIONS) {
                            skipped.add(fileName)
                        }
                    } else if (!seenFileNames.add(lowerName)) {
                        duplicateCount++
                        skipped.add("$fileName (duplikat di dalam .ZIP/.OIV)")
                    } else {
                        val bytes = zis.readBytes()
                        if (bytes.isEmpty()) {
                            skipped.add("$fileName (kosong)")
                        } else {
                            for (match in matches) {
                                when (match) {
                                    is RpfEntry.BinaryFile -> {
                                        // Pertahankan kompresi asli entri di dalam arsip (lebih aman dari paksa ZLIB)
                                        val keepCompressed = match.isCompressed || (ext in TEXT_EXTENSIONS && match.storedSize > 0L)
                                        val res = archive.replaceBinaryBytes(match, bytes, keepCompressed)
                                        val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                                        val compTag = if (keepCompressed) "ZLIB" else "RAW"
                                        replaced.add("${match.name} ($mode, $compTag)")
                                    }
                                    is RpfEntry.ResourceFile -> {
                                        if (readMagicLE(bytes) != MAGIC_RSC7) {
                                            skipped.add("${match.name} (bukan header RSC7 valid)")
                                        } else {
                                            val res = archive.replaceResourceBytes(match, bytes)
                                            val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                                            replaced.add("${match.name} (RSC7, $mode)")
                                        }
                                    }
                                    is RpfEntry.Directory -> Unit
                                }
                            }
                        }
                    }
                }
                zis.closeEntry()
                zipEntry = zis.nextEntry
            }
        }

        if (unsafeSkippedCount > 0) {
            notes.add("$unsafeSkippedCount file PC berisiko (mis. graphics.ytd / rockstar_logos.bik) dilewati otomatis agar tidak crash.")
        }
        if (duplicateCount > 0) {
            notes.add("$duplicateCount file duplikat di .OIV dilewati agar preset tidak saling menimpa.")
        }

        // Auto-register detected dlcpacks into dlclist.xml if open archive has dlclist.xml
        if (detectedDlcNames.isNotEmpty()) {
            val dlcEntry = archive.findBinaryByName("dlclist.xml")
            if (dlcEntry != null) {
                val added = registerDlcPacksInArchive(archive, dlcEntry, detectedDlcNames.toList())
                registeredDlc.addAll(added)
            } else {
                notes.add("dlclist.xml tidak ditemukan di arsip ini. Buka update.rpf untuk mendaftarkan: ${detectedDlcNames.joinToString(", ")}.")
            }
        }

        if (hasAssemblyXml && replaced.isEmpty() && registeredDlc.isEmpty()) {
            notes.add("File isi .OIV tidak ada yang cocok dengan entri di arsip ini. Pastikan arsip yang dibuka sesuai (mis. update.rpf atau vehicles.rpf).")
        }

        return ModInstallReport(
            replacedFiles = replaced,
            registeredDlcPacks = registeredDlc,
            copiedDlcFiles = copiedDlc,
            skippedFiles = skipped,
            notes = notes
        )
    }

    /**
     * Mengubah folder 'x64' menjadi 'android' di TOC dan memperbarui referensi jalur 'x64/'
     * di content.xml serta setup2.xml (jika ada) agar kompatibel dengan port Android.
     */
    fun convertX64ToAndroid(archive: Rpf7Archive): List<String> {
        if (!archive.canWrite()) {
            throw IllegalStateException("Konversi x64 → android hanya mendukung arsip OPEN / NONE.")
        }
        val log = mutableListOf<String>()

        val x64Dirs = archive.findDirectoriesByName("x64")
        for (dir in x64Dirs) {
            archive.renameEntry(dir, "android")
            log.add("Folder '${dir.name}' (TOC #${dir.index}) → 'android'")
        }

        val xmlNames = listOf("content.xml", "setup2.xml")
        val pathRegex = Regex("""(?<![A-Za-z0-9_])x64/""", RegexOption.IGNORE_CASE)
        for (xmlName in xmlNames) {
            val entry = archive.findBinaryByName(xmlName) ?: continue
            val xml = String(archive.readEntryBytes(entry), Charsets.UTF_8)
            if (pathRegex.containsMatchIn(xml)) {
                val updated = pathRegex.replace(xml, "android/")
                archive.replaceBinaryBytes(entry, updated.toByteArray(Charsets.UTF_8), compress = entry.isCompressed)
                log.add("$xmlName: referensi 'x64/' diubah ke 'android/'")
            }
        }

        return log
    }

    fun readDlcList(archive: Rpf7Archive): List<String> {
        val dlcEntry = archive.findBinaryByName("dlclist.xml") ?: return emptyList()
        val xml = String(archive.readEntryBytes(dlcEntry), Charsets.UTF_8)
        val regex = Regex("""<Item>\s*dlcpacks:/([^/<\s]+)/?\s*</Item>""", RegexOption.IGNORE_CASE)
        return regex.findAll(xml).map { it.groupValues[1] }.toList()
    }

    fun addDlcPack(archive: Rpf7Archive, packName: String): Boolean {
        val clean = packName.trim().removePrefix("dlcpacks:/").trim('/')
        if (clean.isEmpty()) return false
        val dlcEntry = archive.findBinaryByName("dlclist.xml") ?: return false
        return registerDlcPacksInArchive(archive, dlcEntry, listOf(clean)).isNotEmpty()
    }

    fun removeDlcPack(archive: Rpf7Archive, packName: String): Boolean {
        val clean = packName.trim()
        val dlcEntry = archive.findBinaryByName("dlclist.xml") ?: return false
        val xml = String(archive.readEntryBytes(dlcEntry), Charsets.UTF_8)
        val regex = Regex("""\s*<Item>\s*dlcpacks:/${Regex.escape(clean)}/?\s*</Item>""", RegexOption.IGNORE_CASE)
        if (!regex.containsMatchIn(xml)) return false
        val updated = regex.replace(xml, "")
        archive.replaceBinaryBytes(dlcEntry, updated.toByteArray(Charsets.UTF_8), compress = dlcEntry.isCompressed)
        return true
    }

    private fun registerDlcPacksInArchive(
        archive: Rpf7Archive,
        dlcEntry: RpfEntry.BinaryFile,
        packNames: List<String>
    ): List<String> {
        var xml = String(archive.readEntryBytes(dlcEntry), Charsets.UTF_8)
        val added = mutableListOf<String>()

        for (name in packNames) {
            val clean = name.trim().removePrefix("dlcpacks:/").trim('/')
            if (clean.isEmpty()) continue
            val existsRegex = Regex("""dlcpacks:/${Regex.escape(clean)}/?\s*</Item>""", RegexOption.IGNORE_CASE)
            if (existsRegex.containsMatchIn(xml)) continue

            val newItem = "\t\t<Item>dlcpacks:/$clean/</Item>\n"
            val pathsClose = Regex("""</Paths>""", RegexOption.IGNORE_CASE)
            if (pathsClose.containsMatchIn(xml)) {
                xml = pathsClose.replaceFirst(xml, "$newItem\t</Paths>")
                added.add(clean)
            }
        }

        if (added.isNotEmpty()) {
            archive.replaceBinaryBytes(dlcEntry, xml.toByteArray(Charsets.UTF_8), compress = dlcEntry.isCompressed)
        }
        return added
    }

    private fun extractDlcFolderName(path: String): String? {
        val parts = path.split('/').filter { it.isNotBlank() }
        val idx = parts.indexOfLast { it.equals("dlc.rpf", ignoreCase = true) }
        if (idx <= 0) return null
        val candidate = parts[idx - 1].trim()
        if (candidate.isEmpty() || candidate.equals("dlcpacks", ignoreCase = true)) return null
        return candidate
    }
}
