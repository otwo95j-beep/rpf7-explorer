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

    private val TEXT_EXTENSIONS = setOf(
        ".xml", ".meta", ".dat", ".gxt2", ".ini", ".cfg", ".txt", ".ymt", ".pso"
    )

    private val RESOURCE_EXTENSIONS = setOf(
        ".yft", ".ytd", ".ydr", ".ydd", ".ybn", ".ycd", ".ypt", ".ymap", ".ytyp"
    )

    /**
     * Membaca paket mod .ZIP atau .OIV secara langsung via ZipInputStream:
     * 1. Mencocokkan file grafik/data (.xml, .meta, .dat, dll.) & resource (.yft, .ytd, dll.)
     *    terhadap entri yang sudah ada di arsip RPF7 yang sedang terbuka lalu langsung replace.
     * 2. Jika ditemukan dlc.rpf (add-on mobil), otomatis menyalin ke folder dlcpacks/<nama>/
     *    dan mendaftarkan <Item>dlcpacks:/<nama>/</Item> ke dlclist.xml (jika ada di arsip).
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

        ZipInputStream(zipStream.buffered()).use { zis ->
            var zipEntry = zis.nextEntry
            while (zipEntry != null) {
                val rawPath = zipEntry.name.replace("\\", "/")
                if (!zipEntry.isDirectory && !rawPath.startsWith("__MACOSX/") && !rawPath.endsWith(".DS_Store")) {
                    val fileName = rawPath.substringAfterLast('/')
                    val lowerName = fileName.lowercase(Locale.ROOT)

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
                                // Otomatis konversi x64 -> android + urutkan TOC + align 16-byte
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

                    val ext = if (lowerName.contains('.')) "." + lowerName.substringAfterLast('.') else ""
                    val matches = archive.findEntriesByName(fileName)

                    if (matches.isEmpty()) {
                        if (ext in TEXT_EXTENSIONS || ext in RESOURCE_EXTENSIONS) {
                            skipped.add(fileName)
                        }
                    } else {
                        val bytes = zis.readBytes()
                        val shouldCompress = ext in TEXT_EXTENSIONS
                        for (match in matches) {
                            when (match) {
                                is RpfEntry.BinaryFile -> {
                                    val res = archive.replaceBinaryBytes(match, bytes, shouldCompress)
                                    val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                                    val compTag = if (shouldCompress) "ZLIB" else "RAW"
                                    replaced.add("${match.name} ($mode, $compTag)")
                                }
                                is RpfEntry.ResourceFile -> {
                                    val res = archive.replaceResourceBytes(match, bytes)
                                    val mode = if (res.inPlace) "IN-PLACE" else "APPEND"
                                    replaced.add("${match.name} (RSC7, $mode)")
                                }
                                is RpfEntry.Directory -> Unit
                            }
                        }
                    }
                }
                zis.closeEntry()
                zipEntry = zis.nextEntry
            }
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
                archive.replaceBinaryBytes(entry, updated.toByteArray(Charsets.UTF_8), compress = true)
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
        archive.replaceBinaryBytes(dlcEntry, updated.toByteArray(Charsets.UTF_8), compress = true)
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
            archive.replaceBinaryBytes(dlcEntry, xml.toByteArray(Charsets.UTF_8), compress = true)
        }
        return added
    }

    private fun extractDlcFolderName(path: String): String? {
        val parts = path.split('/').filter { it.isNotBlank() }
        if (parts.size < 2) return null
        val folder = parts[parts.size - 2].trim()
        if (folder.equals("dlcpacks", ignoreCase = true) || folder.equals("content", ignoreCase = true)) {
            return null
        }
        return folder
    }
}
