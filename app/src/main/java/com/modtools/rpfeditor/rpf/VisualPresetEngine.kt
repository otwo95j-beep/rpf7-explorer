package com.modtools.rpfeditor.rpf

import android.content.Context
import java.io.File
import java.util.Locale

enum class VisualPreset(val title: String, val subtitle: String) {
    NATURAL_CRISP(
        "Natural Crisp",
        "Lampu & corona lebih bersih, bloom halus, aman FPS"
    ),
    CINEMATIC_NIGHT(
        "Cinematic Night",
        "Lampu mobil, taillight & corona malam jauh lebih hidup"
    ),
    VIVID_DAYLIGHT(
        "Vivid Daylight",
        "Pencahayaan siang segar & glow kendaraan lebih tegas"
    ),
    WET_REFLECTIONS(
        "Wet Reflections Boost",
        "Dorong intensitas pantulan lampu & specular jalan"
    )
}

data class PresetApplyResult(
    val presetName: String,
    val modifiedKeys: Int,
    val sampleChanges: List<String>,
    val backupCreated: Boolean
)

object VisualPresetEngine {

    private const val BACKUP_FILE = "visualsettings_original_backup.dat"

    fun hasBackup(context: Context): Boolean {
        val f = File(context.filesDir, BACKUP_FILE)
        return f.exists() && f.length() > 0
    }

    fun applyPreset(
        context: Context,
        archive: Rpf7Archive,
        preset: VisualPreset
    ): PresetApplyResult {
        if (!archive.canWrite()) {
            throw IllegalStateException("Preset grafik hanya mendukung arsip OPEN / NONE.")
        }
        val vsEntry = archive.findBinaryByName("visualsettings.dat")
            ?: throw IllegalStateException("visualsettings.dat tidak ditemukan di arsip ini. Pastikan update.rpf sudah terbuka.")

        val currentBytes = archive.readEntryBytes(vsEntry)
        val backupFile = File(context.filesDir, BACKUP_FILE)
        var backupCreated = false
        if (!backupFile.exists() || backupFile.length() == 0L) {
            backupFile.writeBytes(currentBytes)
            backupCreated = true
        }

        // Always start from original backup so presets never stack exponentially
        val baseText = String(backupFile.readBytes(), Charsets.UTF_8)
        val rules = multipliersFor(preset)

        val lineRegex = Regex("""^([A-Za-z0-9_.\-]+)(\s+)(-?\d+(?:\.\d+)?)(.*)$""")
        var modifiedCount = 0
        val samples = mutableListOf<String>()

        val newLines = baseText.split("\n").map { rawLine ->
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                line
            } else {
                val m = lineRegex.matchEntire(line)
                if (m != null) {
                    val key = m.groupValues[1]
                    val sep = m.groupValues[2]
                    val oldValStr = m.groupValues[3]
                    val tail = m.groupValues[4]
                    val oldVal = oldValStr.toDoubleOrNull()
                    val factor = matchFactor(key, rules)
                    if (oldVal != null && factor != null && oldVal > 0.0) {
                        val newVal = (oldVal * factor).coerceIn(0.0, 2500.0)
                        val newValStr = formatValue(newVal, oldValStr)
                        modifiedCount++
                        if (samples.size < 8) {
                            samples.add("$key: $oldValStr → $newValStr")
                        }
                        "$key$sep$newValStr$tail"
                    } else {
                        line
                    }
                } else {
                    line
                }
            }
        }

        val updatedBytes = newLines.joinToString("\n").toByteArray(Charsets.UTF_8)
        archive.replaceBinaryBytes(vsEntry, updatedBytes, compress = true)

        return PresetApplyResult(
            presetName = preset.title,
            modifiedKeys = modifiedCount,
            sampleChanges = samples,
            backupCreated = backupCreated
        )
    }

    fun restoreOriginal(context: Context, archive: Rpf7Archive): Boolean {
        if (!archive.canWrite()) {
            throw IllegalStateException("Restore hanya mendukung arsip OPEN / NONE.")
        }
        val backupFile = File(context.filesDir, BACKUP_FILE)
        if (!backupFile.exists() || backupFile.length() == 0L) {
            return false
        }
        val vsEntry = archive.findBinaryByName("visualsettings.dat")
            ?: throw IllegalStateException("visualsettings.dat tidak ditemukan di arsip ini.")
        archive.replaceBinaryBytes(vsEntry, backupFile.readBytes(), compress = true)
        return true
    }

    private fun multipliersFor(preset: VisualPreset): List<Pair<Regex, Double>> = when (preset) {
        VisualPreset.NATURAL_CRISP -> listOf(
            Regex("""^car\.headlight\.(day|night)\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.25,
            Regex("""^car\.taillight\.(day|night)\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.35,
            Regex("""^misc\.coronas\.intensityscaleglobal$""", RegexOption.IGNORE_CASE) to 1.15,
            Regex("""^misc\.coronas\.sizescaleglobal$""", RegexOption.IGNORE_CASE) to 0.90,
            Regex("""^emissive\.scale$""", RegexOption.IGNORE_CASE) to 1.15,
            Regex("""^bloom.*$""", RegexOption.IGNORE_CASE) to 0.85,
            Regex("""^car\.sirens\.intensity$""", RegexOption.IGNORE_CASE) to 1.25
        )
        VisualPreset.CINEMATIC_NIGHT -> listOf(
            Regex("""^car\.headlight\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.85,
            Regex("""^car\.taillight\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 2.10,
            Regex("""^car\.defaultlight\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.65,
            Regex("""^car\.indicator\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.75,
            Regex("""^car\.brakelight\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 2.00,
            Regex("""^car\.reversinglight\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.75,
            Regex("""^car\.sirens\.intensity$""", RegexOption.IGNORE_CASE) to 1.80,
            Regex("""^misc\.coronas\.intensityscaleglobal$""", RegexOption.IGNORE_CASE) to 1.45,
            Regex("""^misc\.coronas\.sizescaleglobal$""", RegexOption.IGNORE_CASE) to 1.05,
            Regex("""^emissive\.scale$""", RegexOption.IGNORE_CASE) to 1.35
        )
        VisualPreset.VIVID_DAYLIGHT -> listOf(
            Regex("""^car\.headlight\.day\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.60,
            Regex("""^car\.taillight\.day\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.80,
            Regex("""^car\.brakelight\.day\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.85,
            Regex("""^car\.defaultlight\.day\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.45,
            Regex("""^sky\.sun\.intensity$""", RegexOption.IGNORE_CASE) to 1.20,
            Regex("""^emissive\.scale$""", RegexOption.IGNORE_CASE) to 1.25,
            Regex("""^bloom.*$""", RegexOption.IGNORE_CASE) to 0.90
        )
        VisualPreset.WET_REFLECTIONS -> listOf(
            Regex(""".*reflection.*""", RegexOption.IGNORE_CASE) to 1.45,
            Regex(""".*specular.*""", RegexOption.IGNORE_CASE) to 1.35,
            Regex(""".*wetness.*""", RegexOption.IGNORE_CASE) to 1.30,
            Regex("""^car\.(headlight|taillight|brakelight)\.night\.emissive\.on$""", RegexOption.IGNORE_CASE) to 1.65,
            Regex("""^misc\.coronas\.intensityscaleglobal$""", RegexOption.IGNORE_CASE) to 1.35
        )
    }

    private fun matchFactor(key: String, rules: List<Pair<Regex, Double>>): Double? {
        for ((regex, factor) in rules) {
            if (regex.matches(key)) return factor
        }
        return null
    }

    private fun formatValue(value: Double, original: String): String {
        val decimals = if (original.contains('.')) original.substringAfter('.').length.coerceIn(1, 4) else 2
        return String.format(Locale.US, "%.${decimals}f", value)
    }
}
