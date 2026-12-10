package com.hender.fotoanimada

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor

@OptIn(UnstableApi::class)
internal class MotionEditor(
    private val activity: ViewerActivity,
    private val io: Executor,
    private val showBusy: (String?) -> Unit,
    private val say: (String) -> Unit,
    private val onSaved: (Uri) -> Unit,
) {
    private class Source(val cover: Bitmap, val video: File?, val durationMs: Int)

    private var dialog: AlertDialog? = null
    private var player: ExoPlayer? = null
    private var transformer: Transformer? = null
    private var exportFile: File? = null
    private var active = false
    private var closed = false

    fun open(item: MediaRepo.Item) {
        if (active) return
        active = true
        showBusy("Cargando…")
        io.execute {
            val source = runCatching { load(item) }.getOrNull()
            activity.runOnUiThread {
                if (closed || activity.isFinishing) {
                    source?.cover?.recycle()
                    source?.video?.delete()
                    return@runOnUiThread
                }
                showBusy(null)
                if (source == null) {
                    active = false
                    say("No se pudo abrir la foto")
                } else {
                    show(item, source)
                }
            }
        }
    }

    private fun load(item: MediaRepo.Item): Source {
        val video = if (item.isLive) {
            File.createTempFile("live_edit_", ".mp4", activity.cacheDir)
        } else null
        try {
            val durationMs = if (video != null) {
                checkNotNull(MotionPhotoWriter.extractVideo(activity, item.uri, video))
                MediaMetadataRetriever().use { metadata ->
                    metadata.setDataSource(video.path)
                    checkNotNull(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
                        .toInt().also { require(it > 0) }
                }
            } else 0
            val cover = checkNotNull(MediaRepo.loadFull(activity, item.uri, 900, software = true))
            return Source(cover, video, durationMs)
        } catch (e: Exception) {
            video?.delete()
            throw e
        }
    }

    private fun show(item: MediaRepo.Item, source: Source) {
        var rotation = 0
        var start = 0
        var end = source.durationMs
        val minDuration = minOf(250, end)
        var saving = false
        var output: Bitmap? = null
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val stage = FrameLayout(activity)
        body.addView(stage, LinearLayout.LayoutParams(-1, dp(220)))
        val image = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        stage.addView(image, FrameLayout.LayoutParams(-1, -1))
        image.setImageBitmap(source.cover)
        val rotate = Button(activity).apply { text = "Girar 90°" }
        body.addView(rotate)
        val sheet = AlertDialog.Builder(activity)
            .setTitle(if (source.video == null) "Girar foto" else "Editar foto Live")
            .setView(ScrollView(activity).apply { addView(body) })
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar copia", null)
            .create()

        fun updateSave() {
            sheet.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled =
                rotation != 0 || start != 0 || end != source.durationMs
        }

        val video = source.video
        val preview = if (video != null) PlayerView(activity).apply {
            useController = false
            visibility = View.INVISIBLE
            stage.addView(this, FrameLayout.LayoutParams(-1, -1))
        } else null

        fun showCover() {
            player?.stop()
            preview?.visibility = View.INVISIBLE
            image.visibility = View.VISIBLE
        }

        rotate.setOnClickListener {
            showCover()
            rotation = (rotation + 90) % 360
            val old = output
            output = rotateBitmap(source.cover, rotation).takeUnless { it === source.cover }
            image.setImageBitmap(output ?: source.cover)
            // La vista puede seguir dibujando el bitmap anterior hasta el siguiente cuadro.
            old?.let { image.post { it.recycle() } }
            updateSave()
        }

        if (video != null && preview != null) {
            val startLabel = TextView(activity)
            val endLabel = TextView(activity)
            fun updateTimes() {
                startLabel.text = "Inicio · ${seconds(start)}"
                endLabel.text = "Fin · ${seconds(end)}"
                updateSave()
            }
            fun previewAt(position: Int) {
                val playback = player ?: ExoPlayer.Builder(activity).build().also {
                    player = it
                    preview.player = it
                }
                image.visibility = View.INVISIBLE
                preview.visibility = View.VISIBLE
                playback.pause()
                playback.setVideoEffects(effects(rotation))
                if (playback.currentMediaItem?.mediaId != "original" || playback.playbackState == Player.STATE_IDLE) {
                    playback.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(video)).setMediaId("original").build())
                    playback.prepare()
                }
                playback.seekTo(position.toLong())
            }
            fun seek(label: TextView, description: String, initial: Int, onChange: (Int) -> Int) {
                body.addView(label)
                body.addView(SeekBar(activity).apply {
                    contentDescription = description
                    max = source.durationMs
                    progress = initial
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                            if (!fromUser) return
                            val position = onChange(value)
                            if (position != value) bar.progress = position
                            updateTimes()
                        }
                        override fun onStartTrackingTouch(bar: SeekBar) { player?.pause() }
                        override fun onStopTrackingTouch(bar: SeekBar) {
                            previewAt(bar.progress.coerceAtMost(source.durationMs - 1))
                        }
                    })
                })
            }
            seek(startLabel, "Inicio del fragmento", start) { value ->
                start = value.coerceAtMost(end - minDuration)
                start
            }
            seek(endLabel, "Fin del fragmento", end) { value ->
                end = value.coerceAtLeast(start + minDuration)
                end
            }
            body.addView(Button(activity).apply {
                text = "Reproducir fragmento"
                setOnClickListener {
                    previewAt(start)
                    player?.apply {
                        setMediaItem(clipped(video, start, end, source.durationMs))
                        prepare()
                        play()
                    }
                }
            })
            sheet.setOnShowListener { updateTimes() }
        } else {
            sheet.setOnShowListener { updateSave() }
        }
        sheet.setOnDismissListener {
            dialog = null
            preview?.player = null
            player?.release()
            player = null
            image.setImageDrawable(null)
            source.cover.recycle()
            output?.recycle()
            if (!saving) {
                source.video?.delete()
                active = false
            }
        }
        dialog = sheet
        sheet.show()
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            saving = true
            sheet.dismiss()
            save(item, source, rotation, start, end)
        }
    }

    private fun seconds(ms: Int) = String.format(Locale.forLanguageTag("es-CO"), "%.2f s", ms / 1000.0)

    private fun rotateBitmap(bitmap: Bitmap, rotation: Int): Bitmap {
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun effects(rotation: Int): List<Effect> {
        if (rotation == 0) return emptyList()
        // Android gira en sentido horario, Media3 usa grados antihorarios.
        return listOf(ScaleAndRotateTransformation.Builder().setRotationDegrees(-rotation.toFloat()).build())
    }

    private fun clipped(video: File, start: Int, end: Int, duration: Int): MediaItem =
        MediaItem.Builder().setUri(Uri.fromFile(video))
            .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().apply {
                setStartPositionMs(start.toLong())
                if (end < duration) setEndPositionMs(end.toLong())
            }.build()).build()

    private fun save(item: MediaRepo.Item, source: Source, rotation: Int, start: Int, end: Int) {
        showBusy("Guardando copia…")
        val input = source.video
        if (input == null) {
            publish(item, rotation, null, 0, 0)
            return
        }
        val target = try {
            File.createTempFile("live_copy_", ".mp4", activity.cacheDir)
        } catch (_: Exception) {
            input.delete()
            finish(null)
            return
        }
        exportFile = target
        val edited = EditedMediaItem.Builder(clipped(input, start, end, source.durationMs))
            .setEffects(Effects(emptyList(), effects(rotation))).build()
        fun failed() {
            transformer = null
            exportFile = null
            input.delete()
            target.delete()
            finish(null)
        }
        try {
            transformer = Transformer.Builder(activity).addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    exportFile = null
                    input.delete()
                    publish(item, rotation, target, start, end)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    android.util.Log.w("Camaratrix", "No se pudo editar el clip Live", exportException)
                    failed()
                }
            }).build().also { it.start(edited, target.path) }
        } catch (e: Exception) {
            android.util.Log.w("Camaratrix", "No se pudo iniciar la edición Live", e)
            failed()
        }
        // Si el visor se destruye durante la exportación, se limpian ambos archivos.
        exportInput = input.takeIf { transformer != null }
    }

    private var exportInput: File? = null

    private fun publish(item: MediaRepo.Item, rotation: Int, video: File?, start: Int, end: Int) {
        io.execute {
            val result = try {
                val original = checkNotNull(MediaRepo.loadFull(activity, item.uri, 5000, software = true))
                val rotated = rotateBitmap(original, rotation)
                val jpeg = try {
                    ByteArrayOutputStream().use { output ->
                        check(rotated.compress(Bitmap.CompressFormat.JPEG, 95, output))
                        output.toByteArray()
                    }
                } finally {
                    if (rotated !== original) rotated.recycle()
                    original.recycle()
                }
                val mp4 = video?.readBytes()?.also { check(it.isNotEmpty()) }
                val cover = if (mp4 != null) {
                    val filter = MotionPhotoWriter.readFilter(activity, item.uri)
                    val keyUs = (MotionPhotoWriter.readKeyUs(activity, item.uri) - start * 1000L)
                        .coerceIn(0, (end - start) * 1000L - 1)
                    val xmp = MotionPhotoWriter.buildXmp(mp4.size, keyUs, filter, editedClip = true)
                    MotionPhotoWriter.insertXmp(jpeg, xmp)
                } else jpeg
                MotionPhotoWriter.save(activity, cover, mp4, "_editada")
            } catch (e: Exception) {
                android.util.Log.w("Camaratrix", "No se pudo guardar la copia editada", e)
                null
            } finally {
                video?.delete()
            }
            activity.runOnUiThread { finish(result) }
        }
    }

    private fun finish(uri: Uri?) {
        active = false
        exportInput = null
        if (closed || activity.isFinishing) return
        showBusy(null)
        if (uri == null) say("No se pudo guardar la copia")
        else {
            say("Copia guardada")
            onSaved(uri)
        }
    }

    fun pause() { player?.pause() }

    fun close() {
        closed = true
        dialog?.dismiss()
        transformer?.cancel()
        exportFile?.delete()
        exportInput?.delete()
    }
}
