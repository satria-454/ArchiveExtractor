package com.archiveextractor.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var btnOpenArchive: Button
    private lateinit var btnExtractArchive: Button
    private lateinit var tvArchiveInfo: TextView
    private lateinit var tvArchiveEntries: TextView

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var selectedUri: Uri? = null
    private var selectedFileName: String = ""

    private val openArchiveLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri?.let { inspectArchive(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnOpenArchive = findViewById(R.id.btnOpenArchive)
        btnExtractArchive = findViewById(R.id.btnExtractArchive)
        tvArchiveInfo = findViewById(R.id.tvArchiveInfo)
        tvArchiveEntries = findViewById(R.id.tvArchiveEntries)

        btnOpenArchive.setOnClickListener {
            openArchiveLauncher.launch(arrayOf("*/*"))
        }

        btnExtractArchive.setOnClickListener {
            val uri = selectedUri ?: return@setOnClickListener
            extractArchive(uri)
        }

        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { inspectArchive(it) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
    }

    private fun inspectArchive(uri: Uri) {
        val name = queryFileName(uri) ?: uri.lastPathSegment ?: "arsip"
        selectedUri = uri
        selectedFileName = name
        btnExtractArchive.isEnabled = false
        tvArchiveInfo.text = "Memeriksa: $name"
        tvArchiveEntries.text = "Membaca daftar isi arsip..."

        ioExecutor.execute {
            val tempFile = copyUriToTempFile(uri, name)
            if (tempFile == null) {
                runOnUiThread {
                    tvArchiveInfo.text = "Gagal membaca file: $name"
                    tvArchiveEntries.text = "Tidak dapat membuka stream file arsip."
                }
                return@execute
            }

            try {
                val entries = listArchiveEntries(tempFile, name)
                runOnUiThread {
                    btnExtractArchive.isEnabled = true
                    tvArchiveInfo.text = "File: $name (${entries.size} item)"
                    tvArchiveEntries.text = if (entries.isEmpty()) {
                        "(Arsip kosong)"
                    } else {
                        entries.joinToString("\n")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvArchiveInfo.text = "Gagal membaca format: $name"
                    tvArchiveEntries.text = "Error: ${e.message ?: "Format tidak didukung atau rusak"}"
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    private fun extractArchive(uri: Uri) {
        val name = selectedFileName.ifBlank { queryFileName(uri) ?: "arsip" }
        val baseFolderName = name.substringBeforeLast('.', name)
        val outDir = File(File(filesDir, "Extracted"), baseFolderName)

        btnOpenArchive.isEnabled = false
        btnExtractArchive.isEnabled = false
        tvArchiveInfo.text = "Mengekstrak: $name..."

        ioExecutor.execute {
            val tempFile = copyUriToTempFile(uri, name)
            if (tempFile == null) {
                runOnUiThread {
                    btnOpenArchive.isEnabled = true
                    btnExtractArchive.isEnabled = true
                    tvArchiveInfo.text = "Gagal menyalin file sebelum ekstrak."
                }
                return@execute
            }

            try {
                if (!outDir.exists()) {
                    outDir.mkdirs()
                }
                val extractedCount = extractArchiveToDir(tempFile, name, outDir)
                runOnUiThread {
                    btnOpenArchive.isEnabled = true
                    btnExtractArchive.isEnabled = true
                    tvArchiveInfo.text = "Selesai ekstrak $extractedCount file"
                    tvArchiveEntries.text = "Lokasi folder:\n${outDir.absolutePath}\n\n" +
                        "Daftar file hasil ekstrak:\n" +
                        (outDir.walkTopDown().filter { it.isFile }.map { it.relativeTo(outDir).path }.joinToString("\n"))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btnOpenArchive.isEnabled = true
                    btnExtractArchive.isEnabled = true
                    tvArchiveInfo.text = "Gagal mengekstrak: $name"
                    tvArchiveEntries.text = "Error: ${e.message ?: "Terjadi kesalahan saat ekstraksi"}"
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    private fun listArchiveEntries(file: File, fileName: String): List<String> {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".rar") || isRarSignature(file) -> {
                val names = mutableListOf<String>()
                Archive(file).use { archive ->
                    var header: FileHeader? = archive.nextFileHeader()
                    while (header != null) {
                        val entryName = header.fileName.replace('\\', '/')
                        val suffix = if (header.isDirectory) "/" else " (${header.fullUnpackSize} B)"
                        names.add("$entryName$suffix")
                        header = archive.nextFileHeader()
                    }
                }
                names
            }
            else -> {
                val names = mutableListOf<String>()
                ZipInputStream(file.inputStream().buffered()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val suffix = if (entry.isDirectory) "" else " (${entry.size.coerceAtLeast(0)} B)"
                        names.add("${entry.name}$suffix")
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                names
            }
        }
    }

    private fun extractArchiveToDir(file: File, fileName: String, destDir: File): Int {
        val lower = fileName.lowercase()
        var count = 0

        if (lower.endsWith(".rar") || isRarSignature(file)) {
            Archive(file).use { archive ->
                var header: FileHeader? = archive.nextFileHeader()
                while (header != null) {
                    val normalizedName = header.fileName.replace('\\', '/')
                    val targetFile = resolveSafeTarget(destDir, normalizedName)
                    if (header.isDirectory) {
                        targetFile.mkdirs()
                    } else {
                        targetFile.parentFile?.mkdirs()
                        FileOutputStream(targetFile).use { fos ->
                            archive.extractFile(header, fos)
                        }
                        count++
                    }
                    header = archive.nextFileHeader()
                }
            }
        } else {
            ZipInputStream(file.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val targetFile = resolveSafeTarget(destDir, entry.name)
                    if (entry.isDirectory) {
                        targetFile.mkdirs()
                    } else {
                        targetFile.parentFile?.mkdirs()
                        FileOutputStream(targetFile).use { fos ->
                            val buffer = ByteArray(8192)
                            var read = zis.read(buffer)
                            while (read != -1) {
                                fos.write(buffer, 0, read)
                                read = zis.read(buffer)
                            }
                            fos.flush()
                        }
                        count++
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return count
    }

    private fun resolveSafeTarget(destDir: File, entryName: String): File {
        val destCanonical = destDir.canonicalPath
        val targetFile = File(destDir, entryName)
        val targetCanonical = targetFile.canonicalPath
        if (targetCanonical != destCanonical && !targetCanonical.startsWith("$destCanonical${File.separator}")) {
            throw SecurityException("Entry arsip tidak valid (path traversal): $entryName")
        }
        return targetFile
    }

    private fun isRarSignature(file: File): Boolean {
        if (!file.exists() || file.length() < 7) return false
        val sig = ByteArray(7)
        file.inputStream().use { input ->
            val read = input.read(sig)
            if (read < 7) return false
        }
        // RAR4: 52 61 72 21 1A 07 00 | RAR5: 52 61 72 21 1A 07 01 00
        return sig[0] == 0x52.toByte() &&
            sig[1] == 0x61.toByte() &&
            sig[2] == 0x72.toByte() &&
            sig[3] == 0x21.toByte() &&
            sig[4] == 0x1A.toByte() &&
            sig[5] == 0x07.toByte()
    }

    private fun copyUriToTempFile(uri: Uri, originalName: String): File? {
        val ext = originalName.substringAfterLast('.', "bin").take(8)
        val temp = File.createTempFile("archive_tmp_", ".$ext", cacheDir)
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(8192)
                    var read = input.read(buffer)
                    while (read != -1) {
                        output.write(buffer, 0, read)
                        read = input.read(buffer)
                    }
                    output.flush()
                }
            } ?: return null
            temp
        } catch (_: Exception) {
            temp.delete()
            null
        }
    }

    private fun queryFileName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                return cursor.getString(nameIndex)
            }
        }
        return null
    }
}
