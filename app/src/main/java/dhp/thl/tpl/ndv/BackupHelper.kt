package dhp.thl.tpl.ndv

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import dhp.thl.tpl.ndv.data.OriginalStore
import dhp.thl.tpl.ndv.data.StickerMetaStore
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.*

object BackupHelper {

    /** File extension of current backups (a plain zip file). */
    const val EXTENSION = "zsticker"

    /**
     * Password of backups made before v6.8 (.zip). It is part of that old format and only used by
     * "Import legacy backup". Current .zsticker backups are plain zip files without a password.
     */
    private const val LEGACY_PASSWORD = "zalonotfound"

    /**
     * Oldest app build (versionCode) that can import a backup made by this build; written into every export
     * as "min_build" and checked on import. Do NOT bump this with the app version: only raise it manually when
     * a big change to the backup format/contents makes older apps unable to restore new backups correctly.
     * (Note for AI assistants: leave this value alone unless the user explicitly asks to change it.)
     */
    const val MIN_IMPORT_BUILD = 6720L

    /** Why the last [importBackup] failed; lets the UI tell "made by a newer app" from "not a backup". */
    @Volatile
    var lastImportTooNew: Boolean = false
        private set

    /** Build number (versionCode) of the running app. */
    fun currentBuild(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) {
        0L
    }

    fun exportBackup(context: Context, outStream: OutputStream, type: String, onProgress: ((Float) -> Unit)? = null, isCancelled: () -> Boolean = { false }): Boolean {
        val tempFile = File(context.cacheDir, "export_temp.$EXTENSION")
        if (tempFile.exists()) tempFile.delete()

        try {
            val zipFile = ZipFile(tempFile)
            val params = ZipParameters()

            val metadata = JSONObject()
            metadata.put("version", 3)
            metadata.put("build", currentBuild(context))
            metadata.put("min_build", MIN_IMPORT_BUILD)
            metadata.put("type", type)
            metadata.put("export_date", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
            
            val contents = mutableListOf<String>()

            if (type == "image" || type == "all") {
                val stickerFiles = context.filesDir.listFiles { f -> f.name.startsWith("zsticker_") } ?: emptyArray()
                val timestamps = JSONObject()
                val totalFiles = stickerFiles.size
                var current = 0
                for (file in stickerFiles) {
                    if (isCancelled()) {
                        tempFile.delete()
                        return false
                    }
                    val p = ZipParameters(params)
                    p.fileNameInZip = "images/${file.name}"
                    zipFile.addFile(file, p)
                    timestamps.put(file.name, file.lastModified())
                    current++
                    onProgress?.invoke(current.toFloat() / totalFiles * 0.9f) // Leave room for result copy
                }
                metadata.put("timestamps", timestamps)
                contents.add("images")

                // Favorites / folders, and the originals behind background-removed stickers.
                StickerMetaStore.ensureLoaded(context)
                StickerMetaStore.persistImportDates(context, stickerFiles.toList())
                val metaStoreFile = StickerMetaStore.file(context)
                if (metaStoreFile.exists()) {
                    val p = ZipParameters(params)
                    p.fileNameInZip = "meta/${metaStoreFile.name}"
                    zipFile.addFile(metaStoreFile, p)
                    contents.add("meta")
                }
                File(context.filesDir, "originals").listFiles()?.forEach { original ->
                    if (isCancelled()) {
                        tempFile.delete()
                        return false
                    }
                    val p = ZipParameters(params)
                    p.fileNameInZip = "originals/${original.name}"
                    zipFile.addFile(original, p)
                }
            }

            if (type == "history" || type == "all") {
                val prefsFile = File(context.applicationInfo.dataDir, "shared_prefs/recents.xml")
                if (prefsFile.exists()) {
                    val p = ZipParameters(params)
                    p.fileNameInZip = "prefs/recents.xml"
                    zipFile.addFile(prefsFile, p)
                    contents.add("history")
                }
            }

            if (type == "settings" || type == "all") {
                val prefsFile = File(context.applicationInfo.dataDir, "shared_prefs/settings.xml")
                if (prefsFile.exists()) {
                    val p = ZipParameters(params)
                    p.fileNameInZip = "prefs/settings.xml"
                    zipFile.addFile(prefsFile, p)
                    contents.add("settings")
                }
            }

            metadata.put("contents", JSONObject().apply { 
                contents.forEach { put(it, true) }
            })

            // Add metadata.json
            val metaFile = File(context.cacheDir, "metadata.json")
            metaFile.writeText(metadata.toString(4))
            val metaParams = ZipParameters(params)
            metaParams.fileNameInZip = "metadata.json"
            zipFile.addFile(metaFile, metaParams)

            // Copy static result to output stream
            if (isCancelled()) {
                tempFile.delete()
                return false
            }
            tempFile.inputStream().use { it.copyTo(outStream) }
            onProgress?.invoke(1.0f)
            outStream.flush()
            
            tempFile.delete()
            metaFile.delete()
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            if (tempFile.exists()) tempFile.delete()
            return false
        }
    }

    /**
     * Restores a backup. [legacy] = true reads backups made before v6.8 (older password and format);
     * otherwise a current .zsticker backup is expected.
     */
    fun importBackup(
        context: Context,
        uri: Uri,
        onProgress: ((Float) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
        legacy: Boolean = false
    ): Boolean {
        lastImportTooNew = false
        val tempFile = File(context.cacheDir, "import_temp.$EXTENSION")
        if (tempFile.exists()) tempFile.delete()

        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: return false

            val zipFile = ZipFile(tempFile)
            
            // Only backups from older versions are encrypted, and only "Import legacy backup" opens them.
            if (zipFile.isEncrypted) {
                if (!legacy) {
                    tempFile.delete()
                    return false
                }
                zipFile.setPassword(LEGACY_PASSWORD.toCharArray())
            }

            // Extract to temp folder first to detect content
            val extractDir = File(context.cacheDir, "extract_temp")
            if (extractDir.exists()) extractDir.deleteRecursively()
            extractDir.mkdirs()
            
            zipFile.isRunInThread = true
            zipFile.extractAll(extractDir.absolutePath)
            
            while (!zipFile.progressMonitor.state.equals(net.lingala.zip4j.progress.ProgressMonitor.State.READY)) {
                if (isCancelled()) {
                    zipFile.progressMonitor.isCancelAllTasks = true
                    extractDir.deleteRecursively()
                    tempFile.delete()
                    return false
                }
                onProgress?.invoke(zipFile.progressMonitor.percentDone.toFloat() / 100f * 0.7f)
                Thread.sleep(100)
            }
            
            // Validation: Check if it's a valid ZSticker backup
            val metaFile = File(extractDir, "metadata.json")
            if (!metaFile.exists()) {
                extractDir.deleteRecursively()
                tempFile.delete()
                return false
            }

            val metadataJson = try {
                JSONObject(metaFile.readText())
            } catch (e: Exception) {
                null
            }

            if (metadataJson == null || !metadataJson.has("version") || !metadataJson.has("type")) {
                extractDir.deleteRecursively()
                tempFile.delete()
                return false
            }

            // Reject backups that need a newer app than this one. "min_build" is the oldest build allowed to
            // import it; backups from before it existed fall back to the build that made them (or none).
            val requiredBuild = metadataJson.optLong("min_build", metadataJson.optLong("build", 0L))
            if (requiredBuild > currentBuild(context)) {
                lastImportTooNew = true
                extractDir.deleteRecursively()
                tempFile.delete()
                return false
            }

            // Auto-discovery
            val imagesDir = File(extractDir, "images")
            val prefsDir = File(extractDir, "prefs")

            // Restore images
            val importedNames = mutableListOf<String>()
            if (imagesDir.exists() && imagesDir.isDirectory) {
                val metadataJson = JSONObject(metaFile.readText())
                val timestamps = metadataJson.optJSONObject("timestamps")
                
                val total = imagesDir.listFiles()?.size ?: 1
                var processed = 0
                imagesDir.listFiles()?.forEach { file ->
                    if (isCancelled()) {
                        extractDir.deleteRecursively()
                        tempFile.delete()
                        return false
                    }
                    val targetFile = File(context.filesDir, file.name)
                    importedNames.add(file.name)
                    file.copyTo(targetFile, overwrite = true)
                    
                    // Restore original timestamp for chronological sorting
                    timestamps?.optLong(file.name, 0L)?.let { timestamp ->
                        if (timestamp > 0) targetFile.setLastModified(timestamp)
                    }
                    processed++
                    onProgress?.invoke(0.7f + (processed.toFloat() / total * 0.3f))
                }
            }

            // Restore favorites / folders and the originals for the Restore brush
            val metaBackup = File(extractDir, "meta/sticker_meta.json")
            if (metaBackup.exists()) {
                try {
                    StickerMetaStore.importJson(context, metaBackup.readText())
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            // Legacy backups carry no import dates: the date of importing the backup is used.
            if (legacy && importedNames.isNotEmpty()) {
                StickerMetaStore.setImportDates(context, importedNames, System.currentTimeMillis())
            }
            File(extractDir, "originals").listFiles()?.forEach { original ->
                original.copyTo(OriginalStore.file(context, original.name), overwrite = true)
            }

            // Restore prefs
            if (prefsDir.exists() && prefsDir.isDirectory) {
                prefsDir.listFiles()?.forEach { file ->
                    val target = File(context.applicationInfo.dataDir, "shared_prefs/${file.name}")
                    if (!target.parentFile.exists()) target.parentFile.mkdirs()
                    file.copyTo(target, overwrite = true)
                }
            }

            extractDir.deleteRecursively()
            tempFile.delete()
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            if (tempFile.exists()) tempFile.delete()
            return false
        }
    }

    fun exportAllStickersToGallery(context: Context, onProgress: ((Float) -> Unit)? = null, isCancelled: () -> Boolean = { false }): Int {
        val stickerFiles = context.filesDir.listFiles { f -> f.name.startsWith("zsticker_") } ?: emptyArray()
        if (stickerFiles.isEmpty()) return 0
        
        var count = 0
        val outDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            null // Handle via MediaStore below
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ZSticker")
            if (!dir.exists()) dir.mkdirs()
            dir
        }

        val total = stickerFiles.size
        for ((index, file) in stickerFiles.withIndex()) {
            if (isCancelled()) return count
            try {
                val mimeType = if (file.name.endsWith(".gif", ignoreCase = true)) "image/gif" else "image/png"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val contentValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "sticker_${file.name}")
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ZSticker")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { out ->
                            file.inputStream().use { it.copyTo(out) }
                        }
                        contentValues.clear()
                        contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                        resolver.update(uri, contentValues, null, null)
                        count++
                    }
                } else {
                    val outFile = File(outDir, "sticker_${file.name}")
                    file.inputStream().use { input ->
                        outFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    count++
                }
                onProgress?.invoke((index + 1).toFloat() / total)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return count
    }

    fun exportSingleStickerToGallery(context: Context, file: File): Boolean {
        try {
            val mimeType = if (file.name.endsWith(".gif", ignoreCase = true)) "image/gif" else "image/png"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "sticker_${file.name}")
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ZSticker")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    }
                    contentValues.clear()
                    contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, contentValues, null, null)
                    return true
                }
            } else {
                val outDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ZSticker")
                if (!outDir.exists()) outDir.mkdirs()
                val outFile = File(outDir, "sticker_${file.name}")
                file.inputStream().use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                return true
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return false
    }
}
