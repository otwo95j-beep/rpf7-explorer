package com.modtools.rpfeditor.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.modtools.rpfeditor.databinding.ActivityMainBinding
import com.modtools.rpfeditor.rpf.Rpf7Archive
import com.modtools.rpfeditor.rpf.RpfEncryption
import com.modtools.rpfeditor.rpf.RpfEntry
import com.modtools.rpfeditor.rpf.RpfKeyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: RpfEntryAdapter

    private var archive: Rpf7Archive? = null
    private val dirStack = ArrayDeque<RpfEntry.Directory>()
    private var currentItems: List<RpfEntry> = emptyList()

    private var pendingExtractEntry: RpfEntry? = null
    private var pendingReplaceEntry: RpfEntry.BinaryFile? = null
    private var pendingReplaceCompress: Boolean = false

    private val openRpfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            openArchiveFromUri(uri)
        }
    }

    private val importKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importAesKeyFromUri(uri)
        }
    }

    private val saveExtractLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val entry = pendingExtractEntry ?: return@registerForActivityResult
        pendingExtractEntry = null
        if (uri != null) {
            performExtract(entry, uri)
        }
    }

    private val pickReplaceLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val entry = pendingReplaceEntry ?: return@registerForActivityResult
        val compress = pendingReplaceCompress
        pendingReplaceEntry = null
        if (uri != null) {
            performReplace(entry, uri, compress)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = RpfEntryAdapter { entry -> onEntryClicked(entry) }
        binding.rvEntries.layoutManager = LinearLayoutManager(this)
        binding.rvEntries.adapter = adapter

        binding.btnOpenEmpty.setOnClickListener { launchOpenRpf() }
        binding.fabOpenRpf.setOnClickListener { launchOpenRpf() }
        binding.btnImportKey.setOnClickListener { importKeyLauncher.launch(arrayOf("*/*")) }
        binding.btnBackDir.setOnClickListener { navigateUpDirectory() }
        binding.btnGrantStorage.setOnClickListener { requestAllFilesAccess() }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applySearchFilter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (dirStack.size > 1) {
                    navigateUpDirectory()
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

    private fun updateStorageButton() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            binding.btnGrantStorage.visibility = View.VISIBLE
        } else {
            binding.btnGrantStorage.visibility = View.GONE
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

    private fun launchOpenRpf() {
        openRpfLauncher.launch(arrayOf("*/*"))
    }

    private fun importAesKeyFromUri(uri: Uri) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { input ->
                    val bytes = input.readBytes()
                    RpfKeyManager.saveAesKey(this@MainActivity, bytes)
                } ?: false
            }
            if (ok) {
                Toast.makeText(this@MainActivity, "AES Key (32 byte) berhasil disimpan.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Key tidak valid! File harus tepat 32 byte.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openArchiveFromUri(uri: Uri) {
        setLoading(true, "Membuka arsip RPF7...")
        lifecycleScope.launch {
            try {
                val resolvedFile = withContext(Dispatchers.IO) {
                    resolveDirectFile(uri) ?: copyUriToCache(uri)
                }
                val isDirectFile = resolvedFile.absolutePath.startsWith(Environment.getExternalStorageDirectory().absolutePath)
                val key = RpfKeyManager.loadAesKey(this@MainActivity)

                val newArchive = withContext(Dispatchers.IO) {
                    Rpf7Archive(resolvedFile, key)
                }

                archive?.close()
                archive = newArchive
                dirStack.clear()

                binding.tvTitle.text = queryDisplayName(uri) ?: resolvedFile.name
                binding.tvEncryptionBadge.visibility = View.VISIBLE
                binding.tvEncryptionBadge.text = newArchive.header.encryption.label

                val badgeColor = when (newArchive.header.encryption) {
                    RpfEncryption.OPEN, RpfEncryption.NONE -> getColor(com.modtools.rpfeditor.R.color.accent_green)
                    RpfEncryption.AES -> getColor(com.modtools.rpfeditor.R.color.accent_amber)
                    else -> getColor(com.modtools.rpfeditor.R.color.accent_red)
                }
                binding.tvEncryptionBadge.setTextColor(badgeColor)

                binding.tvArchiveStats.visibility = View.VISIBLE
                val modeLabel = if (isDirectFile) "Direct R/W" else "Cache Copy"
                binding.tvArchiveStats.text =
                    "${newArchive.header.entriesCount} entri • ${RpfEntryAdapter.formatBytes(resolvedFile.length())} • $modeLabel"

                if (!newArchive.canReadToc) {
                    binding.layoutEmpty.visibility = View.GONE
                    binding.rvEntries.visibility = View.GONE
                    binding.tilSearch.visibility = View.GONE
                    binding.tvBanner.visibility = View.VISIBLE
                    binding.tvBanner.text = newArchive.statusMessage ?: "TOC tidak dapat dibaca."
                    binding.tvSubtitle.text = "Enkripsi: ${newArchive.header.encryption.label}"
                    return@launch
                }

                binding.layoutEmpty.visibility = View.GONE
                binding.rvEntries.visibility = View.VISIBLE
                binding.tilSearch.visibility = View.VISIBLE

                if (!isDirectFile) {
                    binding.tvBanner.visibility = View.VISIBLE
                    binding.tvBanner.text = "Mode salinan cache: izinkan 'Akses Penyimpanan' agar replace file langsung mengedit file asli."
                } else if (newArchive.header.encryption == RpfEncryption.AES) {
                    binding.tvBanner.visibility = View.VISIBLE
                    binding.tvBanner.text = "Mode baca AES dengan key pribadi. Fitur replace langsung dikhususkan untuk arsip OPEN/NONE."
                } else {
                    binding.tvBanner.visibility = View.GONE
                }

                val root = newArchive.getRootDirectory()
                if (root != null) {
                    dirStack.addLast(root)
                    renderCurrentDirectory()
                }
            } catch (e: Exception) {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Gagal membuka .RPF")
                    .setMessage(e.message ?: e.toString())
                    .setPositiveButton("OK", null)
                    .show()
            } finally {
                setLoading(false)
            }
        }
    }

    private fun renderCurrentDirectory() {
        val arch = archive ?: return
        val current = dirStack.lastOrNull() ?: return
        currentItems = arch.getChildren(current)
        adapter.submitList(currentItems)
        binding.etSearch.setText("")
        binding.btnBackDir.visibility = if (dirStack.size > 1) View.VISIBLE else View.GONE
        val path = dirStack.joinToString(" / ") { if (it.index == 0) "root" else it.name }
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

    private fun navigateUpDirectory() {
        if (dirStack.size > 1) {
            dirStack.removeLast()
            renderCurrentDirectory()
        }
    }

    private fun onEntryClicked(entry: RpfEntry) {
        when (entry) {
            is RpfEntry.Directory -> {
                dirStack.addLast(entry)
                renderCurrentDirectory()
            }
            is RpfEntry.BinaryFile -> showBinaryEntryDialog(entry)
            is RpfEntry.ResourceFile -> showResourceEntryDialog(entry)
        }
    }

    private fun showBinaryEntryDialog(entry: RpfEntry.BinaryFile) {
        val arch = archive ?: return
        val canReplace = arch.header.encryption == RpfEncryption.OPEN || arch.header.encryption == RpfEncryption.NONE
        val options = if (canReplace) {
            arrayOf("Info Detail", "Ekstrak File", "Replace (Uncompressed / RAW)", "Replace (ZLIB Deflate)")
        } else {
            arrayOf("Info Detail", "Ekstrak File")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showInfoDialog(
                        entry.name,
                        buildString {
                            appendLine("Tipe: Binary File")
                            appendLine("Index TOC: ${entry.index}")
                            appendLine("Offset Byte: 0x${entry.byteOffset.toString(16).uppercase()} (${entry.byteOffset})")
                            appendLine("Ukuran Terkompresi: ${entry.compressedSize} B")
                            appendLine("Ukuran Asli: ${entry.uncompressedSize} B")
                            appendLine("Encryption Flag: ${entry.encryptionType}")
                        }
                    )
                    1 -> {
                        pendingExtractEntry = entry
                        saveExtractLauncher.launch(entry.name)
                    }
                    2 -> {
                        pendingReplaceEntry = entry
                        pendingReplaceCompress = false
                        pickReplaceLauncher.launch(arrayOf("*/*"))
                    }
                    3 -> {
                        pendingReplaceEntry = entry
                        pendingReplaceCompress = true
                        pickReplaceLauncher.launch(arrayOf("*/*"))
                    }
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showResourceEntryDialog(entry: RpfEntry.ResourceFile) {
        val options = arrayOf("Info Detail", "Ekstrak Raw Resource")
        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showInfoDialog(
                        entry.name,
                        buildString {
                            appendLine("Tipe: RSC7 Resource")
                            appendLine("Index TOC: ${entry.index}")
                            appendLine("Offset Byte: 0x${entry.byteOffset.toString(16).uppercase()}")
                            appendLine("Ukuran Slot: ${if (entry.isExtendedSize) ">16 MB (extended)" else "${entry.fileSize} B"}")
                            appendLine("System Flags: 0x${entry.systemFlags.toUInt().toString(16).uppercase()}")
                            appendLine("Graphics Flags: 0x${entry.graphicsFlags.toUInt().toString(16).uppercase()}")
                        }
                    )
                    1 -> {
                        pendingExtractEntry = entry
                        saveExtractLauncher.launch(entry.name)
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

    private fun performReplace(entry: RpfEntry.BinaryFile, srcUri: Uri, compress: Boolean) {
        val arch = archive ?: return
        setLoading(true, "Mengganti ${entry.name}...")
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(srcUri)?.use { input ->
                        arch.replaceBinaryFile(entry, input, compress)
                    } ?: throw IllegalStateException("Tidak dapat membaca file pengganti.")
                }
                renderCurrentDirectory()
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

    private fun showInfoDialog(title: String, msg: String) {
        AlertDialog.Builder(this)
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

    override fun onDestroy() {
        archive?.close()
        super.onDestroy()
    }
}
