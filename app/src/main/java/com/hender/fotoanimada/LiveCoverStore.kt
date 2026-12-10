package com.hender.fotoanimada

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.AtomicFile
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException

internal object LiveCoverStore {
    data class Frame(val timeUs: Long, val preview: Bitmap)
    data class Session(
        val frames: List<Frame>,
        val originalIndex: Int,
        val currentIndex: Int,
        val originalWidth: Int,
        val originalHeight: Int,
        val frameWidth: Int,
        val frameHeight: Int,
        val canRevert: Boolean,
    )

    private class Photo(val bytes: ByteArray) {
        val head = String(bytes, 0, minOf(bytes.size, 128 * 1024), Charsets.ISO_8859_1)
        val videoLength = MotionPhotoWriter.videoLength(head)?.takeIf { it in 1 until bytes.size }
            ?: throw IOException("El archivo no contiene un clip Live válido. Abre otra foto animada.")
        val playback = MotionPhotoWriter.playbackInfo(head)
        val filter = MotionPhotoWriter.photoFilter(head)
        val jpegSize = bytes.size - videoLength
    }

    private fun prefs(context: Context) = context.getSharedPreferences("live_cover_revisions", Context.MODE_PRIVATE)

    fun revision(context: Context, uri: Uri): Long = prefs(context).getLong(uri.toString(), 0)

    private fun original(context: Context, uri: Uri): AtomicFile {
        val dir = File(context.noBackupFilesDir, "live_originals").apply { mkdirs() }
        return AtomicFile(File(dir, "${uri.lastPathSegment?.toLongOrNull() ?: error("Identificador inválido")}.jpg"))
    }

    fun hasOriginal(context: Context, uri: Uri): Boolean = original(context, uri).baseFile.exists()

    private fun read(context: Context, uri: Uri): Photo {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("Android no pudo leer la foto. Revisa el acceso a la galería y vuelve a abrirla.")
        return Photo(bytes)
    }

    private inline fun <T> withVideo(context: Context, photo: Photo, action: (File, MediaMetadataRetriever) -> T): T {
        val file = File.createTempFile("cover_", ".mp4", context.cacheDir)
        try {
            file.outputStream().use { it.write(photo.bytes, photo.jpegSize, photo.videoLength) }
            return MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(file.path)
                action(file, retriever)
            }
        } finally {
            file.delete()
        }
    }

    private fun times(file: File, retriever: MediaMetadataRetriever): List<Long> {
        val extractor = MediaExtractor()
        val times = mutableListOf<Long>()
        try {
            extractor.setDataSource(file.path)
            val video = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            extractor.selectTrack(video)
            while (extractor.sampleTime >= 0) {
                times += extractor.sampleTime
                if (!extractor.advance()) break
            }
        } finally {
            extractor.release()
        }
        val count = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
        if (times.isEmpty() || count != times.size) {
            throw IOException("Android no pudo identificar todos los fotogramas. Prueba otra foto Live.")
        }
        return times.sorted()
    }

    private fun nearest(times: List<Long>, timeUs: Long): Int =
        times.indices.minByOrNull { kotlin.math.abs(times[it] - timeUs) } ?: 0

    fun load(context: Context, uri: Uri): Session {
        val current = read(context, uri)
        val backup = original(context, uri)
        val canRevert = backup.baseFile.exists()
        val original = if (canRevert) Photo(backup.readFully()) else current
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(original.bytes, 0, original.jpegSize, bounds)
        val exif = ExifInterface(original.bytes.inputStream(0, original.jpegSize))
        val swap = exif.rotationDegrees % 180 != 0
        val width = if (swap) bounds.outHeight else bounds.outWidth
        val height = if (swap) bounds.outWidth else bounds.outHeight
        return withVideo(context, current) { file, retriever ->
            val times = times(file, retriever)
            val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.RGB_565 }
            val frames = ArrayList<Frame>(times.size)
            var frameWidth = 0
            var frameHeight = 0
            try {
                for (start in times.indices step 4) {
                    val count = minOf(4, times.size - start)
                    val batch = retriever.getFramesAtIndex(start, count, params)
                    try {
                        if (batch.size != count) throw IOException("Faltan fotogramas en el clip. Prueba otra foto Live.")
                        batch.forEachIndexed { offset, bitmap ->
                            frameWidth = bitmap.width
                            frameHeight = bitmap.height
                            val scale = (420f / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1f)
                            val preview = Bitmap.createBitmap(
                                (bitmap.width * scale).toInt().coerceAtLeast(1),
                                (bitmap.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.RGB_565,
                            )
                            val canvas = Canvas(preview)
                            canvas.scale(preview.width.toFloat() / bitmap.width, preview.height.toFloat() / bitmap.height)
                            canvas.drawBitmap(bitmap, 0f, 0f, current.filter.paint())
                            frames += Frame(times[start + offset], preview)
                        }
                    } finally {
                        batch.forEach { it.recycle() }
                    }
                }
                Session(frames, nearest(times, original.playback.keyUs), nearest(times, current.playback.keyUs),
                    width, height, frameWidth, frameHeight, canRevert)
            } catch (error: Exception) {
                frames.forEach { it.preview.recycle() }
                throw error
            }
        }
    }

    @Synchronized
    fun save(context: Context, uri: Uri, index: Int, expectedTimeUs: Long) {
        val current = read(context, uri)
        val backup = original(context, uri)
        val original = if (backup.baseFile.exists()) Photo(backup.readFully()) else current
        val jpeg = withVideo(context, current) { file, retriever ->
            val timeUs = times(file, retriever).getOrNull(index)
            if (timeUs != expectedTimeUs) throw IOException("El clip cambió. Cierra el editor y vuelve a abrir la foto.")
            val frame = retriever.getFrameAtIndex(index)
                ?: throw IOException("Android no pudo decodificar ese fotograma. Elige uno cercano.")
            try {
                val image = File.createTempFile("cover_", ".jpg", context.cacheDir)
                try {
                    val exif = ExifInterface(original.bytes.inputStream(0, original.jpegSize))
                    val stored = forOriginalOrientation(frame, exif)
                    try {
                        val filtered = Bitmap.createBitmap(stored.width, stored.height, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(filtered).drawBitmap(stored, 0f, 0f, current.filter.paint())
                            image.outputStream().use { check(filtered.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
                        } finally {
                            filtered.recycle()
                        }
                        copyExif(exif, image, stored.width, stored.height)
                    } finally {
                        if (stored !== frame) stored.recycle()
                    }
                    MotionPhotoWriter.insertXmp(image.readBytes(), MotionPhotoWriter.buildXmp(
                        current.videoLength, expectedTimeUs, current.filter, editedClip = true,
                    ))
                } finally {
                    image.delete()
                }
            } finally {
                frame.recycle()
            }
        }
        if (!backup.baseFile.exists()) {
            val stream = backup.startWrite()
            try {
                stream.write(current.bytes)
                backup.finishWrite(stream)
            } catch (error: Exception) {
                backup.failWrite(stream)
                throw error
            }
        }
        replace(context, uri, current) { output ->
            output.write(jpeg)
            output.write(current.bytes, current.jpegSize, current.videoLength)
        }
    }

    @Synchronized
    fun revert(context: Context, uri: Uri) {
        val backup = original(context, uri)
        val bytes = backup.readFully()
        val current = try { read(context, uri) } catch (_: IOException) { null }
        replace(context, uri, current) { it.write(bytes) }
        backup.delete()
    }

    private fun replace(context: Context, uri: Uri, previous: Photo?, write: (java.io.OutputStream) -> Unit) {
        val stream = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("Android no permite escribir esta foto. Comprueba que sigue en la galería.")
        try {
            stream.use(write)
        } catch (error: Exception) {
            android.util.Log.e("Camaratrix", "Error al escribir portada", error)
            if (previous == null) {
                throw IOException("La recuperación quedó incompleta. Libera espacio y vuelve a tocar Revertir.", error)
            }
            try {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(previous.bytes) }
            } catch (rollbackError: Exception) {
                error.addSuppressed(rollbackError)
                throw IOException("No se pudo restaurar el archivo. Libera espacio y usa Revertir en el editor.", error)
            }
            throw IOException("Falló la escritura. Se restauró la foto anterior. Libera espacio y vuelve a intentar.", error)
        }
        val settings = prefs(context)
        settings.edit().putLong(uri.toString(), settings.getLong(uri.toString(), 0) + 1).commit()
    }

    // El decodificador entrega el fotograma derecho. Aplicamos la inversa del EXIF para
    // que el JPEG mantenga tanto la apariencia como la etiqueta de orientación original.
    private fun forOriginalOrientation(frame: Bitmap, exif: ExifInterface): Bitmap {
        if (exif.rotationDegrees == 0 && !exif.isFlipped) return frame
        val inverse = Matrix().apply {
            postRotate(-exif.rotationDegrees.toFloat())
            if (exif.isFlipped) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, inverse, true)
    }

    private fun copyExif(source: ExifInterface, target: File, width: Int, height: Int) {
        val destination = ExifInterface(target)
        val excluded = setOf(
            "ImageWidth", "ImageLength", "PixelXDimension", "PixelYDimension",
            "JPEGInterchangeFormat", "JPEGInterchangeFormatLength", "StripOffsets", "StripByteCounts",
            "ThumbnailImageWidth", "ThumbnailImageLength", "DefaultCropSize",
            ExifInterface.TAG_XMP, // El contenedor se reconstruye con un solo XMP actualizado.
        )
        for (field in ExifInterface::class.java.fields) {
            if (!field.name.startsWith("TAG_") || field.type != String::class.java) continue
            val tag = field.get(null) as String
            if (tag in excluded) continue
            source.getAttribute(tag)?.let { destination.setAttribute(tag, it) }
        }
        destination.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
        destination.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
        destination.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
        destination.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
        destination.saveAttributes()
    }
}
