package dhp.thl.tpl.ndv.domain

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Detects Android Motion Photos / Live Photos (Google Camera, Samsung Motion Photo,
 * Container:Directory XMP, and appended-MP4 variants) and extracts the embedded MP4
 * clip into a temporary file for trimming or direct GIF conversion.
 */
object LivePhotoExtractor {

    private const val HEADER_SCAN_BYTES = 256 * 1024
    private const val CHUNK_SIZE = 64 * 1024
    private const val CHUNK_OVERLAP = 64

    private val SAMSUNG_MARKER = "MotionPhoto_Data".toByteArray(Charsets.US_ASCII)
    private val FTYP_BYTES = "ftyp".toByteArray(Charsets.US_ASCII)
    private val VIDEO_BRANDS = setOf(
        "isom", "iso2", "iso5", "iso6",
        "mp41", "mp42", "avc1", "hvc1",
        "M4V ", "qt  ", "3gp4", "3gp5", "3gp6"
    )

    /**
     * Returns true if [uri] is a live/motion photo (via MediaStore flag, XMP metadata,
     * Samsung MotionPhoto_Data marker, or appended MP4 container).
     */
    fun isLivePhoto(context: Context, uri: Uri): Boolean {
        if (checkMediaStoreMotionPhoto(context, uri)) return true
        val totalSize = queryUriSize(context, uri)
        val offset = findEmbeddedVideoOffset(
            openStream = { openStream(context, uri) },
            totalSize = totalSize
        )
        return offset > 0L
    }

    /**
     * Extracts the embedded MP4 video from a live photo [uri] into a temp file in [context.cacheDir].
     * Returns the extracted file, or null if no embedded video was found or extraction failed.
     */
    fun extractVideoToTempFile(context: Context, uri: Uri): File? {
        val totalSize = queryUriSize(context, uri)
        val offset = findEmbeddedVideoOffset(
            openStream = { openStream(context, uri) },
            totalSize = totalSize
        )
        if (offset <= 0L) return null

        val tempFile = File(context.cacheDir, "live_photo_${System.currentTimeMillis()}_${System.nanoTime() and 0xFFFF}.mp4")
        return try {
            openStream(context, uri)?.use { input ->
                if (!skipFully(input, offset)) {
                    tempFile.delete()
                    return null
                }
                BufferedOutputStream(FileOutputStream(tempFile), CHUNK_SIZE).use { out ->
                    input.copyTo(out, bufferSize = CHUNK_SIZE)
                }
            } ?: run {
                tempFile.delete()
                return null
            }

            if (tempFile.exists() && tempFile.length() > 128L) {
                tempFile
            } else {
                tempFile.delete()
                null
            }
        } catch (e: Exception) {
            e.printStackTrace()
            tempFile.delete()
            null
        }
    }

    /**
     * Core offset resolver, also callable directly from unit tests with custom streams.
     */
    internal fun findEmbeddedVideoOffset(
        openStream: () -> InputStream?,
        totalSize: Long
    ): Long {
        // 1. Read header to check XMP metadata
        val header = readHeaderBytes(openStream, HEADER_SCAN_BYTES) ?: return -1L
        if (header.size < 16) return -1L

        val headerStr = String(header, Charsets.ISO_8859_1)
        val xmpOffset = parseXmpVideoOffset(headerStr, totalSize)
        if (xmpOffset > 0L && verifyFtypAtOffset(openStream, xmpOffset)) {
            return xmpOffset
        }

        // 2. Fallback: stream-scan for Samsung "MotionPhoto_Data" or appended MP4 "ftyp" box
        return scanStreamForVideoOffset(openStream)
    }

    internal fun parseXmpVideoOffset(headerStr: String, totalSize: Long): Long {
        if (totalSize <= 0L) return -1L

        // Check Container:Directory Item with Semantic="MotionPhoto" and Length="..."
        val itemLength = parseContainerMotionPhotoLength(headerStr)
        if (itemLength > 128L && itemLength < totalSize) {
            return totalSize - itemLength
        }

        // Check GCamera:MicroVideoOffset="..." or <GCamera:MicroVideoOffset>...</GCamera:MicroVideoOffset>
        val microVideoOffset = parseTagIntValue(headerStr, "GCamera:MicroVideoOffset")
            ?: parseTagIntValue(headerStr, "MicroVideoOffset")
        if (microVideoOffset != null && microVideoOffset > 128L && microVideoOffset < totalSize) {
            return totalSize - microVideoOffset
        }

        return -1L
    }

    private fun parseContainerMotionPhotoLength(xmp: String): Long {
        // Attribute form on <Container:Item .../> or <rdf:li .../>
        val itemTagRegex = Regex("<(?:Container:Item|rdf:li)[^>]*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (match in itemTagRegex.findAll(xmp)) {
            val tag = match.value
            if (tag.contains("MotionPhoto", ignoreCase = true)) {
                val lenMatch = Regex("""Item:Length\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE).find(tag)
                val len = lenMatch?.groupValues?.getOrNull(1)?.toLongOrNull()
                if (len != null && len > 0L) return len
            }
        }

        // Element form: <Item:Semantic>MotionPhoto</Item:Semantic> ... <Item:Length>12345</Item:Length>
        val blockRegex = Regex("<rdf:li[^>]*>(.*?)</rdf:li>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (match in blockRegex.findAll(xmp)) {
            val block = match.groupValues[1]
            if (Regex("""<Item:Semantic>\s*MotionPhoto\s*</Item:Semantic>""", RegexOption.IGNORE_CASE).containsMatchIn(block)) {
                val len = parseTagIntValue(block, "Item:Length")
                if (len != null && len > 0L) return len
            }
        }
        return -1L
    }

    private fun parseTagIntValue(text: String, tagName: String): Long? {
        val escaped = Regex.escape(tagName)
        val attrRegex = Regex("""$escaped\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE)
        attrRegex.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }

        val elemRegex = Regex("""<$escaped>\s*(\d+)\s*</$escaped>""", RegexOption.IGNORE_CASE)
        elemRegex.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }

        return null
    }

    private fun verifyFtypAtOffset(openStream: () -> InputStream?, offset: Long): Boolean {
        return try {
            openStream()?.use { input ->
                if (!skipFully(input, offset)) return false
                val boxHeader = ByteArray(12)
                var read = 0
                while (read < boxHeader.size) {
                    val n = input.read(boxHeader, read, boxHeader.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read < 12) return false
                isValidMp4FtypBox(boxHeader, 0)
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun scanStreamForVideoOffset(openStream: () -> InputStream?): Long {
        return try {
            openStream()?.use { input ->
                val buf = ByteArray(CHUNK_SIZE + CHUNK_OVERLAP)
                var carry = 0
                var filePos = 0L
                var lastFtypOffset = -1L

                while (true) {
                    val bytesRead = input.read(buf, carry, CHUNK_SIZE)
                    if (bytesRead <= 0) break
                    val totalInBuf = carry + bytesRead

                    // Check Samsung "MotionPhoto_Data" marker
                    val samsungIdx = indexOfBytes(buf, totalInBuf, SAMSUNG_MARKER)
                    if (samsungIdx >= 0) {
                        val candidate = filePos - carry + samsungIdx + SAMSUNG_MARKER.size
                        if (candidate > 128L) {
                            return candidate
                        }
                    }

                    // Scan for MP4 'ftyp' box after the outer file header (offset > 1024)
                    var searchIdx = 0
                    while (searchIdx <= totalInBuf - 12) {
                        val ftypIdx = indexOfBytes(buf, totalInBuf, FTYP_BYTES, startIndex = searchIdx)
                        if (ftypIdx < 0) break
                        val boxStartInBuf = ftypIdx - 4
                        if (boxStartInBuf >= 0 && boxStartInBuf + 12 <= totalInBuf) {
                            val absOffset = filePos - carry + boxStartInBuf
                            if (absOffset > 1024L && isValidMp4FtypBox(buf, boxStartInBuf)) {
                                lastFtypOffset = absOffset
                            }
                        }
                        searchIdx = ftypIdx + 4
                    }

                    filePos += bytesRead
                    val nextCarry = minOf(CHUNK_OVERLAP, totalInBuf)
                    System.arraycopy(buf, totalInBuf - nextCarry, buf, 0, nextCarry)
                    carry = nextCarry
                }

                lastFtypOffset
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun isValidMp4FtypBox(buf: ByteArray, boxStart: Int): Boolean {
        val boxSize = ((buf[boxStart].toInt() and 0xFF) shl 24) or
            ((buf[boxStart + 1].toInt() and 0xFF) shl 16) or
            ((buf[boxStart + 2].toInt() and 0xFF) shl 8) or
            (buf[boxStart + 3].toInt() and 0xFF)
        if (boxSize < 16 || boxSize > 256) return false

        if (buf[boxStart + 4] != FTYP_BYTES[0] ||
            buf[boxStart + 5] != FTYP_BYTES[1] ||
            buf[boxStart + 6] != FTYP_BYTES[2] ||
            buf[boxStart + 7] != FTYP_BYTES[3]
        ) return false

        val brand = String(buf, boxStart + 8, 4, Charsets.ISO_8859_1)
        return brand in VIDEO_BRANDS
    }

    private fun indexOfBytes(haystack: ByteArray, length: Int, needle: ByteArray, startIndex: Int = 0): Int {
        val limit = length - needle.size
        if (limit < startIndex) return -1
        for (i in startIndex..limit) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun readHeaderBytes(openStream: () -> InputStream?, maxBytes: Int): ByteArray? {
        return try {
            openStream()?.use { input ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf, total, maxBytes - total)
                    if (n <= 0) break
                    total += n
                }
                if (total == maxBytes) buf else buf.copyOf(total)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long): Boolean {
        var remaining = bytesToSkip
        val skipBuf = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                if (read <= 0) return false
                remaining -= read
            }
        }
        return true
    }

    private fun checkMediaStoreMotionPhoto(context: Context, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val col = "_special_format"
            context.contentResolver.query(uri, arrayOf(col), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(col)
                    if (idx >= 0) {
                        val format = cursor.getInt(idx)
                        // AOSP MediaStore: 2 = SPECIAL_FORMAT_MOTION_PHOTO, 3 = SPECIAL_FORMAT_MOTION_PHOTO_SHELL
                        return format == 2 || format == 3
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun queryUriSize(context: Context, uri: Uri): Long {
        try {
            if (uri.scheme == "file" || uri.scheme == null) {
                val f = File(uri.path ?: uri.toString())
                if (f.exists()) return f.length()
            }
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                if (pfd.statSize > 0L) return pfd.statSize
            }
        } catch (_: Exception) {}
        return -1L
    }

    private fun openStream(context: Context, uri: Uri): InputStream? {
        try {
            if (uri.scheme == "file" || uri.scheme == null) {
                val f = File(uri.path ?: uri.toString())
                if (f.exists()) return f.inputStream()
            }
        } catch (_: Exception) {}
        try {
            context.contentResolver.openInputStream(uri)?.let { return it }
        } catch (_: Exception) {}
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.createInputStream()?.let { return it }
        } catch (_: Exception) {}
        return null
    }
}
