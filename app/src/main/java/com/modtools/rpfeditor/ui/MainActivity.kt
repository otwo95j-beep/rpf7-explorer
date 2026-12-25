package com.modtools.rpfeditor.ui

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.modtools.rpfeditor.R
import com.modtools.rpfeditor.databinding.ActivityMainBinding
import com.modtools.rpfeditor.rpf.ModPackageInstaller
import com.modtools.rpfeditor.rpf.PatchdayHit
import com.modtools.rpfeditor.rpf.PatchdayScanResult
import com.modtools.rpfeditor.rpf.PatchdayVehicleScanner
import com.modtools.rpfeditor.rpf.Rpf7Archive
import com.modtools.rpfeditor.rpf.RpfEncryption
import com.modtools.rpfeditor.rpf.RpfEntry
import com.modtools.rpfeditor.rpf.RpfKeyManager
import com.modtools.rpfeditor.rpf.VisualPreset
import com.modtools.rpfeditor.rpf.VehicleReplaceReport
import com.modtools.rpfeditor.rpf.VehicleReplacer
import com.modtools.rpfeditor.rpf.VisualPresetEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private data class ArchiveFrame(
        val archive: Rpf7Archive,
        val displayName: String,
        val isDirectFile: Boolean,
        val dirStack: ArrayDeque<RpfEntry.Directory>,
        val parentEntry: RpfEntry.BinaryFile? = null,
        var isDirty: Boolean = false
    )

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: RpfEntryAdapter

    private val archiveFrames = ArrayDeque<ArchiveFrame>()
    private var currentItems: List<RpfEntry> = emptyList()

    private var pendingExtractEntry: RpfEntry? = null
    private var pendingReplaceBinary: RpfEntry.BinaryFile? = null
    private var pendingReplaceResource: RpfEntry.ResourceFile? = null
    private var pendingReplaceCompress: Boolean = false
    private var pendingSkinFolderHint: String? = null

    private val currentFrame: ArchiveFrame? get() = archiveFrames.lastOrNull()
    private val archive: Rpf7Archive? get() = currentFrame?.archive

    private val openRpfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) openArchiveFromUri(uri)
    }

    private val importKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importAesKeyFromUri(uri)
    }

    private val scanPatchdayZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runPatchdayScanFromZip(uri)
        }
    }

    private val replaceVehicleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runVehicleReplace(uri)
        }
    }

    private val replaceSkinLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val hint = pendingSkinFolderHint
        pendingSkinFolderHint = null
        if (uri != null) {
            runSkinReplace(uri, hint)
        }
    }

    private val installModLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) performInstallModZip(uri)
    }

    private val saveExtractLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val entry = pendingExtractEntry ?: return@registerForActivityResult
        pendingExtractEntry = null
        if (uri != null) performExtract(entry, uri)
    }

    private val pickReplaceBinaryLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val entry = pendingReplaceBinary ?: return@registerForActivityResult
        val compress = pendingReplaceCompress
        pendingReplaceBinary = null
        if (uri != null) performReplaceBinary(entry, uri, compress)
    }

    private val pickReplaceResourceLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val entry = pendingReplaceResource ?: return@registerForActivityResult
        pendingReplaceResource = null
        if (uri != null) performReplaceResource(entry, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = RpfEntryAdapter { entry -> onEntryClicked(entry) }
        binding.rvEntries.layoutManager = LinearLayoutManager(this)
        binding.rvEntries.adapter = adapter

        binding.btnOpenEmpty.setOnClickListener { openRpfLauncher.launch(arrayOf("*/*")) }
        binding.fabOpenRpf.setOnClickListener { openRpfLauncher.launch(arrayOf("*/*")) }
        binding.btnImportKey.setOnClickListener { importKeyLauncher.launch(arrayOf("*/*")) }
        binding.btnBackDir.setOnClickListener { navigateUp() }
        binding.btnGrantStorage.setOnClickListener { requestAllFilesAccess() }
        binding.btnScanPatchday.setOnClickListener { showPatchdayScanDialog() }
        binding.btnInstallMod.setOnClickListener { installModLauncher.launch(arrayOf("*/*")) }
        binding.btnDlcList.setOnClickListener { showDlcManagerDialog() }
        binding.btnSaveNested.setOnClickListener { saveNestedToParent() }
        binding.btnConvertX64.setOnClickListener { confirmConvertX64() }
        binding.btnFixToc.setOnClickListener { performFixToc() }
        binding.btnVisualPreset.setOnClickListener { showVisualPresetDialog() }
        binding.btnReplaceVehicle.setOnClickListener { replaceVehicleLauncher.launch(arrayOf("*/*")) }
        binding.btnReplaceSkin.setOnClickListener { showSkinFolderChooserAndPickZip() }
        binding.btnReplaceManualTip.setOnClickListener {
            showInfoDialog(
                "Replace File Manual",
                "Tap langsung file (.ytd / .yft / .xml / .dat / .rpf) di daftar bawah untuk Replace atau Ekstrak satu per satu."
            )
        }
        binding.btnHomeReplaceSkin.setOnClickListener { openAndroidVForSkin() }
        binding.btnHomeInstallOiv.setOnClickListener { openUpdateRpfForOiv() }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applySearchFilter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentFrame != null) {
                    navigateUp()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        updateStorageButton()
    }

    override fun onResume() {
        super.onResume()
        updateStorageButton()
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    private fun updateStorageButton() {
        if (!hasAllFilesAccess()) {
            binding.btnGrantStorage.visibility = View.VISIBLE
            binding.layoutDetectedSection.visibility = View.GONE
            binding.tvEmptyTitle.text = getString(R.string.empty_state_title)
            binding.tvEmptyDesc.text = "Izinkan Akses Semua File agar RPF7 Explorer otomatis mendeteksi update.rpf, androide.rpf, dan semua DLC."
        } else {
            binding.btnGrantStorage.visibility = View.GONE
            if (currentFrame == null) {
                scanAndRenderDetectedArchives()
            }
        }
    }

    private data class DetectedRpf(val file: File, val tag: String, val subPath: String, val priority: Int)

    private fun scanAndRenderDetectedArchives() {
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val results = mutableListOf<DetectedRpf>()
                val gameDir = getPreferredGameDir()
                if (!gameDir.exists() || !gameDir.isDirectory) return@withContext results

                fun addIfFile(f: File, tag: String, prio: Int) {
                    if (f.exists() && f.isFile && f.length() > 16L) {
                        val rel = f.absolutePath.removePrefix(gameDir.absolutePath).trimStart('/')
                        if (results.none { it.file.absolutePath == f.absolutePath }) {
                            results.add(DetectedRpf(f, tag, rel, prio))
                        }
                    }
                }

                // Prioritas utama (live game, bukan backup)
                addIfFile(File(gameDir, "mods/update/update.rpf"), "MODS • Update / Grafik", 0)
                addIfFile(File(gameDir, "update/update.rpf"), "Update / Grafik", 1)
                addIfFile(File(gameDir, "androide.rpf"), "Base Mobil (vehicles.rpf)", 2)

                // DLC packs yang sering dipakai
                val dlcDirs = listOf(
                    File(gameDir, "update/android/dlcpacks"),
                    File(gameDir, "update/x64/dlcpacks"),
                    File(gameDir, "mods/update/android/dlcpacks"),
                    File(gameDir, "mods/update/x64/dlcpacks")
                )
                for (d in dlcDirs) {
                    if (!d.exists() || !d.isDirectory) continue
                    d.listFiles()?.forEach { sub ->
                        if (sub.isDirectory) {
                            val dlcRpf = File(sub, "dlc.rpf")
                            val prio = when (sub.name.lowercase()) {
                                "mpluxe2" -> 3
                                "mpchristmas2" -> 4
                                else -> 10
                            }
                            val label = when (sub.name.lowercase()) {
                                "mpluxe2" -> "DLC • T20 (mpluxe2)"
                                "mpchristmas2" -> "DLC • Jester2 (mpchristmas2)"
                                else -> "DLC • ${sub.name}"
                            }
                            addIfFile(dlcRpf, label, prio)
                        }
                    }
                }

                // Arsip android*.rpf lainnya
                gameDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.lowercase().endsWith(".rpf") && f.name.lowercase().startsWith("android")) {
                        val prio = if (f.name.equals("androide.rpf", ignoreCase = true)) 2 else 20
                        addIfFile(f, "Game Archive", prio)
                    }
                }

                results.sortedWith(compareBy({ it.priority }, { it.tag.lowercase() }))
            }

            if (found.isEmpty()) {
                binding.layoutDetectedSection.visibility = View.GONE
                binding.tvEmptyTitle.text = getString(R.string.empty_state_title)
                binding.tvEmptyDesc.text = getString(R.string.empty_state_desc)
                return@launch
            }

            binding.tvEmptyTitle.text = "Siap Modding"
            binding.tvEmptyDesc.text = "Pilih arsip GTA V yang terdeteksi otomatis di bawah:"
            binding.layoutDetectedSection.visibility = View.VISIBLE
            binding.tvDetectedHeader.text = "Arsip Game Terdeteksi (${found.size}) — 1-Tap Buka"
            val container = binding.containerDetectedRpfs
            container.removeAllViews()

            val density = resources.displayMetrics.density
            val dp = { v: Int -> (v * density).toInt() }

            // Tampilkan maksimal 16 kartu teratas agar tetap ringan
            found.take(16).forEach { item ->
                val isPrimary = item.priority <= 4
                val card = MaterialCardView(this@MainActivity).apply {
                    radius = 12f * density
                    cardElevation = 0f
                    strokeWidth = dp(1)
                    setCardBackgroundColor(Color.parseColor(if (isPrimary) "#14211D" else "#151B24"))
                    strokeColor = Color.parseColor(if (isPrimary) "#2E7D4E" else "#2A3442")
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener { openArchiveFromFile(item.file) }
                }

                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }

                val col = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val tvName = TextView(this@MainActivity).apply {
                    text = item.tag
                    setTextColor(Color.parseColor(if (isPrimary) "#5CE07B" else "#E6EDF3"))
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    isSingleLine = true
                }
                val tvPath = TextView(this@MainActivity).apply {
                    text = item.subPath
                    setTextColor(Color.parseColor("#8B949E"))
                    textSize = 10.5f
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.START
                }
                col.addView(tvName)
                col.addView(tvPath)

                val tvSize = TextView(this@MainActivity).apply {
                    text = RpfEntryAdapter.formatBytes(item.file.length())
                    setTextColor(Color.parseColor("#C9D1D9"))
                    textSize = 11f
                    setPadding(dp(8), 0, 0, 0)
                }

                row.addView(col)
                row.addView(tvSize)
                card.addView(row)
                container.addView(card)
            }
        }
    }

    private fun openArchiveFromFile(resolvedFile: File, onOpened: (() -> Unit)? = null) {
        setLoading(true, "Membuka ${resolvedFile.name}...")
        lifecycleScope.launch {
            try {
                val isDirectFile = resolvedFile.absolutePath.startsWith(
                    Environment.getExternalStorageDirectory().absolutePath
                )
                val key = RpfKeyManager.loadAesKey(this@MainActivity)
                val newArchive = withContext(Dispatchers.IO) { Rpf7Archive(resolvedFile, key) }

                closeAllFrames()
                val stack = ArrayDeque<RpfEntry.Directory>()
                newArchive.getRootDirectory()?.let { stack.addLast(it) }
                archiveFrames.addLast(
                    ArchiveFrame(
                        archive = newArchive,
                        displayName = resolvedFile.name,
                        isDirectFile = isDirectFile,
                        dirStack = stack
                    )
                )
                renderCurrentFrame()
                onOpened?.invoke()
            } catch (e: Exception) {
                showInfoDialog("Gagal membuka .RPF", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    private fun importAesKeyFromUri(uri: Uri) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { input ->
                    RpfKeyManager.saveAesKey(this@MainActivity, input.readBytes())
                } ?: false
            }
            val msg = if (ok) "AES Key (32 byte) berhasil disimpan." else "Key tidak valid! File harus tepat 32 byte."
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun openArchiveFromUri(uri: Uri) {
        setLoading(true, "Membuka arsip RPF7...")
        lifecycleScope.launch {
            try {
                val resolvedFile = withContext(Dispatchers.IO) {
                    resolveDirectFile(uri) ?: copyUriToCache(uri)
                }
                val isDirectFile = resolvedFile.absolutePath.startsWith(
                    Environment.getExternalStorageDirectory().absolutePath
                )
                val key = RpfKeyManager.loadAesKey(this@MainActivity)
                val newArchive = withContext(Dispatchers.IO) { Rpf7Archive(resolvedFile, key) }

                closeAllFrames()
                val stack = ArrayDeque<RpfEntry.Directory>()
                newArchive.getRootDirectory()?.let { stack.addLast(it) }
                val displayName = queryDisplayName(uri) ?: resolvedFile.name
                archiveFrames.addLast(
                    ArchiveFrame(
                        archive = newArchive,
                        displayName = displayName,
                        isDirectFile = isDirectFile,
                        dirStack = stack
                    )
                )
                renderCurrentFrame()
            } catch (e: Exception) {
                showInfoDialog("Gagal membuka .RPF", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun openNestedRpf(entry: RpfEntry.BinaryFile) {
        val parent = archive ?: return
        setLoading(true, "Membuka nested ${entry.name}...")
        lifecycleScope.launch {
            try {
                val nestedFile = withContext(Dispatchers.IO) {
                    val outFile = File(cacheDir, "nested_${System.currentTimeMillis()}_${entry.name}")
                    FileOutputStream(outFile).use { fos ->
                        parent.extractEntry(entry, fos)
                    }
                    outFile
                }
                val key = RpfKeyManager.loadAesKey(this@MainActivity)
                val nestedArchive = withContext(Dispatchers.IO) { Rpf7Archive(nestedFile, key) }
                val stack = ArrayDeque<RpfEntry.Directory>()
                nestedArchive.getRootDirectory()?.let { stack.addLast(it) }
                archiveFrames.addLast(
                    ArchiveFrame(
                        archive = nestedArchive,
                        displayName = entry.name,
                        isDirectFile = false,
                        dirStack = stack,
                        parentEntry = entry,
                        isDirty = false
                    )
                )
                renderCurrentFrame()
            } catch (e: Exception) {
                showInfoDialog("Gagal membuka nested .RPF", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun saveNestedToParent() {
        if (archiveFrames.size < 2) return
        val child = archiveFrames.last()
        val parent = archiveFrames[archiveFrames.size - 2]
        val parentEntry = child.parentEntry ?: return

        setLoading(true, "Menyimpan ${child.displayName} ke ${parent.displayName}...")
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    parent.archive.replaceBinaryFromFileStreaming(parentEntry, child.archive.file)
                }
                child.isDirty = false
                if (archiveFrames.size > 2) {
                    parent.isDirty = true
                }
                renderCurrentFrame()
                val where = if (res.inPlace) "In-place" else "Append di akhir arsip"
                showInfoDialog(
                    "Nested Tersimpan",
                    "${child.displayName} berhasil disimpan kembali ke ${parent.displayName}.\nMetode: $where\nUkuran: ${RpfEntryAdapter.formatBytes(res.uncompressedBytes)}"
                )
            } catch (e: Exception) {
                showInfoDialog("Gagal menyimpan ke induk", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun renderCurrentFrame() {
        val frame = currentFrame ?: return
        val arch = frame.archive
        val isNested = archiveFrames.size > 1

        binding.tvTitle.text = if (isNested) "${frame.displayName} (Nested)" else frame.displayName
        binding.tvEncryptionBadge.visibility = View.VISIBLE
        binding.tvEncryptionBadge.text = arch.header.encryption.label

        val badgeColor = when (arch.header.encryption) {
            RpfEncryption.OPEN, RpfEncryption.NONE -> getColor(R.color.accent_green)
            RpfEncryption.AES -> getColor(R.color.accent_amber)
            else -> getColor(R.color.accent_red)
        }
        binding.tvEncryptionBadge.setTextColor(badgeColor)

        val modeLabel = when {
            isNested -> if (frame.isDirty) "Nested (Belum Disimpan)" else "Nested"
            frame.isDirectFile -> "Direct R/W"
            else -> "Cache Copy"
        }
        binding.tvArchiveStats.visibility = View.VISIBLE
        binding.tvArchiveStats.text =
            "${arch.header.entriesCount} entri • ${RpfEntryAdapter.formatBytes(arch.file.length())} • $modeLabel"

        if (!arch.canReadToc) {
            binding.layoutEmpty.visibility = View.GONE
            binding.rvEntries.visibility = View.GONE
            binding.tilSearch.visibility = View.GONE
            binding.scrollActions.visibility = View.GONE
            binding.fabOpenRpf.visibility = View.VISIBLE
            binding.tvBanner.visibility = View.VISIBLE
            binding.tvBanner.text = arch.statusMessage ?: "TOC tidak dapat dibaca."
            binding.tvSubtitle.text = "Enkripsi: ${arch.header.encryption.label}"
            binding.btnBackDir.visibility = View.VISIBLE
            return
        }

        binding.layoutEmpty.visibility = View.GONE
        binding.rvEntries.visibility = View.VISIBLE
        binding.tilSearch.visibility = View.VISIBLE
        binding.scrollActions.visibility = if (arch.canWrite()) View.VISIBLE else View.GONE
        binding.fabOpenRpf.visibility = View.VISIBLE

        val hasDlc = arch.findBinaryByName("dlclist.xml") != null
        val hasVisual = arch.findBinaryByName("visualsettings.dat") != null
        binding.btnDlcList.visibility = if (hasDlc) View.VISIBLE else View.GONE
        binding.btnVisualPreset.visibility = if (hasVisual) View.VISIBLE else View.GONE
        binding.rowToolsSecondary.visibility = if (hasDlc || hasVisual) View.VISIBLE else View.GONE
        binding.btnReplaceVehicle.visibility = View.VISIBLE
        binding.btnReplaceSkin.visibility = View.VISIBLE
        binding.btnReplaceManualTip.visibility = View.VISIBLE
        binding.btnConvertX64.visibility = if (arch.findDirectoriesByName("x64").isNotEmpty()) View.VISIBLE else View.GONE
        binding.btnFixToc.visibility = if (arch.hasUnsortedDirectories()) View.VISIBLE else View.GONE
        binding.btnSaveNested.visibility = if (isNested && frame.isDirty) View.VISIBLE else View.GONE

        binding.tvBanner.visibility = when {
            isNested && frame.isDirty -> {
                binding.tvBanner.text = "Ada perubahan di nested .RPF. Ketuk 'Simpan ke Induk' sebelum kembali."
                View.VISIBLE
            }
            !isNested && !frame.isDirectFile -> {
                binding.tvBanner.text = "Mode salinan cache: izinkan 'Akses Penyimpanan' agar edit langsung mengubah file asli."
                View.VISIBLE
            }
            arch.header.encryption == RpfEncryption.AES -> {
                binding.tvBanner.text = "Mode baca AES dengan key pribadi. Edit langsung hanya untuk arsip OPEN/NONE."
                View.VISIBLE
            }
            else -> View.GONE
        }

        val currentDir = frame.dirStack.lastOrNull() ?: return
        currentItems = arch.getChildren(currentDir)
        adapter.submitList(currentItems)
        binding.etSearch.setText("")
        binding.btnBackDir.visibility = View.VISIBLE
        val path = frame.dirStack.joinToString(" / ") { if (it.index == 0) "root" else it.name }
        binding.tvSubtitle.text = path
    }

    private fun applySearchFilter(query: String) {
        val arch = archive ?: return
        if (!arch.canReadToc) return
        if (query.isBlank()) {
            adapter.submitList(currentItems)
        } else {
            adapter.submitList(arch.searchAll(query))
        }
    }

    private fun navigateUp() {
        val frame = currentFrame ?: return
        if (frame.dirStack.size > 1) {
            frame.dirStack.removeLast()
            renderCurrentFrame()
        } else if (archiveFrames.size > 1) {
            if (frame.isDirty) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Perubahan belum disimpan")
                    .setMessage("Perubahan di ${frame.displayName} belum disimpan ke induk. Simpan sekarang?")
                    .setPositiveButton("Simpan") { _, _ -> saveNestedToParent() }
                    .setNegativeButton("Buang") { _, _ -> popNestedFrame() }
                    .setNeutralButton("Batal", null)
                    .show()
            } else {
                popNestedFrame()
            }
        } else {
            returnToHomeMenu()
        }
    }

    private fun returnToHomeMenu() {
        while (archiveFrames.isNotEmpty()) {
            val popped = archiveFrames.removeLast()
            val isCacheTemp = !popped.isDirectFile &&
                popped.archive.file.absolutePath.startsWith(cacheDir.absolutePath)
            runCatching { popped.archive.close() }
            if (isCacheTemp) {
                runCatching { popped.archive.file.delete() }
            }
        }
        currentItems = emptyList()
        adapter.submitList(emptyList())
        binding.etSearch.setText("")
        binding.rvEntries.visibility = View.GONE
        binding.tilSearch.visibility = View.GONE
        binding.scrollActions.visibility = View.GONE
        binding.fabOpenRpf.visibility = View.GONE
        binding.tvEncryptionBadge.visibility = View.GONE
        binding.tvArchiveStats.visibility = View.GONE
        binding.tvBanner.visibility = View.GONE
        binding.btnBackDir.visibility = View.GONE
        binding.tvTitle.text = getString(R.string.app_name)
        binding.tvSubtitle.text = "RPF7 Archive Browser & Mod Installer v1.6.15"
        binding.layoutEmpty.visibility = View.VISIBLE
        updateStorageButton()
    }

    private fun popNestedFrame() {
        if (archiveFrames.size <= 1) return
        val popped = archiveFrames.removeLast()
        popped.archive.close()
        popped.archive.file.delete()
        renderCurrentFrame()
    }

    private fun onEntryClicked(entry: RpfEntry) {
        val frame = currentFrame ?: return
        when (entry) {
            is RpfEntry.Directory -> {
                frame.dirStack.addLast(entry)
                renderCurrentFrame()
            }
            is RpfEntry.BinaryFile -> showBinaryEntryDialog(entry)
            is RpfEntry.ResourceFile -> showResourceEntryDialog(entry)
        }
    }

    private fun showBinaryEntryDialog(entry: RpfEntry.BinaryFile) {
        val arch = archive ?: return
        val isNestedRpf = entry.name.lowercase().endsWith(".rpf")
        val canReplace = arch.canWrite()

        val optionsList = mutableListOf("Info Detail", "Ekstrak File")
        if (isNestedRpf) optionsList.add("Buka Nested .RPF")
        if (canReplace) {
            optionsList.add("Replace (Uncompressed / RAW)")
            optionsList.add("Replace (ZLIB Deflate)")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(optionsList.toTypedArray()) { _, which ->
                when (optionsList[which]) {
                    "Info Detail" -> showInfoDialog(
                        entry.name,
                        "Tipe: Binary File\nIndex TOC: ${entry.index}\nOffset Byte: 0x${entry.byteOffset.toString(16).uppercase()} (${entry.byteOffset})\nUkuran Terkompresi: ${entry.compressedSize} B\nUkuran Asli: ${entry.uncompressedSize} B\nEncryption Flag: ${entry.encryptionType}"
                    )
                    "Ekstrak File" -> {
                        pendingExtractEntry = entry
                        saveExtractLauncher.launch(entry.name)
                    }
                    "Buka Nested .RPF" -> openNestedRpf(entry)
                    "Replace (Uncompressed / RAW)" -> {
                        pendingReplaceBinary = entry
                        pendingReplaceCompress = false
                        pickReplaceBinaryLauncher.launch(arrayOf("*/*"))
                    }
                    "Replace (ZLIB Deflate)" -> {
                        pendingReplaceBinary = entry
                        pendingReplaceCompress = true
                        pickReplaceBinaryLauncher.launch(arrayOf("*/*"))
                    }
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showResourceEntryDialog(entry: RpfEntry.ResourceFile) {
        val arch = archive ?: return
        val optionsList = mutableListOf("Info Detail", "Ekstrak Raw Resource")
        if (arch.canWrite()) optionsList.add("Replace Resource (RSC7)")

        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(optionsList.toTypedArray()) { _, which ->
                when (optionsList[which]) {
                    "Info Detail" -> showInfoDialog(
                        entry.name,
                        "Tipe: RSC7 Resource\nIndex TOC: ${entry.index}\nOffset Byte: 0x${entry.byteOffset.toString(16).uppercase()}\nUkuran Slot: ${if (entry.isExtendedSize) ">16 MB (extended)" else "${entry.fileSize} B"}\nSystem Flags: 0x${entry.systemFlags.toUInt().toString(16).uppercase()}\nGraphics Flags: 0x${entry.graphicsFlags.toUInt().toString(16).uppercase()}"
                    )
                    "Ekstrak Raw Resource" -> {
                        pendingExtractEntry = entry
                        saveExtractLauncher.launch(entry.name)
                    }
                    "Replace Resource (RSC7)" -> {
                        pendingReplaceResource = entry
                        pickReplaceResourceLauncher.launch(arrayOf("*/*"))
                    }
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun performExtract(entry: RpfEntry, destUri: Uri) {
        val arch = archive ?: return
        setLoading(true, "Mengekstrak ${entry.name}...")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(destUri)?.use { out ->
                        arch.extractEntry(entry, out)
                    } ?: throw IllegalStateException("Tidak dapat membuka tujuan penyimpanan.")
                }
                Toast.makeText(this@MainActivity, "Berhasil ekstrak: ${entry.name}", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                showInfoDialog("Gagal ekstrak", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun performReplaceBinary(entry: RpfEntry.BinaryFile, srcUri: Uri, compress: Boolean) {
        val frame = currentFrame ?: return
        setLoading(true, "Mengganti ${entry.name}...")
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(srcUri)?.use { input ->
                        frame.archive.replaceBinaryFile(entry, input, compress)
                    } ?: throw IllegalStateException("Tidak dapat membaca file pengganti.")
                }
                if (archiveFrames.size > 1) frame.isDirty = true
                renderCurrentFrame()
                val where = if (res.inPlace) "In-place (slot lama)" else "Append di akhir arsip"
                showInfoDialog(
                    "Replace Berhasil",
                    "File: ${entry.name}\nMetode: $where\nOffset baru: 0x${res.newOffsetBytes.toString(16).uppercase()}\nUkuran baru: ${RpfEntryAdapter.formatBytes(res.uncompressedBytes)}\nTersimpan di arsip: ${RpfEntryAdapter.formatBytes(res.storedBytes)}"
                )
            } catch (e: Exception) {
                showInfoDialog("Gagal replace", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun performReplaceResource(entry: RpfEntry.ResourceFile, srcUri: Uri) {
        val frame = currentFrame ?: return
        setLoading(true, "Mengganti resource ${entry.name}...")
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(srcUri)?.use { input ->
                        frame.archive.replaceResourceFile(entry, input)
                    } ?: throw IllegalStateException("Tidak dapat membaca file resource pengganti.")
                }
                if (archiveFrames.size > 1) frame.isDirty = true
                renderCurrentFrame()
                val where = if (res.inPlace) "In-place (slot lama)" else "Append di akhir arsip"
                showInfoDialog(
                    "Replace RSC7 Berhasil",
                    "Resource: ${entry.name}\nMetode: $where\nOffset baru: 0x${res.newOffsetBytes.toString(16).uppercase()}\nUkuran baru: ${RpfEntryAdapter.formatBytes(res.storedBytes)}"
                )
            } catch (e: Exception) {
                showInfoDialog("Gagal replace RSC7", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun performInstallModZip(zipUri: Uri) {
        val frame = currentFrame ?: return
        val name = queryDisplayName(zipUri) ?: "paket mod"
        setLoading(true, "Memasang $name...")
        lifecycleScope.launch {
            try {
                val gtaBaseDir = if (frame.isDirectFile) frame.archive.file.parentFile else null
                val report = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(zipUri)?.use { input ->
                        ModPackageInstaller.installFromZip(frame.archive, input, gtaBaseDir)
                    } ?: throw IllegalStateException("Tidak dapat membuka file .zip/.oiv.")
                }
                if (archiveFrames.size > 1 && (report.replacedFiles.isNotEmpty() || report.registeredDlcPacks.isNotEmpty())) {
                    frame.isDirty = true
                }
                renderCurrentFrame()

                val msg = buildString {
                    if (report.replacedFiles.isNotEmpty()) {
                        appendLine("Diganti (${report.replacedFiles.size}):")
                        report.replacedFiles.forEach { appendLine("• $it") }
                    }
                    if (report.registeredDlcPacks.isNotEmpty()) {
                        appendLine("\nTerdaftar di dlclist.xml:")
                        report.registeredDlcPacks.forEach { appendLine("• dlcpacks:/$it/") }
                    }
                    if (report.copiedDlcFiles.isNotEmpty()) {
                        appendLine("\nDisalin ke folder game:")
                        report.copiedDlcFiles.forEach { appendLine("• $it") }
                    }
                    if (report.skippedFiles.isNotEmpty()) {
                        appendLine("\nTidak cocok di arsip ini (${report.skippedFiles.size}):")
                        report.skippedFiles.take(10).forEach { appendLine("• $it") }
                        if (report.skippedFiles.size > 10) appendLine("• ...dan ${report.skippedFiles.size - 10} lainnya")
                    }
                    if (report.notes.isNotEmpty()) {
                        appendLine("\nCatatan:")
                        report.notes.forEach { appendLine("• $it") }
                    }
                    if (isEmpty()) {
                        append("Tidak ada file di paket mod yang cocok dengan isi arsip ini.")
                    }
                }
                showInfoDialog("Hasil Install Mod", msg.trim())
            } catch (e: Exception) {
                showInfoDialog("Gagal Install .ZIP/.OIV", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun confirmConvertX64() {
        val frame = currentFrame ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Ubah x64 → android?")
            .setMessage("Mengganti nama folder 'x64' menjadi 'android' langsung di header/TOC tanpa menulis ulang seluruh isi arsip, plus memperbarui referensi 'x64/' di content.xml & setup2.xml bila ada.\n\nPastikan sudah backup file .rpf aslinya.")
            .setPositiveButton("Ubah Sekarang") { _, _ ->
                setLoading(true, "Mengubah x64 → android...")
                lifecycleScope.launch {
                    try {
                        val changes = withContext(Dispatchers.IO) {
                            ModPackageInstaller.convertX64ToAndroid(frame.archive)
                        }
                        if (archiveFrames.size > 1 && changes.isNotEmpty()) frame.isDirty = true
                        renderCurrentFrame()
                        val msg = if (changes.isEmpty()) {
                            "Tidak ada folder x64 atau referensi yang perlu diubah."
                        } else {
                            changes.joinToString("\n") { "• $it" }
                        }
                        showInfoDialog("Konversi x64 → android Selesai", msg)
                    } catch (e: Exception) {
                        showInfoDialog("Gagal konversi", e.message ?: e.toString())
                    } finally {
                        setLoading(false)
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun performFixToc() {
        val frame = currentFrame ?: return
        setLoading(true, "Mengurutkan TOC & meratakan header...")
        lifecycleScope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    frame.archive.fixTocOrderAndAlignment()
                }
                if (archiveFrames.size > 1 && count > 0) frame.isDirty = true
                renderCurrentFrame()
                showInfoDialog(
                    "TOC Diperbaiki",
                    "Urutan abjad diperbaiki pada $count direktori dan namesLength diratakan ke kelipatan 16 byte.\nSekarang game GTA V bisa menemukan folder 'android/' lewat binary search!"
                )
            } catch (e: Exception) {
                showInfoDialog("Gagal memperbaiki TOC", e.message ?: e.toString())
            } finally {
                setLoading(false)
            }
        }
    }

    private fun getPreferredGameDir(): File {
        val prefs = getSharedPreferences("rpf_editor_prefs", MODE_PRIVATE)
        val saved = prefs.getString("custom_game_dir", null)?.trim()
        if (!saved.isNullOrEmpty()) {
            return File(saved)
        }
        val rootExt = Environment.getExternalStorageDirectory()
        val candidates = listOf(
            File(rootExt, "GTA V Reshade/com.thegwchr.fuzzy.rs/files/game"),
            File(rootExt, "GTA V PORT BECKUP/GTA V/com.thegwchr.fuzzy/files/game"),
            File(rootExt, "Android/data/com.thegwchr.fuzzy/files/game"),
            File(rootExt, "GTA V PORT BECKUP"),
            File(rootExt, "GTA V"),
            File(rootExt, "GTAV")
        )
        return candidates.firstOrNull { it.exists() && it.isDirectory }
            ?: File(rootExt, "Android/data/com.thegwchr.fuzzy/files/game")
    }

    private fun showSetGameDirDialog(onSaved: (() -> Unit)? = null) {
        val current = getPreferredGameDir().absolutePath
        val input = EditText(this).apply {
            setText(current)
            hint = "/storage/emulated/0/..."
            setSingleLine(true)
            setPadding(48, 32, 48, 32)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Atur Lokasi Folder Game GTA V")
            .setMessage(
                "Masukkan path folder game yang berisi folder update/ atau mods/ (contoh: /storage/emulated/0/Android/data/com.thegwchr.fuzzy/files/game atau /storage/emulated/0/GTA V PORT BECKUP):"
            )
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val p = input.text.toString().trim().trimEnd('/')
                if (p.isNotEmpty()) {
                    val f = File(p)
                    getSharedPreferences("rpf_editor_prefs", MODE_PRIVATE)
                        .edit()
                        .putString("custom_game_dir", p)
                        .apply()
                    if (f.exists() && f.isDirectory) {
                        Toast.makeText(this, "Folder game disimpan!", Toast.LENGTH_SHORT).show()
                        scanAndRenderDetectedArchives()
                        onSaved?.invoke()
                    } else {
                        showInfoDialog(
                            "Path Belum Terbaca",
                            "Folder disimpan, tetapi Android tidak bisa membacanya:\n$p\n\nCatatan: Di Android 13–15, akses langsung ke Android/data/ kadang diblokir sistem (pakai salinan di luar Android/data atau buka manual lewat tombol Buka .RPF)."
                        )
                    }
                }
            }
            .setNeutralButton("Reset Default") { _, _ ->
                getSharedPreferences("rpf_editor_prefs", MODE_PRIVATE)
                    .edit()
                    .remove("custom_game_dir")
                    .apply()
                Toast.makeText(this, "Path dikembalikan ke default.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showPatchdayScanDialog() {
        if (!hasAllFilesAccess()) {
            requestAllFilesAccess()
            return
        }
        val activeDir = getPreferredGameDir()
        val options = arrayOf(
            "Ketik Nama Mobil (contoh: zion / adder)",
            "Pilih dari File .ZIP Mod Mobil",
            "Ubah Folder Game (${activeDir.name})"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Cari Patchday Tertinggi")
            .setItems(options) { _, which ->
                if (which == 0) {
                    val input = EditText(this).apply {
                        hint = "contoh: adder"
                        setSingleLine(true)
                        setPadding(48, 32, 48, 32)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Cari Mobil di Patchday")
                        .setMessage("Masukkan nama model mobil (contoh: zion, adder, sultan):")
                        .setView(input)
                        .setPositiveButton("Scan Sekarang") { _, _ ->
                            val targets = PatchdayVehicleScanner.normalizeQueryToFileNames(input.text.toString())
                            if (targets.isEmpty()) {
                                Toast.makeText(this, "Nama mobil belum diisi.", Toast.LENGTH_SHORT).show()
                            } else {
                                runPatchdayScan(input.text.toString().trim(), targets)
                            }
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                } else if (which == 1) {
                    scanPatchdayZipLauncher.launch(arrayOf("*/*"))
                } else {
                    showSetGameDirDialog()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun runPatchdayScanFromZip(zipUri: Uri) {
        setLoading(true, "Membaca daftar file di .ZIP...")
        lifecycleScope.launch {
            try {
                val targets = withContext(Dispatchers.IO) {
                    PatchdayVehicleScanner.extractTargetNamesFromZip(this@MainActivity, zipUri)
                }
                if (targets.isEmpty()) {
                    setLoading(false)
                    showInfoDialog("Tidak Ditemukan", "Tidak ada file .yft / .ytd di dalam .ZIP tersebut.")
                    return@launch
                }
                val label = queryDisplayName(zipUri) ?: targets.first()
                runPatchdayScan(label, targets)
            } catch (e: Exception) {
                setLoading(false)
                showInfoDialog("Gagal membaca .ZIP", e.message ?: "Error tidak dikenal")
            }
        }
    }

    private fun runPatchdayScan(label: String, targets: List<String>) {
        val gameDir = getPreferredGameDir()
        if (!gameDir.exists() || !gameDir.isDirectory) {
            setLoading(false)
            MaterialAlertDialogBuilder(this)
                .setTitle("Folder Game Tidak Ditemukan")
                .setMessage(
                    "Tidak bisa membaca:\n${gameDir.absolutePath}\n\nDi Android 13–15, akses langsung ke Android/data/ kadang dibatasi atau nama folder game berbeda. Mau atur lokasi folder game manual?"
                )
                .setPositiveButton("Atur Path Manual") { _, _ ->
                    showSetGameDirDialog { runPatchdayScan(label, targets) }
                }
                .setNegativeButton("Tutup", null)
                .show()
            return
        }
        setLoading(true, "Memindai dlcpacks & androide.rpf untuk $label...")
        lifecycleScope.launch {
            try {
                val key = RpfKeyManager.loadAesKey(this@MainActivity)
                val result = withContext(Dispatchers.IO) {
                    PatchdayVehicleScanner.scan(this@MainActivity, gameDir, targets, key) { msg ->
                        runOnUiThread { binding.tvLoadingText.text = msg }
                    }
                }
                setLoading(false)
                showPatchdayResultsDialog(label, targets, result)
            } catch (e: Exception) {
                setLoading(false)
                showInfoDialog("Gagal Memindai", e.message ?: "Error tidak dikenal")
            }
        }
    }

    private fun showPatchdayResultsDialog(label: String, targets: List<String>, result: PatchdayScanResult) {
        val hits = result.hits
        if (hits.isEmpty()) {
            val detail = buildString {
                append("Tidak ditemukan '$label'.\n\n")
                append("File dicari:\n${targets.joinToString(", ")}\n\n")
                append("Folder game:\n${result.gameDirPath}\n\n")
                append("Arsip ditemukan: ${result.totalCandidates} • Terbaca: ${result.scannedArchives}")
                if (result.skippedLocked > 0) append(" • Terkunci/skip: ${result.skippedLocked}")
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Tidak Ketemu")
                .setMessage(detail)
                .setPositiveButton("Ubah Folder Game") { _, _ ->
                    showSetGameDirDialog { runPatchdayScan(label, targets) }
                }
                .setNegativeButton("Tutup", null)
                .show()
            return
        }
        val labels = hits.map { h ->
            val star = if (h.isHighestPriority) "★ PRIORITAS TERTINGGI — " else ""
            val nested = h.nestedRpfName?.let { " → $it" } ?: ""
            "$star${h.displayTitle}$nested\n${h.matchedFiles.joinToString(", ")}\n${h.relativePath}"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Hasil Scan: $label (${hits.size})")
            .setItems(labels) { _, which ->
                openArchiveFromFile(hits[which].archiveFile)
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun runVehicleReplace(zipUri: Uri) {
        val frame = currentFrame ?: return
        val arch = frame.archive
        if (!arch.canWrite()) {
            showInfoDialog("Tidak didukung", "Arsip target harus OPEN / NONE (Direct R/W).")
            return
        }
        setLoading(true, "Replace Mobil (.yft/.ytd)...")
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    VehicleReplacer.autoDetectAndReplaceFromZip(this@MainActivity, arch, zipUri, arch.file.name)
                }
                if (report.replaced.isNotEmpty() && archiveFrames.size > 1) {
                    frame.isDirty = true
                }
                renderCurrentFrame()
                showVehicleReplaceReport(report, archiveFrames.size > 1)
            } catch (e: Exception) {
                showInfoDialog("Gagal Replace Mobil", e.message ?: "Error tidak dikenal")
            } finally {
                setLoading(false)
            }
        }
    }

    private fun openUpdateRpfForOiv() {
        val gameDir = getPreferredGameDir()
        val candidates = listOf(
            File(gameDir, "mods/update/update.rpf"),
            File(gameDir, "update/update.rpf")
        )
        val found = candidates.firstOrNull { it.exists() && it.isFile && it.length() > 16L }
        if (found != null) {
            Toast.makeText(
                this,
                "Membuka ${found.name} — pilih file .OIV / .ZIP mod.",
                Toast.LENGTH_SHORT
            ).show()
            openArchiveFromFile(found) {
                if (archive?.canWrite() == true) {
                    installModLauncher.launch(arrayOf("*/*"))
                }
            }
        } else {
            showInfoDialog(
                "Install .OIV / .ZIP",
                "Pilih file update.rpf (utamakan di folder mods/update/update.rpf) atau atur lokasi folder game terlebih dahulu lewat Replace Mobil → Ubah Folder Game."
            )
            openRpfLauncher.launch(arrayOf("*/*"))
        }
    }

    private fun openAndroidVForSkin() {
        val gameDir = getPreferredGameDir()
        val candidates = listOf(
            File(gameDir, "mods/androidv.rpf"),
            File(gameDir, "androidv.rpf")
        )
        val found = candidates.firstOrNull { it.exists() && it.isFile && it.length() > 16L }
        if (found != null) {
            Toast.makeText(
                this,
                "Buka models/cdimages/streamedpeds_players.rpf lalu pencet Replace Skin.",
                Toast.LENGTH_LONG
            ).show()
            openArchiveFromFile(found)
        } else {
            showInfoDialog(
                "Replace Skin",
                "Pilih file androidv.rpf dari folder game, lalu buka models/cdimages/streamedpeds_players.rpf dan pencet Replace Skin."
            )
            openRpfLauncher.launch(arrayOf("*/*"))
        }
    }

    private fun showSkinFolderChooserAndPickZip() {
        val frame = currentFrame ?: return
        if (!frame.archive.canWrite()) {
            showInfoDialog("Tidak didukung", "Arsip target harus OPEN / NONE (Direct R/W).")
            return
        }
        val labels = arrayOf(
            "Auto (Baca Path Folder di .ZIP)",
            "Franklin  (player_one)",
            "Michael   (player_zero)",
            "Trevor    (player_two)",
            "NPC / Custom (Semua Folder)"
        )
        val hints = arrayOf<String?>(null, "player_one", "player_zero", "player_two", null)
        MaterialAlertDialogBuilder(this)
            .setTitle("Pilih Target Karakter Skin")
            .setItems(labels) { _, which ->
                pendingSkinFolderHint = hints[which]
                replaceSkinLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun runSkinReplace(zipUri: Uri, folderHint: String?) {
        val frame = currentFrame ?: return
        val arch = frame.archive
        if (!arch.canWrite()) {
            showInfoDialog("Tidak didukung", "Arsip target harus OPEN / NONE (Direct R/W).")
            return
        }
        val label = if (folderHint != null) "Replace Skin ($folderHint)..." else "Replace Skin (Path-Aware)..."
        setLoading(true, label)
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    VehicleReplacer.replaceSkinFromZip(
                        context = this@MainActivity,
                        archive = arch,
                        zipUri = zipUri,
                        archiveLabel = arch.file.name,
                        folderHint = folderHint
                    )
                }
                if (report.replaced.isNotEmpty() && archiveFrames.size > 1) {
                    frame.isDirty = true
                }
                renderCurrentFrame()
                showVehicleReplaceReport(report, archiveFrames.size > 1)
            } catch (e: Exception) {
                showInfoDialog("Gagal Replace Skin", e.message ?: "Error tidak dikenal")
            } finally {
                setLoading(false)
            }
        }
    }

    private fun showVehicleReplaceReport(report: VehicleReplaceReport, isNested: Boolean) {
        val sb = StringBuilder()
        if (report.targetArchives.isNotEmpty()) {
            sb.appendLine("Target terdeteksi: ${report.targetArchives.joinToString(", ")}")
            sb.appendLine()
        }
        if (report.replaced.isNotEmpty()) {
            sb.appendLine("Berhasil diganti (${report.replaced.size}):")
            report.replaced.forEach { sb.appendLine("• $it") }
            if (report.backedUpCount > 0) {
                sb.appendLine("\nAuto-backup asli: ${report.backedUpCount} file disimpan.")
            }
        } else {
            sb.appendLine("Tidak ada file yang diganti.")
        }
        if (report.skipped.isNotEmpty()) {
            sb.appendLine("\nDilewati (${report.skipped.size}):")
            report.skipped.forEach { sb.appendLine("• $it") }
        }
        if (report.unmatched.isNotEmpty()) {
            sb.appendLine("\nTidak ketemu di arsip ini (${report.unmatched.size}):")
            report.unmatched.take(10).forEach { sb.appendLine("• $it") }
            if (report.unmatched.size > 10) sb.appendLine("• ...dan ${report.unmatched.size - 10} lainnya")
        }
        if (report.notes.isNotEmpty()) {
            sb.appendLine("\nCatatan:")
            report.notes.forEach { sb.appendLine("• $it") }
        }
        if (isNested && report.replaced.isNotEmpty()) {
            sb.appendLine("\nPENTING: Tekan 'Simpan ke Induk' di atas agar perubahan tersimpan ke arsip utama!")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Hasil Replace Mobil & Skin")
            .setMessage(sb.toString().trim())
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showVisualPresetDialog() {
        val frame = currentFrame ?: return
        val presets = VisualPreset.entries
        val hasBackup = VisualPresetEngine.hasBackup(this)
        val labels = presets.map { "${it.title}\n${it.subtitle}" }.toMutableList()
        if (hasBackup) labels.add("↩ Restore visualsettings.dat Asli")

        MaterialAlertDialogBuilder(this)
            .setTitle("Preset Grafik Ala ENB (Mobile)")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < presets.size) {
                    val chosen = presets[which]
                    setLoading(true, "Menerapkan preset ${chosen.title}...")
                    lifecycleScope.launch {
                        try {
                            val res = withContext(Dispatchers.IO) {
                                VisualPresetEngine.applyPreset(this@MainActivity, frame.archive, chosen)
                            }
                            if (archiveFrames.size > 1) frame.isDirty = true
                            renderCurrentFrame()
                            val msg = buildString {
                                appendLine("Preset: ${res.presetName}")
                                appendLine("Parameter diubah: ${res.modifiedKeys}")
                                if (res.backupCreated) appendLine("Backup asli disimpan otomatis di aplikasi.")
                                if (res.sampleChanges.isNotEmpty()) {
                                    appendLine("\nContoh perubahan:")
                                    res.sampleChanges.forEach { appendLine("• $it") }
                                }
                            }
                            showInfoDialog("Preset Diterapkan", msg.trim())
                        } catch (e: Exception) {
                            showInfoDialog("Gagal menerapkan preset", e.message ?: e.toString())
                        } finally {
                            setLoading(false)
                        }
                    }
                } else {
                    setLoading(true, "Mengembalikan visualsettings.dat asli...")
                    lifecycleScope.launch {
                        try {
                            val ok = withContext(Dispatchers.IO) {
                                VisualPresetEngine.restoreOriginal(this@MainActivity, frame.archive)
                            }
                            if (ok) {
                                if (archiveFrames.size > 1) frame.isDirty = true
                                renderCurrentFrame()
                                showInfoDialog("Berhasil Restore", "visualsettings.dat asli berhasil dikembalikan ke update.rpf.")
                            } else {
                                showInfoDialog("Info", "Belum ada backup asli yang tersimpan.")
                            }
                        } catch (e: Exception) {
                            showInfoDialog("Gagal restore", e.message ?: e.toString())
                        } finally {
                            setLoading(false)
                        }
                    }
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showDlcManagerDialog() {
        val frame = currentFrame ?: return
        val packs = ModPackageInstaller.readDlcList(frame.archive)
        val items = arrayOf("➕ Tambah DLC Pack baru") + packs.map { "🗑 Hapus: $it" }

        MaterialAlertDialogBuilder(this)
            .setTitle("Kelola dlclist.xml (${packs.size} pack)")
            .setItems(items) { _, which ->
                if (which == 0) {
                    val input = EditText(this).apply {
                        hint = "contoh: gtr35"
                        setPadding(48, 32, 48, 32)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Tambah DLC Pack")
                        .setMessage("Masukkan nama folder di dalam dlcpacks/:")
                        .setView(input)
                        .setPositiveButton("Tambahkan") { _, _ ->
                            val packName = input.text.toString().trim()
                            if (packName.isNotEmpty()) {
                                val ok = ModPackageInstaller.addDlcPack(frame.archive, packName)
                                val msg = if (ok) "Ditambahkan: dlcpacks:/$packName/" else "Sudah ada atau gagal menambahkan."
                                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                                if (ok && archiveFrames.size > 1) frame.isDirty = true
                                renderCurrentFrame()
                            }
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                } else {
                    val targetPack = packs[which - 1]
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Hapus dari dlclist.xml?")
                        .setMessage("Hapus entri dlcpacks:/$targetPack/?")
                        .setPositiveButton("Hapus") { _, _ ->
                            val ok = ModPackageInstaller.removeDlcPack(frame.archive, targetPack)
                            Toast.makeText(this, if (ok) "Dihapus: $targetPack" else "Gagal menghapus.", Toast.LENGTH_SHORT).show()
                            if (ok && archiveFrames.size > 1) frame.isDirty = true
                            renderCurrentFrame()
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showInfoDialog(title: String, msg: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun setLoading(show: Boolean, text: String = "Memproses...") {
        binding.layoutLoading.visibility = if (show) View.VISIBLE else View.GONE
        binding.tvLoadingText.text = text
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun resolveDirectFile(uri: Uri): File? {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it) }?.takeIf { it.exists() && it.canRead() }
        }
        val docId = uri.lastPathSegment ?: return null
        if (uri.authority == "com.android.externalstorage.documents" && docId.contains(":")) {
            val split = docId.split(":", limit = 2)
            if (split[0].equals("primary", ignoreCase = true)) {
                val f = File(Environment.getExternalStorageDirectory(), split[1])
                if (f.exists() && f.canRead()) return f
            }
        }
        return null
    }

    private fun copyUriToCache(uri: Uri): File {
        val name = queryDisplayName(uri) ?: "temp_archive.rpf"
        val outFile = File(cacheDir, name)
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Gagal membaca file dari URI.")
        return outFile
    }

    private fun closeAllFrames() {
        while (archiveFrames.isNotEmpty()) {
            val f = archiveFrames.removeLast()
            f.archive.close()
            if (f.parentEntry != null) {
                f.archive.file.delete()
            }
        }
    }

    override fun onDestroy() {
        closeAllFrames()
        super.onDestroy()
    }
}
