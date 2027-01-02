package com.plantplate.outreach

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Color
import java.awt.color.ColorSpace
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A business's menu photo as proof (Upload). Only JPEG and PNG, recognised by their magic bytes (never
 * by file name or declared type). The dimensions come from the header alone; above [MAX_PIXELS], or
 * with an edge above [MAX_SOURCE_EDGE] (a decoder buffers whole rows), the photo is refused before any
 * pixel is decoded. A JPEG is first checked in one strict linear pass over its markers ([JpegCheck]):
 * an unexpected structure, more than [JpegCheck.MAX_SCANS] scans, or a file whose coefficients the
 * decoder must all keep (progressive, or sequential in several scans) above
 * [JpegCheck.MAX_BUFFERED_SAMPLES] samples is refused, and the decoder must report the checked frame size. The decode is subsampled so the longest edge lands at
 * most at [MAX_EDGE], the JPEG EXIF orientation is applied, transparency is flattened on white and the
 * result is re-encoded as a JPEG (quality 0.85) without any metadata, so nothing the camera or the
 * sender put into the file (location, names, comments) is stored. ImageIO works on in-memory streams
 * only: nothing is written to disk. CMYK and undecodable files are invalid.
 *
 * At most [PARALLELISM] decodes run at a time on their own threads; a caller that waits longer than
 * [PERMIT_WAIT] gets [Result.Busy]. Nothing here logs; a photo and its bytes never reach a log.
 */
object MenuPhoto {
  const val MAX_PIXELS = 24_000_000L
  const val MAX_SOURCE_EDGE = 12_000L
  const val MAX_EDGE = 2000
  private const val PARALLELISM = 2
  private const val QUALITY = 0.85f
  private val PERMIT_WAIT: Duration = 10.seconds

  private val permits = Semaphore(PARALLELISM)
  private val dispatcher = Dispatchers.IO.limitedParallelism(PARALLELISM)

  /** The outcome of [process]. [toString] never prints the bytes. */
  sealed interface Result {
    class Ok(val jpeg: ByteArray) : Result {
      override fun toString(): String = "Ok"
    }

    data object Invalid : Result

    data object Busy : Result
  }

  /** Validates and re-encodes [bytes] under the global permit; [Result.Busy] when no permit came within 10 s. */
  suspend fun process(bytes: ByteArray): Result = process(bytes, PERMIT_WAIT, ::reencode)

  /** [process] with a test seam: [work] runs under the permit instead of [reencode]. */
  internal suspend fun process(bytes: ByteArray, wait: Duration, work: (ByteArray) -> ByteArray?): Result {
    withTimeoutOrNull(wait) { permits.acquire() } ?: return Result.Busy
    try {
      return withContext(dispatcher) { work(bytes) }?.let { Result.Ok(it) } ?: Result.Invalid
    } finally {
      permits.release()
    }
  }

  private enum class Format(val reader: String) { Jpeg("jpeg"), Png("png") }

  private fun formatOf(b: ByteArray): Format? = when {
    b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> Format.Jpeg
    b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() -> Format.Png
    else -> null
  }

  /** The re-encoded JPEG, or null for anything that is not an acceptable JPEG or PNG. */
  internal fun reencode(bytes: ByteArray): ByteArray? {
    val format = formatOf(bytes) ?: return null
    val frame = if (format == Format.Jpeg) JpegCheck.inspect(bytes) ?: return null else null
    val reader = ImageIO.getImageReadersByFormatName(format.reader).asSequence().firstOrNull() ?: return null
    return try {
      val decoded = decode(reader, bytes, frame) ?: return null
      val orientation = if (format == Format.Jpeg) ExifOrientation.read(bytes) else 1
      encode(orient(decoded, orientation))
    } catch (e: Exception) {
      // Undecodable, truncated or unsupported (e.g. CMYK): invalid. Never logged.
      null
    } finally {
      reader.dispose()
    }
  }

  /** [frame]: the checked JPEG frame; the decoder must report the same size, or the file is refused. */
  private fun decode(reader: ImageReader, bytes: ByteArray, frame: JpegCheck.Frame?): BufferedImage? {
    MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
      reader.setInput(input, true, true)
      val width = reader.getWidth(0).toLong()
      val height = reader.getHeight(0).toLong()
      if (width <= 0 || height <= 0 || width > MAX_SOURCE_EDGE || height > MAX_SOURCE_EDGE || width * height > MAX_PIXELS) return null
      if (frame != null && (frame.width.toLong() != width || frame.height.toLong() != height)) return null
      // CMYK (and YCCK, read as CMYK) is refused: the JDK has no colour conversion for it.
      val type = reader.getRawImageType(0) ?: reader.getImageTypes(0).asSequence().firstOrNull() ?: return null
      if (type.colorModel.colorSpace.type == ColorSpace.TYPE_CMYK) return null
      val step = ((maxOf(width, height) + MAX_EDGE - 1) / MAX_EDGE).toInt().coerceAtLeast(1)
      val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
      return reader.read(0, param)
    }
  }

  /**
   * Draws [src] onto a white RGB canvas, applying the EXIF [orientation] (1 to 8; anything else is 1):
   * one copy that flattens transparency, normalises the colour model and turns the picture upright.
   */
  internal fun orient(src: BufferedImage, orientation: Int): BufferedImage {
    val w = src.width.toDouble()
    val h = src.height.toDouble()
    val o = if (orientation in 1..8) orientation else 1
    val swap = o >= 5
    // x' = m00 x + m01 y + m02, y' = m10 x + m11 y + m12 (AffineTransform(m00, m10, m01, m11, m02, m12)).
    val transform = when (o) {
      2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w, 0.0)
      3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w, h)
      4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h)
      5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
      6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h, 0.0)
      7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h, w)
      8 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w)
      else -> AffineTransform()
    }
    val out = BufferedImage(if (swap) src.height else src.width, if (swap) src.width else src.height, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
      g.color = Color.WHITE
      g.fillRect(0, 0, out.width, out.height)
      g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
      g.drawImage(src, transform, null)
    } finally {
      g.dispose()
    }
    return out
  }

  private fun encode(image: BufferedImage): ByteArray? {
    val writer = ImageIO.getImageWritersByFormatName("jpeg").asSequence().firstOrNull() ?: return null
    val out = ByteArrayOutputStream()
    try {
      MemoryCacheImageOutputStream(out).use { stream ->
        writer.output = stream
        val param = writer.defaultWriteParam.apply {
          compressionMode = ImageWriteParam.MODE_EXPLICIT
          compressionQuality = QUALITY
        }
        // No metadata: the writer adds only its own JFIF header.
        writer.write(null, IIOImage(image, null, null), param)
      }
    } finally {
      writer.dispose()
    }
    return out.toByteArray()
  }
}

/**
 * A JPEG's structure before decoding, in one strict linear pass, so that what is checked is what the
 * decoder decodes. After SOI only allowlisted segments may follow, each at a marker: APPn, COM, DQT,
 * DHT, DRI, exactly one frame header SOF0/SOF1/SOF2 (width and height above 0, one to four components,
 * a consistent length), then SOS (after the SOF, with a consistent length), after each of which the
 * entropy-coded data is skipped up to the next marker (0xFF not followed by 0x00, a restart marker or
 * fill). Anything else is refused: a byte other than 0xFF where a marker belongs, marker 0x00 (a
 * pseudo-segment libjpeg would skip while resyncing), a second SOI, a second SOF, a restart marker or
 * TEM between segments, any other SOF type or marker, and a segment length past the end of the data
 * before the first SOS. EOI, or the end of the data, is accepted only after a SOF and an SOS; what
 * follows the first EOI (trailing data) is never decoded as image 0. Refused as well: more than
 * [MAX_SCANS] scans, and width x height x components above [MAX_BUFFERED_SAMPLES] when the decoder must
 * buffer every coefficient: a progressive frame, or a sequential one whose first scan carries fewer
 * components than the frame (several scans). Returns the frame, or null. Never throws.
 */
internal object JpegCheck {
  const val MAX_SCANS = 64
  const val MAX_BUFFERED_SAMPLES = 36_000_000L

  /** The one frame header of an accepted JPEG. */
  data class Frame(val width: Int, val height: Int, val components: Int, val progressive: Boolean)

  fun acceptable(b: ByteArray): Boolean = inspect(b) != null

  private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

  private fun u16(b: ByteArray, i: Int): Int = (u8(b, i) shl 8) or u8(b, i + 1)

  private val plainSegments = (0xE0..0xEF).toSet() + setOf(0xFE, 0xDB, 0xC4, 0xDD)

  fun inspect(b: ByteArray): Frame? {
    val n = b.size
    if (n < 4 || u8(b, 0) != 0xFF || u8(b, 1) != 0xD8) return null
    var i = 2
    var frame: Frame? = null
    var scans = 0
    while (true) {
      if (i >= n) return frame.takeIf { scans > 0 }
      if (u8(b, i) != 0xFF) return null
      // Fill bytes before a marker.
      while (i + 1 < n && u8(b, i + 1) == 0xFF) i++
      if (i + 1 >= n) return frame.takeIf { scans > 0 }
      val marker = u8(b, i + 1)
      if (marker == 0xD9) return frame.takeIf { scans > 0 }
      if (marker != 0xDA && marker !in plainSegments && marker !in 0xC0..0xC2) return null
      if (i + 4 > n) return frame.takeIf { scans > 0 }
      val length = u16(b, i + 2)
      val end = i + 2 + length
      if (length < 2) return null
      if (end > n) return if (scans > 0) frame else null
      when (marker) {
        in 0xC0..0xC2 -> {
          if (frame != null || length < 8) return null
          val height = u16(b, i + 5)
          val width = u16(b, i + 7)
          val components = u8(b, i + 9)
          if (width == 0 || height == 0 || components !in 1..4 || length != 8 + 3 * components) return null
          frame = Frame(width, height, components, progressive = marker == 0xC2)
        }
        0xDA -> {
          val f = frame ?: return null
          if (length < 3) return null
          val scanComponents = u8(b, i + 4)
          if (scanComponents !in 1..f.components || length != 6 + 2 * scanComponents) return null
          if (++scans > MAX_SCANS) return null
          val buffered = f.progressive || (scans == 1 && scanComponents < f.components)
          if (buffered && f.width.toLong() * f.height * f.components > MAX_BUFFERED_SAMPLES) return null
          // Entropy-coded data: up to the next real marker.
          var j = end
          while (j + 1 < n) {
            if (u8(b, j) == 0xFF) {
              val next = u8(b, j + 1)
              if (next != 0x00 && next !in 0xD0..0xD7) break
            }
            j++
          }
          if (j + 1 >= n) return f
          i = j
          continue
        }
      }
      i = end
    }
  }
}

/**
 * Reads the EXIF Orientation tag (0x0112) of a JPEG: walks the marker segments up to the first scan
 * and parses the first `Exif` APP1 segment's IFD0. Every offset is bounds-checked; anything malformed
 * or absent is 1 (upright). Never throws.
 */
internal object ExifOrientation {
  fun read(b: ByteArray): Int = try {
    find(b)
  } catch (e: IndexOutOfBoundsException) {
    1
  }

  private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

  private fun find(b: ByteArray): Int {
    if (b.size < 4 || u8(b, 0) != 0xFF || u8(b, 1) != 0xD8) return 1
    var i = 2
    while (i + 4 <= b.size) {
      if (u8(b, i) != 0xFF) return 1
      val marker = u8(b, i + 1)
      // Fill bytes, standalone markers.
      if (marker == 0xFF) {
        i++
        continue
      }
      if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) {
        i += 2
        continue
      }
      if (marker == 0xDA || marker == 0xD9) return 1
      val length = (u8(b, i + 2) shl 8) or u8(b, i + 3)
      if (length < 2 || i + 2 + length > b.size) return 1
      val start = i + 4
      val end = i + 2 + length
      if (marker == 0xE1 && end - start >= 6 &&
        b[start] == 'E'.code.toByte() && b[start + 1] == 'x'.code.toByte() && b[start + 2] == 'i'.code.toByte() &&
        b[start + 3] == 'f'.code.toByte() && b[start + 4] == 0.toByte() && b[start + 5] == 0.toByte()
      ) {
        return tiff(b, start + 6, end)
      }
      i = end
    }
    return 1
  }

  /** IFD0 of the TIFF structure in `b[base until end]`. */
  private fun tiff(b: ByteArray, base: Int, end: Int): Int {
    if (end - base < 8) return 1
    val little = when {
      u8(b, base) == 0x49 && u8(b, base + 1) == 0x49 -> true
      u8(b, base) == 0x4D && u8(b, base + 1) == 0x4D -> false
      else -> return 1
    }
    fun u16(at: Int): Int {
      if (at < base || at + 2 > end) throw IndexOutOfBoundsException()
      return if (little) u8(b, at) or (u8(b, at + 1) shl 8) else (u8(b, at) shl 8) or u8(b, at + 1)
    }
    fun u32(at: Int): Long {
      if (at < base || at + 4 > end) throw IndexOutOfBoundsException()
      return if (little) {
        u8(b, at).toLong() or (u8(b, at + 1).toLong() shl 8) or (u8(b, at + 2).toLong() shl 16) or (u8(b, at + 3).toLong() shl 24)
      } else {
        (u8(b, at).toLong() shl 24) or (u8(b, at + 1).toLong() shl 16) or (u8(b, at + 2).toLong() shl 8) or u8(b, at + 3).toLong()
      }
    }
    if (u16(base + 2) != 42) return 1
    val ifd = u32(base + 4)
    if (ifd < 8 || ifd > end - base) return 1
    val ifdAt = base + ifd.toInt()
    val count = u16(ifdAt)
    for (k in 0 until count) {
      val entry = ifdAt + 2 + 12 * k
      if (entry + 12 > end) return 1
      if (u16(entry) == 0x0112) {
        // SHORT (3), count 1: the value sits in the first two bytes of the value field.
        if (u16(entry + 2) != 3 || u32(entry + 4) != 1L) return 1
        val value = u16(entry + 8)
        return if (value in 1..8) value else 1
      }
    }
    return 1
  }
}
