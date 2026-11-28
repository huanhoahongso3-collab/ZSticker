package dhp.thl.tpl.ndv.domain

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class LivePhotoExtractorTest {

    private fun makeMp4Box(brand: String = "isom", payloadSize: Int = 256): ByteArray {
        val total = 24 + payloadSize
        val bytes = ByteArray(total)
        // ftyp box size = 24
        bytes[0] = 0
        bytes[1] = 0
        bytes[2] = 0
        bytes[3] = 24
        "ftyp".toByteArray(Charsets.US_ASCII).copyInto(bytes, 4)
        brand.toByteArray(Charsets.US_ASCII).copyInto(bytes, 8)
        "mdat".toByteArray(Charsets.US_ASCII).copyInto(bytes, 28)
        return bytes
    }

    @Test
    fun normalJpegReturnsMinusOne() {
        val jpeg = ByteArray(2048) { 0x11 }
        jpeg[0] = 0xFF.toByte()
        jpeg[1] = 0xD8.toByte()
        jpeg[jpeg.size - 2] = 0xFF.toByte()
        jpeg[jpeg.size - 1] = 0xD9.toByte()

        val offset = LivePhotoExtractor.findEmbeddedVideoOffset(
            openStream = { ByteArrayInputStream(jpeg) },
            totalSize = jpeg.size.toLong()
        )
        assertEquals(-1L, offset)
    }

    @Test
    fun heicWithoutEmbeddedVideoReturnsMinusOne() {
        val heic = ByteArray(4096) { 0x22 }
        heic[3] = 24
        "ftyp".toByteArray(Charsets.US_ASCII).copyInto(heic, 4)
        "heic".toByteArray(Charsets.US_ASCII).copyInto(heic, 8)

        val offset = LivePhotoExtractor.findEmbeddedVideoOffset(
            openStream = { ByteArrayInputStream(heic) },
            totalSize = heic.size.toLong()
        )
        assertEquals(-1L, offset)
    }

    @Test
    fun containerDirectoryMotionPhotoResolvesExactOffset() {
        val mp4 = makeMp4Box("mp42")
        val xmp = """<x:xmpmeta><rdf:Description><Container:Directory><rdf:Seq>
            <rdf:li Container:Item="" Item:Semantic="Primary" Item:Length="0"/>
            <rdf:li Container:Item="" Item:Semantic="MotionPhoto" Item:Length="${mp4.size}"/>
            </rdf:Seq></Container:Directory></rdf:Description></x:xmpmeta>""".toByteArray(Charsets.US_ASCII)

        val jpegBody = ByteArray(2048) { 0x33 }
        jpegBody[0] = 0xFF.toByte()
        jpegBody[1] = 0xD8.toByte()
        xmp.copyInto(jpegBody, 16)

        val full = jpegBody + mp4
        val offset = LivePhotoExtractor.findEmbeddedVideoOffset(
            openStream = { ByteArrayInputStream(full) },
            totalSize = full.size.toLong()
        )
        assertEquals(jpegBody.size.toLong(), offset)
    }

    @Test
    fun microVideoOffsetResolvesExactOffset() {
        val mp4 = makeMp4Box("isom")
        val xmp = """<x:xmpmeta GCamera:MicroVideo="1" GCamera:MicroVideoOffset="${mp4.size}"/>"""
            .toByteArray(Charsets.US_ASCII)

        val jpegBody = ByteArray(2048) { 0x44 }
        jpegBody[0] = 0xFF.toByte()
        jpegBody[1] = 0xD8.toByte()
        xmp.copyInto(jpegBody, 16)

        val full = jpegBody + mp4
        val offset = LivePhotoExtractor.findEmbeddedVideoOffset(
            openStream = { ByteArrayInputStream(full) },
            totalSize = full.size.toLong()
        )
        assertEquals(jpegBody.size.toLong(), offset)
    }

    @Test
    fun samsungMotionPhotoDataMarkerResolvesExactOffset() {
        val mp4 = makeMp4Box("mp42")
        val marker = "MotionPhoto_Data".toByteArray(Charsets.US_ASCII)
        val jpegBody = ByteArray(2048) { 0x55 }
        val full = jpegBody + marker + mp4

        val offset = LivePhotoExtractor.findEmbeddedVideoOffset(
            openStream = { ByteArrayInputStream(full) },
            totalSize = full.size.toLong()
        )
        assertEquals((jpegBody.size + marker.size).toLong(), offset)
    }

    @Test
    fun structuralFtypFallbackResolvesOffsetWithoutXmp() {
        val mp4 = makeMp4Box("isom")
        val jpegBody = ByteArray(2048) { 0x66 }
        jpegBody[0] = 0xFF.toByte()
        jpegBody[1] = 0xD8.toByte()
        val full = jpegBody + mp4

        val offset = LivePhotoExtractor.findEmbeddedVideoOffset(
            openStream = { ByteArrayInputStream(full) },
            totalSize = -1L
        )
        assertEquals(jpegBody.size.toLong(), offset)
    }
}
