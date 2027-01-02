package com.plantplate.support

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO

/** Test images for the menu photo: generated in memory, never read from disk. */
object Images {
  /** A [w] x [h] picture: the left half red, the right half blue (so a rotation is visible). */
  fun halves(w: Int, h: Int, type: Int = BufferedImage.TYPE_INT_RGB): BufferedImage {
    val img = BufferedImage(w, h, type)
    val g = img.createGraphics()
    g.color = Color.RED
    g.fillRect(0, 0, w / 2, h)
    g.color = Color.BLUE
    g.fillRect(w / 2, 0, w - w / 2, h)
    g.dispose()
    return img
  }

  fun jpeg(img: BufferedImage = halves(40, 20)): ByteArray =
    ByteArrayOutputStream().also { check(ImageIO.write(img, "jpeg", it)) }.toByteArray()

  fun png(img: BufferedImage = halves(40, 20)): ByteArray =
    ByteArrayOutputStream().also { check(ImageIO.write(img, "png", it)) }.toByteArray()

  /**
   * [jpeg] with an EXIF APP1 segment right after SOI: IFD0 with Orientation [orientation] (SHORT) and,
   * when given, an ImageDescription [description] (ASCII), big-endian ("MM").
   */
  fun withExif(jpeg: ByteArray, orientation: Int, description: String? = null): ByteArray {
    val entries = if (description == null) 1 else 2
    val ifdSize = 2 + 12 * entries + 4
    val descBytes = description?.let { it.toByteArray(Charsets.US_ASCII) + 0 } ?: ByteArray(0)
    val tiff = ByteArrayOutputStream()
    fun u16(v: Int) = tiff.write(byteArrayOf((v shr 8).toByte(), v.toByte()))
    fun u32(v: Int) = tiff.write(byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
    tiff.write("MM".toByteArray()); u16(42); u32(8)
    u16(entries)
    if (description != null) {
      // 0x010E ImageDescription, ASCII, its bytes after the IFD.
      u16(0x010E); u16(2); u32(descBytes.size); u32(8 + ifdSize)
    }
    u16(0x0112); u16(3); u32(1); u16(orientation); u16(0)
    u32(0)
    tiff.write(descBytes)
    val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff.toByteArray()
    val length = payload.size + 2
    val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + payload
    return jpeg.copyOfRange(0, 2) + app1 + jpeg.copyOfRange(2, jpeg.size)
  }

  /**
   * The signature and a valid IHDR of a [w] x [h] PNG (by default 8-bit RGB), plus, with [idat], one IDAT
   * chunk of a few zlib bytes; no real pixel data.
   */
  fun pngHeader(w: Int, h: Int, bitDepth: Int = 8, colorType: Int = 2, idat: Boolean = false): ByteArray {
    val ihdr = ByteArrayOutputStream()
    fun u32(out: ByteArrayOutputStream, v: Int) = out.write(byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
    u32(ihdr, w); u32(ihdr, h); ihdr.write(byteArrayOf(bitDepth.toByte(), colorType.toByte(), 0, 0, 0))
    val type = "IHDR".toByteArray()
    val crc = CRC32().apply { update(type); update(ihdr.toByteArray()) }.value.toInt()
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    u32(out, 13); out.write(type); out.write(ihdr.toByteArray()); u32(out, crc)
    if (idat) {
      val data = java.util.zip.Deflater().run { setInput(ByteArray(64)); finish(); ByteArray(64).let { it.copyOf(deflate(it)) } }
      val idatType = "IDAT".toByteArray()
      u32(out, data.size); out.write(idatType); out.write(data)
      u32(out, CRC32().apply { update(idatType); update(data) }.value.toInt())
    }
    return out.toByteArray()
  }

  /** A progressive JPEG of [img] (the JDK writer's default 4:2:0 chroma subsampling). */
  fun progressiveJpeg(img: BufferedImage): ByteArray {
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val out = ByteArrayOutputStream()
    javax.imageio.stream.MemoryCacheImageOutputStream(out).use { stream ->
      writer.output = stream
      val param = writer.defaultWriteParam.apply { progressiveMode = javax.imageio.ImageWriteParam.MODE_DEFAULT }
      writer.write(null, javax.imageio.IIOImage(img, null, null), param)
    }
    writer.dispose()
    return out.toByteArray()
  }

  /**
   * A synthetic JPEG: SOI, a frame header [sof] (0xC0 baseline, 0xC2 progressive) of [w] x [h] with
   * [components], then [scans] minimal SOS segments over [scanComponents] components (by default all of
   * them, one interleaved scan) each followed by one byte of entropy data, then EOI. It holds no decodable
   * picture: only the structure checks see it.
   */
  fun jpegStructure(sof: Int, w: Int, h: Int, components: Int = 3, scans: Int = 1, scanComponents: Int = components): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    out.write(jpegFrame(sof, w, h, components))
    repeat(scans) { out.write(jpegScan(scanComponents)) }
    out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
  }

  /** A frame header segment (SOF) of [w] x [h] with [components]. */
  fun jpegFrame(sof: Int, w: Int, h: Int, components: Int = 3): ByteArray {
    val out = ByteArrayOutputStream()
    val frame = 8 + 3 * components
    out.write(byteArrayOf(0xFF.toByte(), sof.toByte(), (frame shr 8).toByte(), frame.toByte(), 8, (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(), components.toByte()))
    repeat(components) { out.write(byteArrayOf((it + 1).toByte(), 0x11, 0)) }
    return out.toByteArray()
  }

  /** A start-of-scan segment over [components] components and one byte of entropy data. */
  fun jpegScan(components: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val length = 6 + 2 * components
    out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), (length shr 8).toByte(), length.toByte(), components.toByte()))
    repeat(components) { out.write(byteArrayOf((it + 1).toByte(), 0)) }
    out.write(byteArrayOf(0, 0x3F, 0, 0x12))
    return out.toByteArray()
  }

  /**
   * A phone-style JPEG: [jpeg] with an EXIF APP1 segment (orientation 1) that embeds a whole JPEG
   * thumbnail (its own SOI ... EOI) after the IFD, and trailing bytes after the EOI.
   */
  fun withThumbnailAndTrailer(jpeg: ByteArray): ByteArray {
    val thumbnail = jpeg(halves(16, 8))
    val tiff = ByteArrayOutputStream()
    fun u16(v: Int) = tiff.write(byteArrayOf((v shr 8).toByte(), v.toByte()))
    fun u32(v: Int) = tiff.write(byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
    tiff.write("MM".toByteArray()); u16(42); u32(8)
    u16(1); u16(0x0112); u16(3); u32(1); u16(1); u16(0); u32(0)
    tiff.write(thumbnail)
    val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff.toByteArray()
    val length = payload.size + 2
    val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + payload
    return jpeg.copyOfRange(0, 2) + app1 + jpeg.copyOfRange(2, jpeg.size) + "TRAILER\u0000\u00ff\u00d8".toByteArray(Charsets.ISO_8859_1)
  }

  /** A minimal GIF (magic bytes `GIF89a`). */
  fun gif(): ByteArray = ByteArrayOutputStream().also { check(ImageIO.write(halves(4, 4), "gif", it)) }.toByteArray()

  fun read(bytes: ByteArray): BufferedImage = checkNotNull(ImageIO.read(ByteArrayInputStream(bytes)))

  /** Whether the pixel at ([x], [y]) is mostly red (true) or mostly blue (false). */
  fun isRed(img: BufferedImage, x: Int, y: Int): Boolean {
    val c = Color(img.getRGB(x, y))
    return c.red > c.blue
  }
}
