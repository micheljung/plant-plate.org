package com.plantplate.outreach

import com.plantplate.support.Images
import java.awt.image.BufferedImage
import java.awt.image.DataBuffer
import java.awt.image.Raster
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [MenuPhoto.reencode] and [ExifOrientation]: accepted formats, the pixel cap, orientation, metadata. */
class MenuPhotoTest {
  private fun reencoded(bytes: ByteArray): BufferedImage {
    val out = assertNotNull(MenuPhoto.reencode(bytes))
    assertEquals(0xFF.toByte(), out[0])
    assertEquals(0xD8.toByte(), out[1])
    return Images.read(out)
  }

  @Test
  fun jpegAndPngAreAcceptedByTheirMagicBytesOnly() {
    reencoded(Images.jpeg())
    reencoded(Images.png())
    assertNull(MenuPhoto.reencode(Images.gif()), "GIF")
    assertNull(MenuPhoto.reencode("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()), "SVG")
    assertNull(MenuPhoto.reencode(ByteArray(0)))
    assertNull(MenuPhoto.reencode(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
    // Right magic bytes, broken content.
    assertNull(MenuPhoto.reencode(Images.jpeg().copyOf(200)), "truncated JPEG")
    assertNull(MenuPhoto.reencode(Images.png().copyOf(40)), "truncated PNG")
  }

  @Test
  fun aPhotoAboveTwentyFourMegapixelsIsRefusedFromItsHeader() {
    // 6000 x 5000 = 30 MP: refused before any pixel data (the file has none).
    assertNull(MenuPhoto.reencode(Images.pngHeader(6000, 5000)))
    assertNull(MenuPhoto.reencode(Images.pngHeader(0, 10)))
  }

  /** A 24000000 x 1 16-bit RGBA PNG of a few bytes is within the pixel cap but its one row would fill the heap. */
  @Test
  fun anEdgeAboveTheSourceLimitIsRefusedFromItsHeader() {
    val bomb = Images.pngHeader(24_000_000, 1, bitDepth = 16, colorType = 6, idat = true)
    assertTrue(bomb.size < 100, "${bomb.size} bytes")
    assertNull(MenuPhoto.reencode(bomb))
    assertNull(MenuPhoto.reencode(Images.pngHeader(1, 24_000_000, bitDepth = 16, colorType = 6, idat = true)))
    assertNull(MenuPhoto.reencode(Images.pngHeader(12_001, 10)))
  }

  @Test
  fun aJpegWithTooManyScansIsRefusedBeforeDecoding() {
    assertTrue(JpegCheck.acceptable(Images.jpegStructure(0xC2, 100, 100, scans = JpegCheck.MAX_SCANS)))
    assertFalse(JpegCheck.acceptable(Images.jpegStructure(0xC2, 100, 100, scans = JpegCheck.MAX_SCANS + 1)))
    assertNull(MenuPhoto.reencode(Images.jpegStructure(0xC2, 100, 100, scans = 10_000)))
  }

  @Test
  fun aProgressiveJpegAboveTheSampleBudgetIsRefusedBeforeDecoding() {
    // 6000 x 4000 x 3 = 72 M samples: refused when progressive, the structure check passes an interleaved baseline one.
    assertFalse(JpegCheck.acceptable(Images.jpegStructure(0xC2, 6000, 4000)))
    assertNull(MenuPhoto.reencode(Images.jpegStructure(0xC2, 6000, 4000)))
    assertTrue(JpegCheck.acceptable(Images.jpegStructure(0xC0, 6000, 4000)))
    // 4000 x 3000 x 3 = 36 M: at the budget, accepted; one grey component needs a third.
    assertTrue(JpegCheck.acceptable(Images.jpegStructure(0xC2, 4000, 3000)))
    assertTrue(JpegCheck.acceptable(Images.jpegStructure(0xC2, 6000, 4000, components = 1)))
    // A malformed segment length.
    assertFalse(JpegCheck.acceptable(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 1)))
  }

  /** A sequential JPEG in several scans (the first with fewer components than the frame) buffers all coefficients too. */
  @Test
  fun aMultiScanSequentialJpegAboveTheSampleBudgetIsRefused() {
    assertFalse(JpegCheck.acceptable(Images.jpegStructure(0xC0, 6000, 4000, scans = 3, scanComponents = 1)))
    assertFalse(JpegCheck.acceptable(Images.jpegStructure(0xC1, 6000, 4000, scans = 3, scanComponents = 1)))
    assertTrue(JpegCheck.acceptable(Images.jpegStructure(0xC0, 4000, 3000, scans = 3, scanComponents = 1)))
    assertTrue(JpegCheck.acceptable(Images.jpegStructure(0xC0, 6000, 4000, scans = 1, scanComponents = 3)))
  }

  private val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
  private val eoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

  /** Bytes after SOI of [jpeg]. */
  private fun afterSoi(jpeg: ByteArray) = jpeg.copyOfRange(2, jpeg.size)

  /** A whole image after an empty or tables-only first image: the check must not stop at the first EOI. */
  @Test
  fun anImageBehindAFirstEoiIsRefused() {
    val tooManyScans = Images.jpegStructure(0xC2, 100, 100, scans = 500)
    val real = Images.jpeg()
    for (hidden in listOf(tooManyScans, real)) {
      assertNull(JpegCheck.inspect(soi + eoi + hidden), "empty first image")
      val dqt = byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0, 67, 0) + ByteArray(64) { 1 }
      assertNull(JpegCheck.inspect(soi + dqt + eoi + hidden), "tables-only first image")
      assertNull(MenuPhoto.reencode(soi + eoi + hidden))
    }
    // EOI, or the end, is accepted only after a frame and a scan.
    assertNull(JpegCheck.inspect(soi + Images.jpegFrame(0xC0, 10, 10) + eoi))
    assertNull(JpegCheck.inspect(soi + Images.jpegFrame(0xC0, 10, 10)))
    assertNull(JpegCheck.inspect(soi))
  }

  /** A pseudo-segment (FF 00 ...) that libjpeg skips while resyncing must not make the check skip the real segments. */
  @Test
  fun aPseudoSegmentBeforeTheFrameIsRefused() {
    val hidden = afterSoi(Images.jpegStructure(0xC2, 100, 100, scans = 500))
    assertNull(JpegCheck.inspect(soi + byteArrayOf(0xFF.toByte(), 0, 0x7F, 0) + hidden))
    assertNull(MenuPhoto.reencode(soi + byteArrayOf(0xFF.toByte(), 0, 0x7F, 0) + afterSoi(Images.jpeg())))
    // Stray bytes between segments, too.
    assertNull(JpegCheck.inspect(soi + byteArrayOf(0x12, 0x34) + afterSoi(Images.jpeg())))
  }

  @Test
  fun onlyAllowlistedSegmentsInTheirOrderAreAccepted() {
    val frame = Images.jpegFrame(0xC0, 10, 10)
    val scan = Images.jpegScan(3)
    fun marker(m: Int) = byteArrayOf(0xFF.toByte(), m.toByte())
    assertTrue(JpegCheck.acceptable(soi + frame + scan + eoi))
    // Fill bytes before a marker and trailing data after EOI are fine.
    assertTrue(JpegCheck.acceptable(soi + byteArrayOf(0xFF.toByte()) + frame + scan + eoi + "junk".toByteArray()))
    assertNull(JpegCheck.inspect(soi + soi + frame + scan + eoi), "a second SOI")
    assertNull(JpegCheck.inspect(soi + frame + frame + scan + eoi), "two frames")
    assertNull(JpegCheck.inspect(soi + frame + scan + Images.jpegFrame(0xC2, 4000, 3000) + scan + eoi), "a frame after a scan")
    assertNull(JpegCheck.inspect(soi + scan + frame + scan + eoi), "a scan before the frame")
    assertNull(JpegCheck.inspect(soi + marker(0xD0) + frame + scan + eoi), "a restart marker between segments")
    assertNull(JpegCheck.inspect(soi + marker(0x01) + frame + scan + eoi), "TEM")
    for (sof in listOf(0xC3, 0xC5, 0xC9, 0xCB)) assertNull(JpegCheck.inspect(soi + Images.jpegFrame(sof, 10, 10) + scan + eoi), "SOF $sof")
    assertNull(JpegCheck.inspect(soi + byteArrayOf(0xFF.toByte(), 0xDC.toByte(), 0, 4, 0, 10) + frame + scan + eoi), "DNL")
    assertNull(JpegCheck.inspect(soi + Images.jpegFrame(0xC0, 10, 0) + scan + eoi), "height 0 (DNL)")
    assertNull(JpegCheck.inspect(soi + byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x10, 0) + frame), "a length past the end before any scan")
    assertNull(JpegCheck.inspect(soi + frame + Images.jpegScan(4) + eoi), "a scan with more components than the frame")
    // A file truncated inside a later segment, after its first scan, is left to the decoder.
    assertTrue(JpegCheck.acceptable(soi + frame + scan + byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x10, 0)))
  }

  /** A phone photo with an EXIF thumbnail (a whole JPEG inside APP1) and trailing data after EOI passes, baseline and progressive. */
  @Test
  fun aPhoneJpegWithThumbnailAndTrailerPasses() {
    for (photo in listOf(Images.jpeg(Images.halves(400, 300)), Images.progressiveJpeg(Images.halves(400, 300)))) {
      val phone = Images.withThumbnailAndTrailer(photo)
      val frame = assertNotNull(JpegCheck.inspect(phone))
      assertEquals(400 to 300, frame.width to frame.height)
      assertEquals(400 to 300, reencoded(phone).let { it.width to it.height })
    }
  }

  /** A real progressive 4:2:0 photo of a 12-megapixel phone (4000 x 3000) is within the budget and re-encoded. */
  @Test
  fun aProgressivePhoneSizedPhotoPasses() {
    val photo = Images.progressiveJpeg(Images.halves(4000, 3000))
    assertTrue(JpegCheck.acceptable(photo))
    val out = reencoded(photo)
    assertEquals(2000 to 1500, out.width to out.height)
    assertTrue(Images.isRed(out, 10, 10) && !Images.isRed(out, out.width - 10, 10))
    // The JDK writer's own progressive files stay well below the scan limit, as do its baseline ones.
    assertTrue(JpegCheck.acceptable(Images.jpeg()) && JpegCheck.acceptable(Images.withExif(Images.jpeg(), 6)))
  }

  @Test
  fun aLargePhotoIsSubsampledBelowTheMaximumEdge() {
    val out = reencoded(Images.png(Images.halves(4100, 60)))
    assertTrue(out.width <= MenuPhoto.MAX_EDGE, "width ${out.width}")
    assertEquals(1367, out.width)
    assertTrue(Images.isRed(out, 10, 10) && !Images.isRed(out, out.width - 10, 10))
  }

  @Test
  fun theExifOrientationIsApplied() {
    val source = Images.jpeg(Images.halves(40, 20))
    // Upright: left red, right blue.
    reencoded(Images.withExif(source, 1)).let { assertEquals(40 to 20, it.width to it.height); assertTrue(Images.isRed(it, 5, 10) && !Images.isRed(it, 35, 10)) }
    // 180 degrees: left blue, right red.
    reencoded(Images.withExif(source, 3)).let { assertEquals(40 to 20, it.width to it.height); assertTrue(!Images.isRed(it, 5, 10) && Images.isRed(it, 35, 10)) }
    // 90 degrees clockwise: the left half is now on top.
    reencoded(Images.withExif(source, 6)).let { assertEquals(20 to 40, it.width to it.height); assertTrue(Images.isRed(it, 10, 5) && !Images.isRed(it, 10, 35)) }
    // 90 degrees counter-clockwise: the left half is now at the bottom.
    reencoded(Images.withExif(source, 8)).let { assertEquals(20 to 40, it.width to it.height); assertTrue(!Images.isRed(it, 10, 5) && Images.isRed(it, 10, 35)) }
  }

  @Test
  fun noMetadataSurvives() {
    val out = assertNotNull(MenuPhoto.reencode(Images.withExif(Images.jpeg(), 6, description = "zq9sentinel GPS Jana")))
    val text = String(out, Charsets.ISO_8859_1)
    assertFalse("zq9sentinel" in text)
    assertFalse("Exif" in text)
    assertEquals(1, ExifOrientation.read(out), "no orientation tag left")
  }

  @Test
  fun transparencyIsFlattenedOnWhite() {
    val clear = BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB)
    val out = reencoded(Images.png(clear))
    val rgb = out.getRGB(5, 5)
    for (shift in listOf(16, 8, 0)) assertTrue(((rgb shr shift) and 0xFF) > 240, Integer.toHexString(rgb))
  }

  @Test
  fun aCmykJpegIsInvalid() {
    val raster = Raster.createInterleavedRaster(DataBuffer.TYPE_BYTE, 16, 16, 4, null)
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val out = ByteArrayOutputStream()
    MemoryCacheImageOutputStream(out).use { stream ->
      writer.output = stream
      writer.write(null, IIOImage(raster, null, null), writer.defaultWriteParam)
    }
    writer.dispose()
    assertNull(MenuPhoto.reencode(out.toByteArray()))
  }

  /** ImageIO's disk cache stays unused even where it is switched on: nothing is written to the cache directory. */
  @Test
  fun nothingIsWrittenToDisk() {
    val dir = Files.createTempDirectory("plant-plate-imageio").toFile()
    val useCache = ImageIO.getUseCache()
    val cacheDir = ImageIO.getCacheDirectory()
    try {
      ImageIO.setUseCache(true)
      ImageIO.setCacheDirectory(dir)
      reencoded(Images.withExif(Images.jpeg(), 6))
      reencoded(Images.png())
      assertEquals(emptyList(), dir.listFiles()?.map { it.name }.orEmpty())
    } finally {
      ImageIO.setUseCache(useCache)
      ImageIO.setCacheDirectory(cacheDir)
      dir.deleteRecursively()
    }
  }

  @Test
  fun theExifParserReadsOnlyWellFormedOrientationTags() {
    val jpeg = Images.jpeg()
    for (o in 1..8) assertEquals(o, ExifOrientation.read(Images.withExif(jpeg, o)))
    assertEquals(1, ExifOrientation.read(jpeg), "no APP1")
    assertEquals(1, ExifOrientation.read(Images.withExif(jpeg, 9)), "out of range")
    assertEquals(1, ExifOrientation.read(Images.withExif(jpeg, 0)))
    assertEquals(1, ExifOrientation.read(Images.png()))
    assertEquals(1, ExifOrientation.read(ByteArray(0)))
  }

  /** Truncated and mutated EXIF segments never throw and never yield a value outside 1..8. */
  @Test
  fun theExifParserSurvivesFuzzing() {
    val valid = Images.withExif(Images.jpeg(), 6, description = "zq9")
    for (n in 0..valid.size) assertTrue(ExifOrientation.read(valid.copyOf(n)) in 1..8, "truncated at $n")
    val random = Random(7)
    repeat(20_000) {
      val bytes = valid.copyOf()
      repeat(1 + random.nextInt(8)) {
        // Mutate mostly inside the APP1 segment (the first ~80 bytes).
        val at = if (random.nextInt(4) == 0) random.nextInt(bytes.size) else random.nextInt(minOf(80, bytes.size))
        bytes[at] = random.nextInt(256).toByte()
      }
      assertTrue(ExifOrientation.read(bytes) in 1..8)
    }
    repeat(2_000) { assertTrue(ExifOrientation.read(Random(it).nextBytes(random.nextInt(0, 200))) in 1..8) }
  }
}
