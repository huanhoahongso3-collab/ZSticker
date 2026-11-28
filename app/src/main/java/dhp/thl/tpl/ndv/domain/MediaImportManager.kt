package dhp.thl.tpl.ndv.domain

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.gowtham.library.utils.TrimType
import com.gowtham.library.utils.TrimVideo
import dhp.thl.tpl.ndv.BaseActivity
import dhp.thl.tpl.ndv.ProgressDialog
import dhp.thl.tpl.ndv.R
import dhp.thl.tpl.ndv.ToastUtils
import dhp.thl.tpl.ndv.data.StickerRepository
import dhp.thl.tpl.ndv.gif.AnimatedImageConverter
import dhp.thl.tpl.ndv.gif.VideoToGifConverter
import dhp.thl.tpl.ndv.ui.showMonetDialog
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.concurrent.thread

/**
 * Handles media importing, share/view intents, live photo detection & extraction,
 * video container detection, sequential multi-video trimmer queue, and video-to-GIF conversion.
 */
class MediaImportManager(
    private val activity: BaseActivity,
    private val videoTrimLauncherProvider: () -> ActivityResultLauncher<Intent>,
    private val onStickerAdded: (() -> Unit)? = null
) {
    data class VideoJob(
        val uri: Uri,
        val ownedTempFile: File? = null,
        val isLivePhoto: Boolean = false
    )

    private val pendingVideoQueue = ArrayDeque<VideoJob>()
    private var currentVideoJob: VideoJob? = null
    private var queueTotalCount: Int = 0
    private var queueCurrentIndex: Int = 0

    fun saveState(outState: Bundle) {
        currentVideoJob?.let { job ->
            outState.putString("current_job_uri", job.uri.toString())
            outState.putString("current_temp_video_path", job.ownedTempFile?.absolutePath)
            outState.putBoolean("current_job_is_live", job.isLivePhoto)
        }
        outState.putInt("queue_total_count", queueTotalCount)
        outState.putInt("queue_current_index", queueCurrentIndex)
        if (pendingVideoQueue.isNotEmpty()) {
            outState.putStringArrayList("pending_queue_uris", ArrayList(pendingVideoQueue.map { it.uri.toString() }))
            outState.putStringArrayList("pending_queue_temps", ArrayList(pendingVideoQueue.map { it.ownedTempFile?.absolutePath ?: "" }))
            outState.putBooleanArray("pending_queue_is_live", pendingVideoQueue.map { it.isLivePhoto }.toBooleanArray())
        }
    }

    fun restoreSavedState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        val curUriStr = savedInstanceState.getString("current_job_uri")
        val curTempPath = savedInstanceState.getString("current_temp_video_path")
        val curTempFile = curTempPath?.let { File(it).takeIf { f -> f.exists() } }
        if (curUriStr != null) {
            currentVideoJob = VideoJob(
                uri = Uri.parse(curUriStr),
                ownedTempFile = curTempFile,
                isLivePhoto = savedInstanceState.getBoolean("current_job_is_live", false)
            )
        } else if (curTempFile != null) {
            currentVideoJob = VideoJob(uri = Uri.fromFile(curTempFile), ownedTempFile = curTempFile)
        }

        queueTotalCount = savedInstanceState.getInt("queue_total_count", 0)
        queueCurrentIndex = savedInstanceState.getInt("queue_current_index", 0)

        val uris = savedInstanceState.getStringArrayList("pending_queue_uris")
        val temps = savedInstanceState.getStringArrayList("pending_queue_temps")
        val isLiveArr = savedInstanceState.getBooleanArray("pending_queue_is_live")
        if (uris != null) {
            pendingVideoQueue.clear()
            for (i in uris.indices) {
                val tempPath = temps?.getOrNull(i)?.takeIf { it.isNotEmpty() }
                val tempFile = tempPath?.let { File(it).takeIf { f -> f.exists() } }
                pendingVideoQueue.addLast(
                    VideoJob(
                        uri = Uri.parse(uris[i]),
                        ownedTempFile = tempFile,
                        isLivePhoto = isLiveArr?.getOrNull(i) ?: false
                    )
                )
            }
        }
    }

    fun checkPendingShareIntent(intent: Intent?) {
        val currentIntent = intent ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        if (currentIntent.getBooleanExtra("zsticker_share_handled", false)) return
        val action = currentIntent.action
        if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE || action == Intent.ACTION_VIEW) {
            currentIntent.putExtra("zsticker_share_handled", true)
            handleIncomingShare(currentIntent)
        }
    }

    fun handleIncomingShare(intent: Intent?) {
        if (intent == null) return
        val uris = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
                if (uris.isEmpty()) {
                    intent.data?.let { uris.add(it) }
                }
                if (uris.isEmpty()) {
                    intent.clipData?.let { clip ->
                        for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
                if (uris.isEmpty()) {
                    intent.getStringExtra(Intent.EXTRA_STREAM)?.let { str ->
                        if (str.isNotBlank()) uris.add(Uri.parse(str))
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { uris.add(it) }
                if (uris.isEmpty()) {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
                }
                if (uris.isEmpty()) {
                    intent.clipData?.let { clip ->
                        for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
            }
        }

        if (uris.isNotEmpty()) {
            handleMediaUris(uris.toList(), intent.type)
        }
    }

    fun isVideoUri(uri: Uri, hintMimeType: String? = null): Boolean {
        val mimeType = try { activity.contentResolver.getType(uri) ?: "" } catch (_: Exception) { "" }
        if (mimeType.startsWith("video/", ignoreCase = true)) return true
        if (hintMimeType != null && hintMimeType.startsWith("video/", ignoreCase = true)) return true
        val uriStr = Uri.decode(uri.toString()).lowercase()
        val path = (uri.path ?: uriStr).lowercase()
        if (path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mkv") ||
            path.endsWith(".3gp") || path.endsWith(".mov") || path.endsWith(".avi") || path.endsWith(".m4v") ||
            uriStr.contains("/video/") || uriStr.contains("video:")
        ) return true

        // Check container magic bytes (MP4/MOV/3GP ftyp, WebM/MKV EBML, AVI RIFF)
        try {
            openUriInputStream(uri)?.use { stream ->
                val header = ByteArray(16)
                val read = stream.read(header)
                if (read >= 12) {
                    val boxType = String(header, 4, 4, Charsets.ISO_8859_1)
                    if (boxType == "ftyp" || boxType == "moov" || boxType == "wide" || boxType == "mdat") {
                        return true
                    }
                    if (header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() &&
                        header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()
                    ) {
                        return true
                    }
                    val riff = String(header, 0, 4, Charsets.ISO_8859_1)
                    val avi = String(header, 8, 4, Charsets.ISO_8859_1)
                    if (riff == "RIFF" && avi == "AVI ") {
                        return true
                    }
                }
            }
        } catch (_: Exception) {}

        val retriever = MediaMetadataRetriever()
        return try {
            if (uri.scheme == "file" || uri.scheme == null) {
                retriever.setDataSource(uri.path ?: uri.toString())
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" ||
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) != null
            } else {
                val pfd = activity.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    pfd.use {
                        retriever.setDataSource(it.fileDescriptor)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" ||
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) != null
                    }
                } else {
                    retriever.setDataSource(activity, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" ||
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) != null
                }
            }
        } catch (_: Exception) {
            false
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun isSeekableVideoUri(srcUri: Uri): Boolean {
        return try {
            if (srcUri.scheme == "file" || srcUri.scheme == null) {
                val f = File(srcUri.path ?: srcUri.toString())
                f.exists() && f.canRead() && f.length() > 0L
            } else {
                activity.contentResolver.openFileDescriptor(srcUri, "r")?.use { pfd ->
                    pfd.statSize > 0L
                } == true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isOwnedTempFile(file: File): Boolean {
        return try {
            val path = file.canonicalPath
            val cachePath = activity.cacheDir.canonicalPath
            val extTrimPath = activity.getExternalFilesDir("TrimmedVideo")?.canonicalPath
            path.startsWith(cachePath) || (extTrimPath != null && path.startsWith(extTrimPath))
        } catch (_: Exception) {
            false
        }
    }

    fun openUriInputStream(srcUri: Uri): InputStream? {
        try {
            if (srcUri.scheme == "file" || srcUri.scheme == null) {
                val file = File(srcUri.path ?: srcUri.toString())
                if (file.exists()) return file.inputStream()
            }
        } catch (_: Exception) {}
        try {
            activity.contentResolver.openInputStream(srcUri)?.let { return it }
        } catch (_: Exception) {}
        try {
            activity.contentResolver.openAssetFileDescriptor(srcUri, "r")?.createInputStream()?.let { return it }
        } catch (_: Exception) {}
        return null
    }

    private fun prepareVideoFile(srcUri: Uri): File? {
        return try {
            val validVideoExts = setOf("mp4", "webm", "mkv", "mov", "3gp", "m4v")
            val rawExt = try {
                val mime = activity.contentResolver.getType(srcUri)
                if (mime != null) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase() else null
            } catch (_: Exception) { null }
            val ext = if (rawExt != null && rawExt in validVideoExts) rawExt else "mp4"

            val tempFile = File(activity.cacheDir, "trim_input_${System.currentTimeMillis()}.$ext")
            openUriInputStream(srcUri)?.use { input ->
                BufferedOutputStream(FileOutputStream(tempFile), 65536).use { out ->
                    input.copyTo(out, bufferSize = 65536)
                }
            }
            if (tempFile.exists() && tempFile.length() > 0) tempFile else {
                tempFile.delete()
                null
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun handleMediaUris(uris: List<Uri>, intentMimeType: String? = null) {
        if (uris.isEmpty()) return

        thread {
            val videoUris = mutableListOf<Uri>()
            val livePhotoUris = mutableListOf<Uri>()
            val normalUris = mutableListOf<Uri>()

            for (uri in uris) {
                val hint = if (uris.size == 1) intentMimeType else null
                when {
                    isVideoUri(uri, hint) -> videoUris.add(uri)
                    AnimatedImageConverter.detectAnimationType(activity, uri) == AnimatedImageConverter.AnimationType.NONE &&
                        LivePhotoExtractor.isLivePhoto(activity, uri) -> livePhotoUris.add(uri)
                    else -> normalUris.add(uri)
                }
            }

            if (normalUris.isNotEmpty()) {
                importNormalImagesSync(normalUris, intentMimeType)
            }

            if (livePhotoUris.isEmpty()) {
                if (videoUris.isNotEmpty()) {
                    activity.runOnUiThread {
                        enqueueAndStartVideos(videoUris.map { VideoJob(it, isLivePhoto = false) })
                    }
                }
                return@thread
            }

            val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val liveMode = prefs.getString("live_photo_import_mode", null)
                ?: if (prefs.getBoolean("auto_live_photo_gif", false)) "gif" else "ask"

            val trimLivePhoto = prefs.getBoolean("trim_live_photo", true)

            when (liveMode) {
                "gif" -> {
                    if (trimLivePhoto) {
                        activity.runOnUiThread {
                            extractAndQueueLivePhotos(livePhotoUris, videoUris)
                        }
                    } else {
                        autoConvertLivePhotosSync(livePhotoUris, intentMimeType)
                        if (videoUris.isNotEmpty()) {
                            activity.runOnUiThread {
                                enqueueAndStartVideos(videoUris.map { VideoJob(it, isLivePhoto = false) })
                            }
                        }
                    }
                }
                "static" -> {
                    importNormalImagesSync(livePhotoUris, intentMimeType)
                    if (videoUris.isNotEmpty()) {
                        activity.runOnUiThread {
                            enqueueAndStartVideos(videoUris.map { VideoJob(it, isLivePhoto = false) })
                        }
                    }
                }
                else -> {
                    activity.runOnUiThread {
                        showLivePhotoChoiceDialog(livePhotoUris, videoUris, intentMimeType)
                    }
                }
            }
        }
    }

    private fun importNormalImagesSync(uris: List<Uri>, intentMimeType: String?) {
        val progressDialog = ProgressDialog.newInstance(activity.getString(R.string.importing_sticker))
        activity.runOnUiThread {
            progressDialog.showSafe(activity.supportFragmentManager, "import_media")
        }

        var hasSuccess = false
        var hasUnsupported = false
        var hasFailed = false

        for ((index, uri) in uris.withIndex()) {
            val mimeType = try {
                activity.contentResolver.getType(uri) ?: intentMimeType ?: ""
            } catch (_: Exception) { "" }
            val animType = AnimatedImageConverter.detectAnimationType(activity, uri)
            if (animType != AnimatedImageConverter.AnimationType.NONE) {
                activity.runOnUiThread {
                    progressDialog.updateMessage(activity.getString(R.string.converting_animated_sticker))
                }
                val destFile = File(activity.filesDir, "zsticker_${System.currentTimeMillis()}.gif")
                val success = AnimatedImageConverter.convertToZaloGif(activity, uri, destFile) { p ->
                    activity.runOnUiThread { progressDialog.updateProgress((index + p) / uris.size) }
                }
                if (success) hasSuccess = true else hasFailed = true
            } else if (
                mimeType.startsWith("image/") ||
                mimeType.isEmpty() ||
                mimeType == "*/*" ||
                mimeType == "application/octet-stream"
            ) {
                activity.runOnUiThread {
                    progressDialog.updateMessage(activity.getString(R.string.importing_sticker))
                }
                if (importStillImageSync(uri)) hasSuccess = true else hasFailed = true
            } else {
                hasUnsupported = true
            }
            activity.runOnUiThread { progressDialog.updateProgress((index + 1).toFloat() / uris.size) }
        }

        activity.runOnUiThread {
            progressDialog.dismissSafe()
            if (hasSuccess) {
                StickerRepository.refreshHome(activity) {
                    onStickerAdded?.invoke()
                }
                ToastUtils.showToast(activity, activity.getString(R.string.success))
            }
            if (hasUnsupported) ToastUtils.showToast(activity, activity.getString(R.string.unsupported_file_type))
            else if (hasFailed) ToastUtils.showToast(activity, activity.getString(R.string.failed))
        }
    }

    private fun importStillImageSync(uri: Uri): Boolean {
        return try {
            openUriInputStream(uri)?.use { input ->
                val file = File(activity.filesDir, "zsticker_${System.currentTimeMillis()}_${System.nanoTime() and 0xFFFF}.png")
                BufferedOutputStream(FileOutputStream(file), 65536).use { out ->
                    if (input.copyTo(out, bufferSize = 65536) > 0) true else {
                        file.delete()
                        false
                    }
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun autoConvertLivePhotosSync(livePhotoUris: List<Uri>, intentMimeType: String?) {
        val progressDialog = ProgressDialog.newInstance(activity.getString(R.string.converting_video))
        activity.runOnUiThread {
            progressDialog.showSafe(activity.supportFragmentManager, "auto_live_photo")
        }

        var hasSuccess = false
        var hasFailed = false

        for ((index, uri) in livePhotoUris.withIndex()) {
            val extracted = LivePhotoExtractor.extractVideoToTempFile(activity, uri)
            if (extracted != null) {
                val destFile = File(activity.filesDir, "zsticker_${System.currentTimeMillis()}_${System.nanoTime() and 0xFFFF}.gif")
                // Auto-convert live photos converts the entire clip without enforcing the 5s video cut.
                val success = VideoToGifConverter.convertVideoToGif(
                    activity,
                    Uri.fromFile(extracted),
                    destFile,
                    startMs = 0L,
                    maxDurationMs = Long.MAX_VALUE,
                    fps = 10
                ) { p ->
                    activity.runOnUiThread { progressDialog.updateProgress((index + p) / livePhotoUris.size) }
                }
                extracted.delete()
                if (success) hasSuccess = true else hasFailed = true
            } else {
                // Fallback to still image if extraction unexpectedly failed
                if (importStillImageSync(uri)) hasSuccess = true else hasFailed = true
            }
            activity.runOnUiThread { progressDialog.updateProgress((index + 1).toFloat() / livePhotoUris.size) }
        }

        activity.runOnUiThread {
            progressDialog.dismissSafe()
            if (hasSuccess) {
                StickerRepository.refreshHome(activity) {
                    onStickerAdded?.invoke()
                }
                ToastUtils.showToast(activity, activity.getString(R.string.success))
            } else if (hasFailed) {
                ToastUtils.showToast(activity, activity.getString(R.string.failed))
            }
        }
    }

    private fun showLivePhotoChoiceDialog(
        livePhotoUris: List<Uri>,
        videoUris: List<Uri>,
        intentMimeType: String?
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val density = activity.resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padTop = (4 * density).toInt()
        val applyNextCheckBox = MaterialCheckBox(activity).apply {
            setText(R.string.live_photo_apply_next_time)
            isChecked = false
        }
        val container = FrameLayout(activity).apply {
            setPadding(padH, padTop, padH, 0)
            addView(applyNextCheckBox)
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.live_photo_dialog_title, livePhotoUris.size))
            .setMessage(activity.getString(R.string.live_photo_dialog_message))
            .setView(container)
            .setPositiveButton(R.string.live_photo_import_as_gif) { _, _ ->
                val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
                if (applyNextCheckBox.isChecked) {
                    prefs.edit()
                        .putString("live_photo_import_mode", "gif")
                        .putBoolean("auto_live_photo_gif", true)
                        .apply()
                }
                if (prefs.getBoolean("trim_live_photo", true)) {
                    extractAndQueueLivePhotos(livePhotoUris, videoUris)
                } else {
                    thread {
                        autoConvertLivePhotosSync(livePhotoUris, intentMimeType)
                        if (videoUris.isNotEmpty()) {
                            activity.runOnUiThread {
                                enqueueAndStartVideos(videoUris.map { VideoJob(it, isLivePhoto = false) })
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.live_photo_import_as_normal) { _, _ ->
                if (applyNextCheckBox.isChecked) {
                    activity.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                        .putString("live_photo_import_mode", "static")
                        .putBoolean("auto_live_photo_gif", false)
                        .apply()
                }
                thread {
                    importNormalImagesSync(livePhotoUris, intentMimeType)
                    if (videoUris.isNotEmpty()) {
                        activity.runOnUiThread {
                            enqueueAndStartVideos(videoUris.map { VideoJob(it, isLivePhoto = false) })
                        }
                    }
                }
            }
            .setOnCancelListener {
                if (videoUris.isNotEmpty()) {
                    enqueueAndStartVideos(videoUris.map { VideoJob(it, isLivePhoto = false) })
                }
            }
            .create()
            .showMonetDialog(activity)
    }

    private fun extractAndQueueLivePhotos(livePhotoUris: List<Uri>, videoUris: List<Uri>) {
        val progressDialog = ProgressDialog.newInstance(activity.getString(R.string.importing_sticker))
        progressDialog.showSafe(activity.supportFragmentManager, "extract_live_photos")

        thread {
            val jobs = mutableListOf<VideoJob>()
            var fallbackImported = false
            var hasFailed = false

            for ((index, uri) in livePhotoUris.withIndex()) {
                val extracted = LivePhotoExtractor.extractVideoToTempFile(activity, uri)
                if (extracted != null) {
                    jobs.add(VideoJob(uri = Uri.fromFile(extracted), ownedTempFile = extracted, isLivePhoto = true))
                } else {
                    if (importStillImageSync(uri)) fallbackImported = true else hasFailed = true
                }
                activity.runOnUiThread { progressDialog.updateProgress((index + 1).toFloat() / livePhotoUris.size) }
            }

            for (vUri in videoUris) {
                jobs.add(VideoJob(uri = vUri, isLivePhoto = false))
            }

            activity.runOnUiThread {
                progressDialog.dismissSafe()
                if (fallbackImported) {
                    StickerRepository.refreshHome(activity) {
                        onStickerAdded?.invoke()
                    }
                }
                if (jobs.isNotEmpty()) {
                    enqueueAndStartVideos(jobs)
                } else if (hasFailed) {
                    ToastUtils.showToast(activity, activity.getString(R.string.failed))
                }
            }
        }
    }

    private fun enqueueAndStartVideos(jobs: List<VideoJob>) {
        if (jobs.isEmpty()) return
        val wasIdle = currentVideoJob == null && pendingVideoQueue.isEmpty()
        if (wasIdle) {
            queueTotalCount = jobs.size
            queueCurrentIndex = 0
        } else {
            queueTotalCount += jobs.size
        }
        jobs.forEach { pendingVideoQueue.addLast(it) }
        if (wasIdle) {
            launchNextInQueue()
        }
    }

    private fun launchNextInQueue() {
        if (activity.isFinishing || activity.isDestroyed) return
        if (pendingVideoQueue.isEmpty()) {
            currentVideoJob = null
            queueTotalCount = 0
            queueCurrentIndex = 0
            return
        }

        val job = pendingVideoQueue.removeFirst()
        queueCurrentIndex++
        val total = queueTotalCount
        val current = queueCurrentIndex
        val title = if (total > 1) {
            "${activity.getString(R.string.trim_video_title)} ($current/$total)"
        } else {
            activity.getString(R.string.trim_video_title)
        }

        if (job.ownedTempFile != null || isSeekableVideoUri(job.uri)) {
            launchVideoTrimmerUri(job, title)
            return
        }

        val progressDialog = ProgressDialog.newInstance(activity.getString(R.string.converting_video))
        progressDialog.showSafe(activity.supportFragmentManager, "prepare_video")
        thread {
            val tempVideoFile = prepareVideoFile(job.uri)
            activity.runOnUiThread {
                progressDialog.dismissSafe()
                if (tempVideoFile != null) {
                    launchVideoTrimmerUri(
                        job.copy(uri = Uri.fromFile(tempVideoFile), ownedTempFile = tempVideoFile),
                        title
                    )
                } else {
                    ToastUtils.showToast(activity, activity.getString(R.string.failed))
                    launchNextInQueue()
                }
            }
        }
    }

    private fun launchVideoTrimmerUri(job: VideoJob, title: String) {
        try {
            currentVideoJob = job
            val lang = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getString("lang", "system") ?: "system"
            val builder = TrimVideo.activity(job.uri.toString())
                .setTrimType(TrimType.FIXED_DURATION)
                .setFixedDuration(5L)
                .setTitle(title)
                .disableCompression()
                .setHideSeekBar(false)
            if (lang != "system") {
                builder.setLocal(lang)
            }
            // Hand the app's Material You (MonetCompat) palette to the trimmer so it matches every other screen.
            if (dhp.thl.tpl.ndv.ui.theme.ExpressiveThemeManager.isDynamicColorEnabled(activity)) {
                val pal = dhp.thl.tpl.ndv.ui.theme.ExpressiveThemeManager.resolvePalette(activity)
                builder.setPalette(
                    intArrayOf(
                        pal.primary, pal.onSurface, pal.onSurfaceVariant, pal.outlineVariant,
                        pal.surfaceContainerHigh, pal.surface, pal.surfaceContainer,
                        pal.secondaryContainer, pal.onSecondaryContainer
                    )
                )
            }
            builder.start(activity, videoTrimLauncherProvider())
        } catch (e: Exception) {
            e.printStackTrace()
            job.ownedTempFile?.takeIf { isOwnedTempFile(it) }?.delete()
            currentVideoJob = null
            ToastUtils.showToast(activity, activity.getString(R.string.failed))
            launchNextInQueue()
        }
    }

    fun handleVideoTrimResult(result: ActivityResult) {
        val job = currentVideoJob
        val inputTemp = job?.ownedTempFile
        currentVideoJob = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val data = result.data!!
            val trimmedPath = TrimVideo.getTrimmedVideoPath(data)
            val startMs = TrimVideo.getTrimStartMs(data).coerceAtLeast(0L)
            val endMs = TrimVideo.getTrimEndMs(data)
            val clipDurationMs = if (endMs > startMs) {
                (endMs - startMs).coerceIn(100L, VideoToGifConverter.MAX_VIDEO_STICKER_DURATION_MS)
            } else {
                VideoToGifConverter.MAX_VIDEO_STICKER_DURATION_MS
            }

            if (!trimmedPath.isNullOrEmpty()) {
                val resolvedUri: Uri
                val shouldDeleteResolved: Boolean

                when {
                    trimmedPath.startsWith("content://", ignoreCase = true) -> {
                        resolvedUri = Uri.parse(trimmedPath)
                        shouldDeleteResolved = false
                    }
                    trimmedPath.startsWith("file://", ignoreCase = true) -> {
                        val parsed = Uri.parse(trimmedPath)
                        val f = File(parsed.path ?: "")
                        resolvedUri = parsed
                        shouldDeleteResolved = isOwnedTempFile(f)
                    }
                    else -> {
                        val f = File(trimmedPath)
                        if (f.exists()) {
                            resolvedUri = Uri.fromFile(f)
                            shouldDeleteResolved = isOwnedTempFile(f)
                        } else if (inputTemp != null && inputTemp.exists()) {
                            resolvedUri = Uri.fromFile(inputTemp)
                            shouldDeleteResolved = true
                        } else {
                            resolvedUri = Uri.parse(trimmedPath)
                            shouldDeleteResolved = false
                        }
                    }
                }

                processVideoFile(
                    videoUri = resolvedUri,
                    startMs = startMs,
                    maxDurationMs = clipDurationMs,
                    isTempFile = shouldDeleteResolved,
                    extraCleanupFile = inputTemp,
                    onComplete = { launchNextInQueue() }
                )
            } else if (inputTemp != null && inputTemp.exists()) {
                processVideoFile(
                    videoUri = Uri.fromFile(inputTemp),
                    startMs = startMs,
                    maxDurationMs = clipDurationMs,
                    isTempFile = true,
                    onComplete = { launchNextInQueue() }
                )
            } else {
                inputTemp?.takeIf { isOwnedTempFile(it) }?.delete()
                ToastUtils.showToast(activity, activity.getString(R.string.failed))
                launchNextInQueue()
            }
        } else {
            // Cancelled: skip this item and continue with the next in queue
            inputTemp?.takeIf { isOwnedTempFile(it) }?.delete()
            launchNextInQueue()
        }
    }

    private fun processVideoFile(
        videoUri: Uri,
        startMs: Long = 0L,
        maxDurationMs: Long = VideoToGifConverter.MAX_VIDEO_STICKER_DURATION_MS,
        isTempFile: Boolean = false,
        extraCleanupFile: File? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val progressDialog = ProgressDialog.newInstance(activity.getString(R.string.converting_video))
        progressDialog.showSafe(activity.supportFragmentManager, "convert_video")

        thread {
            val destFile = File(activity.filesDir, "zsticker_${System.currentTimeMillis()}.gif")
            val success = VideoToGifConverter.convertVideoToGif(
                activity,
                videoUri,
                destFile,
                startMs = startMs,
                maxDurationMs = maxDurationMs,
                fps = 10
            ) { progress ->
                activity.runOnUiThread { progressDialog.updateProgress(progress) }
            }
            if (isTempFile && (videoUri.scheme == null || videoUri.scheme.equals("file", ignoreCase = true))) {
                try {
                    videoUri.path?.let { path ->
                        val f = File(path)
                        if (isOwnedTempFile(f)) f.delete()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            try {
                extraCleanupFile?.takeIf { isOwnedTempFile(it) }?.delete()
            } catch (e: Exception) {
                e.printStackTrace()
            }
            activity.runOnUiThread {
                progressDialog.dismissSafe()
                if (success) {
                    StickerRepository.refreshHome(activity) {
                        onStickerAdded?.invoke()
                    }
                    ToastUtils.showToast(activity, activity.getString(R.string.success))
                } else {
                    ToastUtils.showToast(activity, activity.getString(R.string.failed))
                }
                onComplete?.invoke()
            }
        }
    }
}
