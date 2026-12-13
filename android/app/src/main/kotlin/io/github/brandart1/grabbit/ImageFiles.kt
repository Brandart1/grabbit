package io.github.brandart1.grabbit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import java.io.File

/**
 * Saving the pictures of an Instagram post as JPG, PNG or WebP. Pure decisions in
 * [ImageFiles] (JVM-tested), the Bitmap work in [ImageConverter].
 *
 * - JPG: the original file, byte for byte (no re-encode); only a picture that is not a
 *   JPEG (Instagram serves JPEG, but could send WebP/HEIF) is re-encoded, quality 95.
 * - PNG: lossless, from the decoded picture.
 * - WebP: lossy at quality 90 (WEBP_LOSSY on Android 11+, WEBP below). Lossless WebP of
 *   an already lossy JPEG would be several times the JPEG's size for no visible gain;
 *   q90 keeps it visually the same and usually smaller than the JPEG. A picture that
 *   already is WebP is kept as is.
 * Converted pictures have the EXIF orientation applied to the pixels (they carry no
 * EXIF afterwards); the kept JPEG keeps its EXIF, which viewers apply.
 */
object ImageFiles {
    enum class Kind { JPEG, PNG, WEBP, HEIF, GIF, UNKNOWN }

    /** The container of a picture from its first bytes. */
    fun sniff(head: ByteArray): Kind {
        fun at(i: Int) = if (i < head.size) head[i].toInt() and 0xff else -1
        fun ascii(from: Int, s: String) = s.indices.all { at(from + it) == s[it].code }
        return when {
            at(0) == 0xff && at(1) == 0xd8 && at(2) == 0xff -> Kind.JPEG
            at(0) == 0x89 && ascii(1, "PNG") -> Kind.PNG
            ascii(0, "RIFF") && ascii(8, "WEBP") -> Kind.WEBP
            ascii(4, "ftyp") && (ascii(8, "heic") || ascii(8, "heix") || ascii(8, "mif1") ||
                ascii(8, "avif") || ascii(8, "hevc") || ascii(8, "msf1")) -> Kind.HEIF
            ascii(0, "GIF8") -> Kind.GIF
            else -> Kind.UNKNOWN
        }
    }

    fun extension(format: String) = when (format) {
        "png" -> "png"
        "webp" -> "webp"
        else -> "jpg"
    }

    /** True when [kind] can be saved as [format] by copying the file. */
    fun keepsOriginal(kind: Kind, format: String) = when (format) {
        "png" -> kind == Kind.PNG
        "webp" -> kind == Kind.WEBP
        else -> kind == Kind.JPEG
    }

    /**
     * How to turn a picture with an EXIF orientation value (1–8) upright: first mirror
     * it left-right if [mirror], then rotate it clockwise by [degrees] (the order
     * [ImageConverter] applies them in; same results as e.g. Glide's
     * TransformationUtils, which rotates first and mirrors after).
     */
    data class Orientation(val degrees: Int, val mirror: Boolean)

    fun orientation(exif: Int): Orientation = when (exif) {
        2 -> Orientation(0, true) // FLIP_HORIZONTAL
        3 -> Orientation(180, false)
        4 -> Orientation(180, true) // FLIP_VERTICAL = mirror, then 180°
        5 -> Orientation(270, true) // TRANSPOSE
        6 -> Orientation(90, false)
        7 -> Orientation(90, true) // TRANSVERSE
        8 -> Orientation(270, false)
        else -> Orientation(0, false)
    }

    const val JPEG_QUALITY = 95
    const val WEBP_QUALITY = 90
}

/** Writes pictures in the chosen format (see [ImageFiles]). */
object ImageConverter {
    /**
     * Saves [source] as [dest] in [format] (jpg | png | webp): renamed when the file
     * already is that format, else decoded, turned upright and encoded. [source] is gone
     * afterwards.
     */
    fun save(source: File, dest: File, format: String) {
        val head = source.inputStream().use { input -> ByteArray(16).also { input.read(it) } }
        if (ImageFiles.keepsOriginal(ImageFiles.sniff(head), format)) {
            dest.delete()
            if (!source.renameTo(dest)) {
                source.copyTo(dest, overwrite = true)
                source.delete()
            }
            return
        }
        val decoded = BitmapFactory.decodeFile(source.absolutePath)
            ?: throw IllegalStateException("This phone can't read one of the pictures")
        val upright = upright(decoded, source)
        try {
            val (compress, quality) = when (format) {
                "png" -> Bitmap.CompressFormat.PNG to 100
                "webp" -> webp() to ImageFiles.WEBP_QUALITY
                else -> Bitmap.CompressFormat.JPEG to ImageFiles.JPEG_QUALITY
            }
            val part = File(dest.parentFile, dest.name + ".part")
            part.outputStream().use { out ->
                if (!upright.compress(compress, quality, out)) throw IllegalStateException("Couldn't write the picture")
            }
            dest.delete()
            if (!part.renameTo(dest)) throw IllegalStateException("Couldn't move the picture")
        } finally {
            upright.recycle()
            if (upright !== decoded) decoded.recycle()
        }
        source.delete()
    }

    @Suppress("DEPRECATION")
    private fun webp(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP

    private fun upright(bitmap: Bitmap, file: File): Bitmap {
        val exif = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val o = ImageFiles.orientation(exif)
        if (o.degrees == 0 && !o.mirror) return bitmap
        val matrix = Matrix().apply {
            if (o.mirror) postScale(-1f, 1f)
            if (o.degrees != 0) postRotate(o.degrees.toFloat())
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
