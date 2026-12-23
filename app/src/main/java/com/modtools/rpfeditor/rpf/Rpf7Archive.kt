package com.modtools.rpfeditor.rpf

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class Rpf7Archive(
    val file: File,
    private val aesKey: ByteArray? = null
) : Closeable {

    companion object {
        // Retail PC RPF7 magic (bytes: 37 46 50 52 = "7FPR")
        const val MAGIC_RPF7_LE = 0x52504637
        // Alternate byte-order tag (bytes: 52 50 46 37 = "RPF7")
        const val MAGIC_RPF7_ASCII = 0x37465052
        // RSC7 header magic ("RSC7" little-endian)
        const val MAGIC_RSC7 = 0x37435352
        const val DIR_IDENT = 0x7FFFFF00
        const val BLOCK_SIZE = 512L
        const val HEADER_SIZE = 16L
        const val ENTRY_SIZE = 16
    }

    private val raf = RandomAccessFile(file, "r")

    lateinit var header: RpfHeader
        private set

    private var entries: MutableList<RpfEntry> = mutableListOf()
    private var namesTable: ByteArray = ByteArray(0)
    var canReadToc: Boolean = false
        private set
    var statusMessage: String? = null
        private set

    init {
        parseHeaderAndToc()
    }

    private fun parseHeaderAndToc() {
        if (raf.length() < HEADER_SIZE) {
            throw IllegalArgumentException("Ukuran file terlalu kecil untuk arsip RPF7.")
        }

        val hdrBuf = ByteArray(16)
        raf.seek(0)
        raf.readFully(hdrBuf)

        val bb = ByteBuffer.wrap(hdrBuf).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.int
        val entriesCount = bb.int
        val namesLength = bb.int
        val encTag = bb.int
        val encryption = RpfEncryption.fromTag(encTag)

        val isRpf7 = (version == MAGIC_RPF7_LE || version == MAGIC_RPF7_ASCII)
        header = RpfHeader(
            version = version,
            entriesCount = entriesCount,
            namesLength = namesLength,
            encryptionTag = encTag,
            encryption = encryption,
            isStandardRpf7 = isRpf7
        )

        if (!isRpf7) {
            statusMessage = "Magic header tidak dikenal (0x${version.toUInt().toString(16).uppercase()}). Pastikan ini file RPF7 GTA V."
            canReadToc = false
            return
        }

        if (entriesCount <= 0 || entriesCount > 2_000_000 || namesLength < 0 || namesLength > 64_000_000) {
            statusMessage = "Header tidak wajar (entries=$entriesCount, namesLength=$namesLength)."
            canReadToc = false
            return
        }

        val entriesByteLen = entriesCount * ENTRY_SIZE
        val requiredEnd = HEADER_SIZE + entriesByteLen + namesLength
        if (requiredEnd > raf.length()) {
            statusMessage = "Isi TOC terpotong atau file arsip tidak lengkap."
            canReadToc = false
            return
        }

        val rawEntries = ByteArray(entriesByteLen)
        val rawNames = ByteArray(namesLength)
        raf.seek(HEADER_SIZE)
        raf.readFully(rawEntries)
        raf.readFully(rawNames)

        val decEntries: ByteArray
        val decNames: ByteArray

        when (encryption) {
            RpfEncryption.OPEN, RpfEncryption.NONE -> {
                decEntries = rawEntries
                decNames = rawNames
            }
            RpfEncryption.AES -> {
                if (aesKey == null || aesKey.size != 32) {
                    statusMessage = "Arsip ini terenkripsi AES (0x0FFFFFF9). Import AES key (.bin 32 byte) milikmu untuk membuka daftar file."
                    canReadToc = false
                    return
                }
                decEntries = decryptAesEcb(rawEntries, aesKey)
                decNames = decryptAesEcb(rawNames, aesKey)
            }
            RpfEncryption.NG -> {
                statusMessage = "Arsip ini terenkripsi NG (0x0FEFFFFF). Versi ini mendukung browse/extract/replace langsung untuk arsip OPEN/NONE dan baca AES dengan key sendiri."
                canReadToc = false
                return
            }
            RpfEncryption.UNKNOWN -> {
                statusMessage = "Tag enkripsi tidak dikenal (0x${encTag.toUInt().toString(16).uppercase()}). Mencoba membaca sebagai unencrypted."
                decEntries = rawEntries
                decNames = rawNames
            }
        }

        namesTable = decNames
        parseEntries(decEntries, entriesCount)
        canReadToc = true
    }

    private fun decryptAesEcb(data: ByteArray, key: ByteArray): ByteArray {
        val out = data.copyOf()
        val fullLen = (data.size / 16) * 16
        if (fullLen <= 0) return out

        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        var buf = out.copyOfRange(0, fullLen)
        repeat(16) {
            buf = cipher.doFinal(buf)
        }
        System.arraycopy(buf, 0, out, 0, fullLen)
        return out
    }

    private fun parseEntries(data: ByteArray, count: Int) {
        val list = ArrayList<RpfEntry>(count)
        for (i in 0 until count) {
            val base = i * ENTRY_SIZE
            val x = readUInt32LE(data, base + 4)

            if (x == DIR_IDENT) {
                val nameOff = readUInt32LE(data, base)
                val entriesIdx = readUInt32LE(data, base + 8)
                val entriesCnt = readUInt32LE(data, base + 12)
                val name = readName(nameOff).ifEmpty { if (i == 0) "/" else "dir_$i" }
                list.add(RpfEntry.Directory(i, name, nameOff, entriesIdx, entriesCnt))
            } else if ((x and 0x80000000.toInt()) == 0) {
                val nameOff = readUInt16LE(data, base)
                val compSize = readUInt24LE(data, base + 2)
                val offBlocks = readUInt24LE(data, base + 5)
                val uncompSize = readUInt32LE(data, base + 8).toLong() and 0xFFFFFFFFL
                val encType = readUInt32LE(data, base + 12)
                val name = readName(nameOff).ifEmpty { "file_$i.bin" }
                list.add(RpfEntry.BinaryFile(i, name, nameOff, compSize, offBlocks, uncompSize, encType))
            } else {
                val nameOff = readUInt16LE(data, base)
                val fileSize = readUInt24LE(data, base + 2)
                val offBlocks = readUInt24LE(data, base + 5)
                val sysFlags = readUInt32LE(data, base + 8)
                val gfxFlags = readUInt32LE(data, base + 12)
                val name = readName(nameOff).ifEmpty { "res_$i.rsc" }
                list.add(RpfEntry.ResourceFile(i, name, nameOff, fileSize, offBlocks, sysFlags, gfxFlags))
            }
        }
        entries = list
    }

    private fun readName(offset: Int): String {
        if (offset < 0 || offset >= namesTable.size) return ""
        var end = offset
        while (end < namesTable.size && namesTable[end] != 0.toByte()) {
            end++
        }
        return String(namesTable, offset, end - offset, Charsets.UTF_8)
    }

    fun getRootDirectory(): RpfEntry.Directory? {
        return entries.firstOrNull() as? RpfEntry.Directory
    }

    fun getChildren(dir: RpfEntry.Directory): List<RpfEntry> {
        val start = dir.entriesIndex
        val end = (start + dir.entriesCount).coerceAtMost(entries.size)
        if (start < 0 || start >= entries.size || end <= start) return emptyList()
        return entries.subList(start, end)
            .sortedWith(compareBy<RpfEntry> { it !is RpfEntry.Directory }.thenBy { it.name.lowercase() })
    }

    fun searchAll(query: String): List<RpfEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return entries.drop(1)
            .filter { it.name.lowercase().contains(q) }
            .sortedWith(compareBy<RpfEntry> { it !is RpfEntry.Directory }.thenBy { it.name.lowercase() })
    }

    fun findEntriesByName(fileName: String): List<RpfEntry> {
        val target = fileName.trim().lowercase()
        return entries.filter { it !is RpfEntry.Directory && it.name.lowercase() == target }
    }

    fun findBinaryByName(fileName: String): RpfEntry.BinaryFile? {
        val target = fileName.trim().lowercase()
        return entries.firstOrNull {
            it is RpfEntry.BinaryFile && it.name.lowercase() == target
        } as? RpfEntry.BinaryFile
    }

    fun findResourceByName(fileName: String): RpfEntry.ResourceFile? {
        val target = fileName.trim().lowercase()
        return entries.firstOrNull {
            it is RpfEntry.ResourceFile && it.name.lowercase() == target
        } as? RpfEntry.ResourceFile
    }

    fun findResourcesByName(fileName: String): List<RpfEntry.ResourceFile> {
        val target = fileName.trim().lowercase()
        return entries.filterIsInstance<RpfEntry.ResourceFile>()
            .filter { it.name.lowercase() == target }
    }

    fun findBinariesByName(fileName: String): List<RpfEntry.BinaryFile> {
        val target = fileName.trim().lowercase()
        return entries.filterIsInstance<RpfEntry.BinaryFile>()
            .filter { it.name.lowercase() == target }
    }

    /**
     * Membangun peta index entri -> path relatif lowercase di dalam arsip ini
     * (mis. "player_zero/head_diff_000_a_whi.ytd").
     */
    fun buildEntryPathMap(): Map<Int, String> {
        val map = HashMap<Int, String>(entries.size)
        val rootDir = getRootDirectory() ?: return map
        fun walk(dir: RpfEntry.Directory, prefix: String) {
            val start = dir.entriesIndex
            val end = (start + dir.entriesCount).coerceAtMost(entries.size)
            if (start < 0 || start >= entries.size || end <= start) return
            for (i in start until end) {
                val child = entries[i]
                val childPath = if (prefix.isEmpty()) child.name.lowercase() else "$prefix/${child.name.lowercase()}"
                map[child.index] = childPath
                if (child is RpfEntry.Directory && child.index != dir.index) {
                    walk(child, childPath)
                }
            }
        }
        walk(rootDir, "")
        return map
    }

    fun findResourceByNameInFolder(
        fileName: String,
        folderHint: String,
        pathMap: Map<Int, String> = buildEntryPathMap()
    ): RpfEntry.ResourceFile? {
        val targetName = fileName.trim().lowercase()
        val hint = folderHint.trim().trim('/').lowercase()
        if (hint.isEmpty()) return findResourceByName(fileName)
        return entries.filterIsInstance<RpfEntry.ResourceFile>().firstOrNull { entry ->
            if (entry.name.lowercase() != targetName) return@firstOrNull false
            val rel = pathMap[entry.index] ?: return@firstOrNull false
            rel == "$hint/$targetName" || rel.endsWith("/$hint/$targetName") || rel.contains("/$hint/") || rel.startsWith("$hint/")
        }
    }

    fun findBinaryByNameInFolder(
        fileName: String,
        folderHint: String,
        pathMap: Map<Int, String> = buildEntryPathMap()
    ): RpfEntry.BinaryFile? {
        val targetName = fileName.trim().lowercase()
        val hint = folderHint.trim().trim('/').lowercase()
        if (hint.isEmpty()) return findBinaryByName(fileName)
        return entries.filterIsInstance<RpfEntry.BinaryFile>().firstOrNull { entry ->
            if (entry.name.lowercase() != targetName) return@firstOrNull false
            val rel = pathMap[entry.index] ?: return@firstOrNull false
            rel == "$hint/$targetName" || rel.endsWith("/$hint/$targetName") || rel.contains("/$hint/") || rel.startsWith("$hint/")
        }
    }

    fun hasVehicleResources(): Boolean {
        return entries.any {
            it is RpfEntry.ResourceFile && it.name.lowercase().endsWith(".yft")
        }
    }

    fun canWrite(): Boolean =
        header.encryption == RpfEncryption.OPEN || header.encryption == RpfEncryption.NONE

    fun findDirectoriesByName(dirName: String): List<RpfEntry.Directory> {
        val target = dirName.trim().lowercase()
        return entries.filterIsInstance<RpfEntry.Directory>()
            .filter { it.index != 0 && it.name.lowercase() == target }
    }

    /**
     * Mengecek apakah ada direktori yang anak-anaknya belum urut abjad (syarat binary search RAGE engine GTA V).
     */
    fun hasUnsortedDirectories(): Boolean {
        for (e in entries) {
            if (e is RpfEntry.Directory && e.entriesCount > 1) {
                val start = e.entriesIndex
                val end = (start + e.entriesCount).coerceAtMost(entries.size)
                for (i in start until end - 1) {
                    if (entries[i].name.lowercase() > entries[i + 1].name.lowercase()) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Mengurutkan ulang semua slice direktori secara alfabetis (case-insensitive) +
     * meratakan panjang namesTable ke kelipatan 16 byte agar fiPackfile GTA V (binary search)
     * dapat menemukan folder yang baru diubah namanya (mis. 'x64' -> 'android').
     */
    fun fixTocOrderAndAlignment(): Int {
        if (!canWrite()) {
            throw IllegalStateException("Perbaikan TOC hanya mendukung arsip OPEN / NONE.")
        }

        val tocBase = HEADER_SIZE + header.entriesCount.toLong() * ENTRY_SIZE
        val minDataOffset = entries.mapNotNull { e ->
            when (e) {
                is RpfEntry.BinaryFile -> if (e.storedSize > 0) e.byteOffset else null
                is RpfEntry.ResourceFile -> e.byteOffset
                is RpfEntry.Directory -> null
            }
        }.minOrNull() ?: raf.length()

        // Kumpulkan semua 16-byte raw entry buffer dari file
        val rawToc = ByteArray(header.entriesCount * ENTRY_SIZE)
        raf.seek(HEADER_SIZE)
        raf.readFully(rawToc)

        var sortedDirs = 0
        for (dir in entries.toList()) {
            if (dir is RpfEntry.Directory && dir.entriesCount > 1) {
                val start = dir.entriesIndex
                val end = (start + dir.entriesCount).coerceAtMost(entries.size)
                val slice = entries.subList(start, end)
                val isSorted = (0 until slice.size - 1).all { idx ->
                    slice[idx].name.lowercase() <= slice[idx + 1].name.lowercase()
                }
                if (!isSorted) {
                    // Pasangkan index asal dengan raw 16-byte + entry
                    val pairs = (start until end).map { idx ->
                        val off = idx * ENTRY_SIZE
                        Triple(idx, entries[idx], rawToc.copyOfRange(off, off + ENTRY_SIZE))
                    }.sortedBy { it.second.name.lowercase() }

                    pairs.forEachIndexed { offsetIdx, (_, entryObj, rawBytes) ->
                        val dstIdx = start + offsetIdx
                        System.arraycopy(rawBytes, 0, rawToc, dstIdx * ENTRY_SIZE, ENTRY_SIZE)
                        entries[dstIdx] = when (entryObj) {
                            is RpfEntry.Directory -> entryObj.copy(index = dstIdx)
                            is RpfEntry.BinaryFile -> entryObj.copy(index = dstIdx)
                            is RpfEntry.ResourceFile -> entryObj.copy(index = dstIdx)
                        }
                    }
                    sortedDirs++
                }
            }
        }

        val alignedNamesLen = alignUp(namesTable.size.toLong(), 16L).toInt()
        val padNeeded = alignedNamesLen - namesTable.size
        val canPad = (tocBase + alignedNamesLen.toLong()) <= minDataOffset

        val writeRaf = RandomAccessFile(file, "rw")
        try {
            if (sortedDirs > 0) {
                writeRaf.seek(HEADER_SIZE)
                writeRaf.write(rawToc)
            }
            if (padNeeded > 0 && canPad) {
                writeRaf.seek(tocBase + namesTable.size.toLong())
                writeRaf.write(ByteArray(padNeeded))
                val lenBuf = ByteArray(4)
                writeUInt32LE(lenBuf, 0, alignedNamesLen)
                writeRaf.seek(8L)
                writeRaf.write(lenBuf)
                namesTable = namesTable + ByteArray(padNeeded)
                header = header.copy(namesLength = alignedNamesLen)
            }
            return sortedDirs
        } finally {
            writeRaf.close()
        }
    }

    /**
     * Mengubah nama entri (folder atau file) di dalam names table tanpa menulis ulang data 2GB+,
     * lalu otomatis mengurutkan ulang TOC & meratakan namesLength ke kelipatan 16 byte.
     */
    fun renameEntry(entry: RpfEntry, newName: String): Boolean {
        if (!canWrite()) {
            throw IllegalStateException("Ubah nama hanya mendukung arsip OPEN / NONE.")
        }
        val cleanName = newName.trim()
        if (cleanName.isEmpty()) {
            throw IllegalArgumentException("Nama baru tidak boleh kosong.")
        }

        val nameBytes = cleanName.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        val tocBase = HEADER_SIZE + header.entriesCount.toLong() * ENTRY_SIZE

        val minDataOffset = entries.mapNotNull { e ->
            when (e) {
                is RpfEntry.BinaryFile -> if (e.storedSize > 0) e.byteOffset else null
                is RpfEntry.ResourceFile -> e.byteOffset
                is RpfEntry.Directory -> null
            }
        }.minOrNull() ?: raf.length()

        val newNameOffset = namesTable.size
        val rawNewNamesLen = newNameOffset + nameBytes.size
        val alignedNewNamesLen = alignUp(rawNewNamesLen.toLong(), 16L).toInt()
        val newNamesEnd = tocBase + alignedNewNamesLen.toLong()
        if (newNamesEnd > minDataOffset) {
            throw IllegalStateException(
                "Ruang header tidak cukup untuk menambah nama '$cleanName' " +
                "(butuh $alignedNewNamesLen B, tersedia ${minDataOffset - tocBase} B)."
            )
        }
        if (entry !is RpfEntry.Directory && newNameOffset > 0xFFFF) {
            throw IllegalStateException("Offset nama file melebihi batas 16-bit RPF7.")
        }

        val padBytes = ByteArray(alignedNewNamesLen - rawNewNamesLen)
        val newNamesTable = namesTable + nameBytes + padBytes
        val writeRaf = RandomAccessFile(file, "rw")
        try {
            // 1. Tulis string baru + 16-byte padding di ujung names table
            writeRaf.seek(tocBase + newNameOffset.toLong())
            writeRaf.write(nameBytes)
            if (padBytes.isNotEmpty()) writeRaf.write(padBytes)

            // 2. Update header.namesLength (offset 0x08, kelipatan 16 byte)
            val lenBuf = ByteArray(4)
            writeUInt32LE(lenBuf, 0, newNamesTable.size)
            writeRaf.seek(8L)
            writeRaf.write(lenBuf)

            // 3. Update nameOffset pada entri TOC
            val entryPos = HEADER_SIZE + entry.index.toLong() * ENTRY_SIZE
            val tocBuf = ByteArray(ENTRY_SIZE)
            writeRaf.seek(entryPos)
            writeRaf.readFully(tocBuf)

            if (entry is RpfEntry.Directory) {
                writeUInt32LE(tocBuf, 0, newNameOffset)
            } else {
                tocBuf[0] = (newNameOffset and 0xFF).toByte()
                tocBuf[1] = ((newNameOffset shr 8) and 0xFF).toByte()
            }
            writeRaf.seek(entryPos)
            writeRaf.write(tocBuf)

            // 4. Sinkronisasi state di memori
            namesTable = newNamesTable
            header = header.copy(namesLength = newNamesTable.size)
            entries[entry.index] = when (entry) {
                is RpfEntry.Directory -> entry.copy(name = cleanName, nameOffset = newNameOffset)
                is RpfEntry.BinaryFile -> entry.copy(name = cleanName, nameOffset = newNameOffset)
                is RpfEntry.ResourceFile -> entry.copy(name = cleanName, nameOffset = newNameOffset)
            }
        } finally {
            writeRaf.close()
        }

        // 5. WAJIB: Urutkan ulang direktori agar binary search GTA V menemukan 'android'!
        fixTocOrderAndAlignment()
        return true
    }

    fun getTotalEntries(): Int = entries.size

    fun readEntryBytes(entry: RpfEntry): ByteArray {
        val baos = ByteArrayOutputStream()
        extractEntry(entry, baos)
        return baos.toByteArray()
    }

    fun extractEntry(entry: RpfEntry, outStream: OutputStream) {
        when (entry) {
            is RpfEntry.Directory -> throw IllegalArgumentException("Folder tidak bisa diekstrak langsung.")
            is RpfEntry.BinaryFile -> {
                if (entry.encryptionType != 0 && !canWrite()) {
                    throw IllegalStateException("File ini terenkripsi (encryptionType=${entry.encryptionType}).")
                }
                val startOffset = entry.byteOffset
                val length = entry.storedSize
                if (startOffset + length > raf.length()) {
                    throw IllegalStateException("Offset file melebihi ukuran arsip.")
                }
                if (entry.isCompressed) {
                    val compressed = ByteArray(length.toInt())
                    raf.seek(startOffset)
                    raf.readFully(compressed)
                    decompressRawDeflate(compressed, outStream)
                } else {
                    copyStreamRange(startOffset, length, outStream)
                }
            }
            is RpfEntry.ResourceFile -> {
                val startOffset = entry.byteOffset
                val length = entry.fileSize.toLong()
                if (entry.isExtendedSize) {
                    throw IllegalStateException("Resource extended (>16MB) belum didukung untuk ekstraksi langsung.")
                }
                if (startOffset + length > raf.length()) {
                    throw IllegalStateException("Offset resource melebihi ukuran arsip.")
                }
                copyStreamRange(startOffset, length, outStream)
            }
        }
    }

    private fun copyStreamRange(startOffset: Long, length: Long, outStream: OutputStream) {
        raf.seek(startOffset)
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read == -1) break
            outStream.write(buffer, 0, read)
            remaining -= read
        }
        outStream.flush()
    }

    private fun decompressRawDeflate(input: ByteArray, outStream: OutputStream) {
        val inflater = Inflater(true)
        try {
            inflater.setInput(input)
            val buffer = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    outStream.write(buffer, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            outStream.flush()
        } finally {
            inflater.end()
        }
    }

    /**
     * Mengganti isi BinaryFile pada arsip OPEN / NONE secara streaming.
     * - Jika muat di slot 512-byte lama: ditulis in-place.
     * - Jika lebih besar: di-append di akhir arsip (aligned 512-byte) lalu TOC diperbarui.
     */

    /**
     * Streaming RAW write untuk file biner / nested .RPF berukuran besar (>16 MB, mis. vehicles.rpf 688 MB).
     * Menulis per blok 64 KB langsung ke arsip induk tanpa memuat seluruh file ke RAM.
     * Pada RPF7, saat compressedSize == 0 (RAW), uncompressedSize mendukung 32-bit penuh (hingga 4 GB).
     */
    fun replaceBinaryFromFileStreaming(
        entry: RpfEntry.BinaryFile,
        sourceFile: File
    ): ReplaceResult {
        if (!canWrite()) {
            throw IllegalStateException("Replace langsung saat ini hanya mendukung arsip OPEN / NONE.")
        }
        val fileLen = sourceFile.length()
        if (fileLen <= 0L) {
            throw IllegalArgumentException("File sumber kosong.")
        }
        if (fileLen > 0xFFFFFFFFL) {
            throw IllegalArgumentException("Ukuran file melebihi batas 4 GB RPF7.")
        }

        val oldSlotEnd = alignUp(entry.byteOffset + entry.storedSize, BLOCK_SIZE)
        val oldSlotCapacity = oldSlotEnd - entry.byteOffset
        val minDataOffset = HEADER_SIZE + header.entriesCount.toLong() * ENTRY_SIZE + header.namesLength.toLong()

        val writeRaf = RandomAccessFile(file, "rw")
        try {
            val newOffsetBlocks: Int
            val usedInPlace: Boolean
            val targetOffset: Long

            if (fileLen <= oldSlotCapacity && entry.byteOffset >= minDataOffset) {
                targetOffset = entry.byteOffset
                newOffsetBlocks = entry.offsetBlocks
                usedInPlace = true
            } else {
                val alignedEnd = alignUp(writeRaf.length(), BLOCK_SIZE)
                if (alignedEnd > writeRaf.length()) {
                    writeRaf.seek(writeRaf.length())
                    writeRaf.write(ByteArray((alignedEnd - writeRaf.length()).toInt()))
                }
                val newBlocksLong = alignedEnd / BLOCK_SIZE
                if (newBlocksLong > 0xFFFFFFL) {
                    throw IllegalStateException("Arsip melebihi batas offset 24-bit RPF7 (8 GB).")
                }
                targetOffset = alignedEnd
                newOffsetBlocks = newBlocksLong.toInt()
                usedInPlace = false
            }

            writeRaf.seek(targetOffset)
            val buf = ByteArray(64 * 1024)
            var totalWritten = 0L
            sourceFile.inputStream().use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    writeRaf.write(buf, 0, n)
                    totalWritten += n
                }
            }

            // Pad sisa slot / block alignment
            val padLen = if (usedInPlace) {
                oldSlotCapacity - totalWritten
            } else {
                alignUp(totalWritten, BLOCK_SIZE) - totalWritten
            }
            var remainingPad = padLen
            val zeroBuf = ByteArray(32 * 1024)
            while (remainingPad > 0L) {
                val chunk = minOf(remainingPad, zeroBuf.size.toLong()).toInt()
                writeRaf.write(zeroBuf, 0, chunk)
                remainingPad -= chunk
            }

            val entryPos = HEADER_SIZE + entry.index.toLong() * ENTRY_SIZE
            val tocBuf = ByteArray(ENTRY_SIZE)
            writeRaf.seek(entryPos)
            writeRaf.readFully(tocBuf)

            writeUInt24LE(tocBuf, 2, 0) // RAW / uncompressed
            writeUInt24LE(tocBuf, 5, newOffsetBlocks)
            writeUInt32LE(tocBuf, 8, totalWritten.toInt())
            writeUInt32LE(tocBuf, 12, 0)

            writeRaf.seek(entryPos)
            writeRaf.write(tocBuf)

            entries[entry.index] = entry.copy(
                compressedSize = 0,
                offsetBlocks = newOffsetBlocks,
                uncompressedSize = totalWritten,
                encryptionType = 0
            )

            return ReplaceResult(
                inPlace = usedInPlace,
                newOffsetBytes = newOffsetBlocks.toLong() * BLOCK_SIZE,
                storedBytes = totalWritten,
                uncompressedBytes = totalWritten
            )
        } finally {
            writeRaf.close()
        }
    }

    fun replaceBinaryFile(
        entry: RpfEntry.BinaryFile,
        newDataStream: InputStream,
        compress: Boolean
    ): ReplaceResult {
        if (!canWrite()) {
            throw IllegalStateException("Replace langsung saat ini hanya mendukung arsip OPEN / NONE.")
        }

        val rawBytes = newDataStream.readBytes()
        return replaceBinaryBytes(entry, rawBytes, compress)
    }

    fun replaceBinaryBytes(
        entry: RpfEntry.BinaryFile,
        rawBytes: ByteArray,
        compress: Boolean
    ): ReplaceResult {
        if (!canWrite()) {
            throw IllegalStateException("Replace langsung saat ini hanya mendukung arsip OPEN / NONE.")
        }

        val uncompSize = rawBytes.size.toLong()
        val payloadBytes: ByteArray
        val compSizeField: Int

        if (compress) {
            val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
            try {
                deflater.setInput(rawBytes)
                deflater.finish()
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                while (!deflater.finished()) {
                    val n = deflater.deflate(buf)
                    baos.write(buf, 0, n)
                }
                payloadBytes = baos.toByteArray()
                compSizeField = payloadBytes.size
            } finally {
                deflater.end()
            }
        } else {
            payloadBytes = rawBytes
            compSizeField = 0
        }

        if (payloadBytes.size > 0xFFFFFF) {
            throw IllegalArgumentException("Ukuran payload melebihi batas 16 MB untuk entri biner RPF7.")
        }

        val oldSlotEnd = alignUp(entry.byteOffset + entry.storedSize, BLOCK_SIZE)
        val oldSlotCapacity = oldSlotEnd - entry.byteOffset

        val writeRaf = RandomAccessFile(file, "rw")
        try {
            val newOffsetBlocks: Int
            val usedInPlace: Boolean
            val minDataOffset = HEADER_SIZE + header.entriesCount.toLong() * ENTRY_SIZE + header.namesLength.toLong()

            if (payloadBytes.size.toLong() <= oldSlotCapacity && entry.byteOffset >= minDataOffset) {
                writeRaf.seek(entry.byteOffset)
                writeRaf.write(payloadBytes)
                val pad = (oldSlotCapacity - payloadBytes.size).toInt()
                if (pad > 0) writeRaf.write(ByteArray(pad))
                newOffsetBlocks = entry.offsetBlocks
                usedInPlace = true
            } else {
                val alignedEnd = alignUp(writeRaf.length(), BLOCK_SIZE)
                if (alignedEnd > writeRaf.length()) {
                    writeRaf.seek(writeRaf.length())
                    writeRaf.write(ByteArray((alignedEnd - writeRaf.length()).toInt()))
                }
                val newBlocksLong = alignedEnd / BLOCK_SIZE
                if (newBlocksLong > 0xFFFFFFL) {
                    throw IllegalStateException("Arsip melebihi batas offset 24-bit RPF7 (8 GB).")
                }
                writeRaf.seek(alignedEnd)
                writeRaf.write(payloadBytes)
                val endPad = (alignUp(payloadBytes.size.toLong(), BLOCK_SIZE) - payloadBytes.size).toInt()
                if (endPad > 0) writeRaf.write(ByteArray(endPad))
                newOffsetBlocks = newBlocksLong.toInt()
                usedInPlace = false
            }

            val entryPos = HEADER_SIZE + entry.index.toLong() * ENTRY_SIZE
            val tocBuf = ByteArray(ENTRY_SIZE)
            writeRaf.seek(entryPos)
            writeRaf.readFully(tocBuf)

            writeUInt24LE(tocBuf, 2, compSizeField)
            writeUInt24LE(tocBuf, 5, newOffsetBlocks)
            writeUInt32LE(tocBuf, 8, uncompSize.toInt())
            writeUInt32LE(tocBuf, 12, 0)

            writeRaf.seek(entryPos)
            writeRaf.write(tocBuf)

            entries[entry.index] = entry.copy(
                compressedSize = compSizeField,
                offsetBlocks = newOffsetBlocks,
                uncompressedSize = uncompSize,
                encryptionType = 0
            )

            return ReplaceResult(
                inPlace = usedInPlace,
                newOffsetBytes = newOffsetBlocks.toLong() * BLOCK_SIZE,
                storedBytes = payloadBytes.size.toLong(),
                uncompressedBytes = uncompSize
            )
        } finally {
            writeRaf.close()
        }
    }

    /**
     * Mengganti file Resource RSC7 (.yft, .ytd, .ydr, .ydd, dll.) pada arsip OPEN / NONE.
     * Otomatis membaca systemFlags & graphicsFlags jika file baru memiliki header RSC7 (16 byte).
     */
    fun replaceResourceFile(
        entry: RpfEntry.ResourceFile,
        newDataStream: InputStream
    ): ReplaceResult {
        if (!canWrite()) {
            throw IllegalStateException("Replace RSC7 hanya mendukung arsip OPEN / NONE.")
        }
        val payloadBytes = newDataStream.readBytes()
        return replaceResourceBytes(entry, payloadBytes)
    }

    fun replaceResourceBytes(
        entry: RpfEntry.ResourceFile,
        payloadBytes: ByteArray
    ): ReplaceResult {
        if (!canWrite()) {
            throw IllegalStateException("Replace RSC7 hanya mendukung arsip OPEN / NONE.")
        }
        if (payloadBytes.isEmpty()) {
            throw IllegalArgumentException("File pengganti kosong.")
        }
        val maxExtendedSize = 64 * 1024 * 1024
        if (payloadBytes.size > maxExtendedSize) {
            throw IllegalArgumentException("Ukuran resource melebihi batas aman RAM 64 MB.")
        }

        var newSysFlags = entry.systemFlags
        var newGfxFlags = entry.graphicsFlags
        if (payloadBytes.size >= 16) {
            val magic = readUInt32LE(payloadBytes, 0)
            if (magic == MAGIC_RSC7) {
                newSysFlags = readUInt32LE(payloadBytes, 8)
                newGfxFlags = readUInt32LE(payloadBytes, 12)
            }
        }

        val isExtendedWrite = payloadBytes.size >= 0xFFFFFF
        val tocSizeField = if (isExtendedWrite) 0xFFFFFF else payloadBytes.size
        val headerToWrite: ByteArray? = if (isExtendedWrite && payloadBytes.size >= 16) {
            val hdr = payloadBytes.copyOfRange(0, 16)
            val sz = payloadBytes.size
            // RPF7 extended RSC7 size scrambled in header bytes 7, 14, 5, 2 (CodeWalker / RageLib spec)
            hdr[7] = (sz and 0xFF).toByte()
            hdr[14] = ((sz ushr 8) and 0xFF).toByte()
            hdr[5] = ((sz ushr 16) and 0xFF).toByte()
            hdr[2] = ((sz ushr 24) and 0xFF).toByte()
            hdr
        } else {
            null
        }

        val oldSize = if (entry.isExtendedSize) 0L else entry.fileSize.toLong()
        val oldSlotEnd = alignUp(entry.byteOffset + oldSize, BLOCK_SIZE)
        val oldSlotCapacity = oldSlotEnd - entry.byteOffset

        val writeRaf = RandomAccessFile(file, "rw")
        try {
            val newOffsetBlocksRaw: Int
            val usedInPlace: Boolean
            val minDataOffset = HEADER_SIZE + header.entriesCount.toLong() * ENTRY_SIZE + header.namesLength.toLong()

            if (!entry.isExtendedSize && payloadBytes.size.toLong() <= oldSlotCapacity && entry.byteOffset >= minDataOffset) {
                writeRaf.seek(entry.byteOffset)
                if (headerToWrite != null) {
                    writeRaf.write(headerToWrite)
                    writeRaf.write(payloadBytes, 16, payloadBytes.size - 16)
                } else {
                    writeRaf.write(payloadBytes)
                }
                val pad = (oldSlotCapacity - payloadBytes.size).toInt()
                if (pad > 0) writeRaf.write(ByteArray(pad))
                newOffsetBlocksRaw = entry.offsetBlocks
                usedInPlace = true
            } else {
                val alignedEnd = alignUp(writeRaf.length(), BLOCK_SIZE)
                if (alignedEnd > writeRaf.length()) {
                    writeRaf.seek(writeRaf.length())
                    writeRaf.write(ByteArray((alignedEnd - writeRaf.length()).toInt()))
                }
                val newBlocksLong = alignedEnd / BLOCK_SIZE
                if (newBlocksLong > 0x7FFFFFL) {
                    throw IllegalStateException("Arsip melebihi batas offset RSC7 (4 GB).")
                }
                writeRaf.seek(alignedEnd)
                if (headerToWrite != null) {
                    writeRaf.write(headerToWrite)
                    writeRaf.write(payloadBytes, 16, payloadBytes.size - 16)
                } else {
                    writeRaf.write(payloadBytes)
                }
                val endPad = (alignUp(payloadBytes.size.toLong(), BLOCK_SIZE) - payloadBytes.size).toInt()
                if (endPad > 0) writeRaf.write(ByteArray(endPad))
                // Keep bit 23 (0x800000) set for resource entries
                newOffsetBlocksRaw = (newBlocksLong.toInt() and 0x7FFFFF) or 0x800000
                usedInPlace = false
            }

            val entryPos = HEADER_SIZE + entry.index.toLong() * ENTRY_SIZE
            val tocBuf = ByteArray(ENTRY_SIZE)
            writeRaf.seek(entryPos)
            writeRaf.readFully(tocBuf)

            writeUInt24LE(tocBuf, 2, tocSizeField)
            writeUInt24LE(tocBuf, 5, newOffsetBlocksRaw)
            writeUInt32LE(tocBuf, 8, newSysFlags)
            writeUInt32LE(tocBuf, 12, newGfxFlags)

            writeRaf.seek(entryPos)
            writeRaf.write(tocBuf)

            val newOffsetBytes = (newOffsetBlocksRaw and 0x7FFFFF).toLong() * BLOCK_SIZE
            entries[entry.index] = entry.copy(
                fileSize = tocSizeField,
                offsetBlocks = newOffsetBlocksRaw,
                systemFlags = newSysFlags,
                graphicsFlags = newGfxFlags
            )

            return ReplaceResult(
                inPlace = usedInPlace,
                newOffsetBytes = newOffsetBytes,
                storedBytes = payloadBytes.size.toLong(),
                uncompressedBytes = payloadBytes.size.toLong()
            )
        } finally {
            writeRaf.close()
        }
    }

    private fun alignUp(value: Long, alignment: Long): Long {
        val rem = value % alignment
        return if (rem == 0L) value else value + (alignment - rem)
    }

    private fun readUInt16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readUInt24LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)

    private fun readUInt32LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun writeUInt24LE(b: ByteArray, off: Int, value: Int) {
        b[off] = (value and 0xFF).toByte()
        b[off + 1] = ((value shr 8) and 0xFF).toByte()
        b[off + 2] = ((value shr 16) and 0xFF).toByte()
    }

    private fun writeUInt32LE(b: ByteArray, off: Int, value: Int) {
        b[off] = (value and 0xFF).toByte()
        b[off + 1] = ((value shr 8) and 0xFF).toByte()
        b[off + 2] = ((value shr 16) and 0xFF).toByte()
        b[off + 3] = ((value shr 24) and 0xFF).toByte()
    }

    override fun close() {
        raf.close()
    }

    data class ReplaceResult(
        val inPlace: Boolean,
        val newOffsetBytes: Long,
        val storedBytes: Long,
        val uncompressedBytes: Long
    )
}
