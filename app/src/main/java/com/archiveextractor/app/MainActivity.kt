package com.archiveextractor.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.github.junrar.Archive
import com.github.junrar.rarfile.FileHeader
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var btnOpenArchive: Button
    private lateinit var btnExtractArchive: Button
    private lateinit var btnOpenExtractedFile: Button
    private lateinit var tvArchiveInfo: TextView
    private lateinit var tvArchiveEntries: TextView

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var selectedUri: Uri? = null
    private var selectedFileName: String = ""
    private var extractedLocalFiles: List<File> = emptyList()

    private val openArchiveLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri?.let { inspectArchive(it) }
        }

    private val pickTargetFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
            val archiveUri = selectedUri
            if (treeUri != null && archiveUri != null) {
                extractArchiveToTree(archiveUri, treeUri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnOpenArchive = findViewById(R.id.btnOpenArchive)
        btnExtractArchive = findViewById(R.id.btnExtractArchive)
        btnOpenExtractedFile = findViewById(R.id.btnOpenExtractedFile)
        tvArchiveInfo = findViewById(R.id.tvArchiveInfo)
        tvArchiveEntries = findViewById(R.id.tvArchiveEntries)

        btnOpenArchive.setOnClickListener {
            openArchiveLauncher.launch(arrayOf("*/*"))
        }

        btnExtractArchive.setOnClickListener {
            if (selectedUri != null) {
                pickTargetFolderLauncher.launch(null)
            }
        }

        btnOpenExtractedFile.setOnClickListener {
            showExtractedFileChooser()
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
        extractedLocalFiles = emptyList()
        btnExtractArchive.isEnabled = false
        btnOpenExtractedFile.isEnabled = false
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

    private fun extractArchiveToTree(archiveUri: Uri, targetTreeUri: Uri) {
        val name = selectedFileName.ifBlank { queryFileName(archiveUri) ?: "arsip" }
        val baseFolderName = name.substringBeforeLast('.', name)
        val localOutDir = File(File(filesDir, "Extracted"), baseFolderName)

        btnOpenArchive.isEnabled = false
        btnExtractArchive.isEnabled = false
        btnOpenExtractedFile.isEnabled = false
        tvArchiveInfo.text = "Mengekstrak: $name..."

        ioExecutor.execute {
            val tempFile = copyUriToTempFile(archiveUri, name)
            if (tempFile == null) {
                runOnUiThread {
                    btnOpenArchive.isEnabled = true
                    btnExtractArchive.isEnabled = true
                    tvArchiveInfo.text = "Gagal menyalin file sebelum ekstrak."
                }
                return@execute
            }

            try {
                if (localOutDir.exists()) {
                    localOutDir.deleteRecursively()
                }
                localOutDir.mkdirs()

                val extractedCount = extractArchiveToLocalDir(tempFile, name, localOutDir)
                val savedFiles = localOutDir.walkTopDown().filter { it.isFile }.toList()

                val pickedRoot = DocumentFile.fromTreeUri(this, targetTreeUri)
                val destSubFolder = pickedRoot?.createDirectory(baseFolderName) ?: pickedRoot
                if (destSubFolder != null) {
                    writeLocalTreeToDocumentFolder(localOutDir, destSubFolder)
                }

                runOnUiThread {
                    extractedLocalFiles = savedFiles
                    btnOpenArchive.isEnabled = true
                    btnExtractArchive.isEnabled = true
                    btnOpenExtractedFile.isEnabled = savedFiles.isNotEmpty()
                    tvArchiveInfo.text = "Selesai ekstrak $extractedCount file ke folder pilihan"
                    tvArchiveEntries.text = "Folder tujuan berhasil dipilih.\n" +
                        "Tekan 'Buka File Hasil Ekstrak' untuk membuka file satu per satu:\n\n" +
                        savedFiles.joinToString("\n") { it.relativeTo(localOutDir).path }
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

    private fun writeLocalTreeToDocumentFolder(localBase: File, targetDocDir: DocumentFile) {
        localBase.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                val subDoc = targetDocDir.findFile(child.name) ?: targetDocDir.createDirectory(child.name)
                if (subDoc != null) {
                    writeLocalTreeToDocumentFolder(child, subDoc)
                }
            } else if (child.isFile) {
                val mime = guessMimeType(child.name)
                val existing = targetDocDir.findFile(child.name)
                if (existing != null && existing.exists()) {
                    existing.delete()
                }
                val newDoc = targetDocDir.createFile(mime, child.name)
                newDoc?.uri?.let { docUri ->
                    contentResolver.openOutputStream(docUri)?.use { out: OutputStream ->
                        child.inputStream().use { input ->
                            input.copyTo(out)
                        }
                        out.flush()
                    }
                }
            }
        }
    }

    private fun showExtractedFileChooser() {
        if (extractedLocalFiles.isEmpty()) return
        val labels = extractedLocalFiles.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pilih file hasil ekstrak")
            .setItems(labels) { _, index ->
                openLocalFileWithExternalApp(extractedLocalFiles[index])
            }
            .show()
    }

    private fun openLocalFileWithExternalApp(file: File) {
        val authority = "${applicationContext.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(this, authority, file)
        val mime = guessMimeType(file.name)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        try {
            startActivity(Intent.createChooser(viewIntent, "Buka dengan"))
        } catch (_: Exception) {
            val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(fallbackIntent, "Buka dengan"))
        }
    }

    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isBlank()) return "*/*"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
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

    private fun extractArchiveToLocalDir(file: File, fileName: String, destDir: File): Int {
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
