package com.modtools.rpfeditor.rpf

enum class RpfEncryption(val tag: Int, val label: String) {
    NONE(0x00000000, "NONE"),
    OPEN(0x4E45504F, "OPEN"),
    AES(0x0FFFFFF9, "AES"),
    NG(0x0FEFFFFF, "NG"),
    UNKNOWN(-1, "UNKNOWN");

    companion object {
        fun fromTag(tag: Int): RpfEncryption =
            entries.firstOrNull { it.tag == tag } ?: UNKNOWN
    }
}

data class RpfHeader(
    val version: Int,
    val entriesCount: Int,
    val namesLength: Int,
    val encryptionTag: Int,
    val encryption: RpfEncryption,
    val isStandardRpf7: Boolean
)

sealed class RpfEntry {
    abstract val index: Int
    abstract val name: String
    abstract val nameOffset: Int

    data class Directory(
        override val index: Int,
        override val name: String,
        override val nameOffset: Int,
        val entriesIndex: Int,
        val entriesCount: Int
    ) : RpfEntry()

    data class BinaryFile(
        override val index: Int,
        override val name: String,
        override val nameOffset: Int,
        val compressedSize: Int,
        val offsetBlocks: Int,
        val uncompressedSize: Long,
        val encryptionType: Int
    ) : RpfEntry() {
        val byteOffset: Long get() = offsetBlocks.toLong() * 512L
        val isCompressed: Boolean get() = compressedSize != 0
        val storedSize: Long get() = if (isCompressed) compressedSize.toLong() else uncompressedSize
    }

    data class ResourceFile(
        override val index: Int,
        override val name: String,
        override val nameOffset: Int,
        val fileSize: Int,
        val offsetBlocks: Int,
        val systemFlags: Int,
        val graphicsFlags: Int
    ) : RpfEntry() {
        val byteOffset: Long get() = (offsetBlocks and 0x7FFFFF).toLong() * 512L
        val isExtendedSize: Boolean get() = fileSize == 0xFFFFFF
    }
}
