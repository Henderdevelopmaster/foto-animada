package com.hender.fotoanimada

import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.exifinterface.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCoverTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val fixture by lazy {
        instrumentation.context.assets.open("two_frames_colors.mp4").use { it.readBytes() }
    }
    private val state get() = File(context.filesDir, "live-cover-test-uri")
    private val original get() = File(context.filesDir, "live-cover-test-original.jpg")

    @Test
    fun chooseAndSaveFromEditor() {
        val jpeg = File(context.cacheDir, "live-cover-test.jpg")
        Bitmap.createBitmap(480, 720, Bitmap.Config.ARGB_8888).also { bitmap ->
            bitmap.eraseColor(Color.RED)
            jpeg.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            bitmap.recycle()
        }
        ExifInterface(jpeg).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_MAKE, "Camaratrix test")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:04:20 11:15:00")
            setAttribute(ExifInterface.TAG_USER_COMMENT, "Foto original de prueba")
            saveAttributes()
        }
        val image = MotionPhotoWriter.insertXmp(jpeg.readBytes(), MotionPhotoWriter.buildXmp(fixture.size, 300_000))
        val uri = MotionPhotoWriter.save(context, image, fixture, "_prueba_portada")
        state.writeText(uri.toString())
        original.writeBytes(bytes(uri))
        val editor = openEditor(uri)
        onMain { editor.findViewById<LinearLayout>(R.id.tabs).getChildAt(3).performClick() }
        val strip = editor.findViewById<LiveFilmstrip>(R.id.liveFilmstrip)
        eventually { strip.isEnabled && strip.max >= 100 }
        onMain {
            val x = strip.position(40)
            val y = strip.height / 2f
            val time = SystemClock.uptimeMillis()
            send(strip, time, MotionEvent.ACTION_DOWN, x, y)
            send(strip, time, MotionEvent.ACTION_MOVE, strip.position(100), y)
            send(strip, time, MotionEvent.ACTION_UP, strip.position(100), y)
            assertEquals(100, strip.progress)
            assertTrue(editor.findViewById<TextView>(R.id.coverDetail).text.contains("720 × 480 → 360 × 240"))
            assertTrue(editor.findViewById<View>(R.id.makeCover).performClick())
            assertTrue(editor.findViewById<View>(R.id.done).isEnabled)
            editor.findViewById<View>(R.id.done).performClick()
        }
        eventually { editor.isFinishing }
        verifySaved(uri)
    }

    @Test
    fun reopenAndPlay() {
        val uri = Uri.parse(state.readText())
        verifySaved(uri)
        val viewer = instrumentation.startActivitySync(Intent(context, ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_ID, ContentUris.parseId(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val page = viewer.findViewById<androidx.viewpager2.widget.ViewPager2>(R.id.pager)
        val recycler = page.getChildAt(0) as androidx.recyclerview.widget.RecyclerView
        var activeCard: View? = null
        eventually {
            activeCard = recycler.findViewHolderForAdapterPosition(page.currentItem)?.itemView
                ?.findViewById<View>(R.id.page)?.takeIf { it.width > 0 }
            activeCard != null && viewer.hasWindowFocus() &&
                viewer.findViewById<TextView>(R.id.fxChip).text.toString() == "LIVE"
        }
        val card = checkNotNull(activeCard)
        val video = checkNotNull(card.findViewById<androidx.media3.ui.PlayerView>(R.id.player))
        val location = IntArray(2)
        onMain { card.getLocationOnScreen(location) }
        val x = location[0] + card.width / 2f
        val y = location[1] + card.height / 2f
        val time = SystemClock.uptimeMillis()
        val start = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        instrumentation.sendPointerSync(start)
        start.recycle()
        var playerState = "sin reproductor"
        try {
            eventually(20_000, { playerState }) {
                val player = video.player
                playerState = if (player == null) "sin reproductor" else
                    "estado ${player.playbackState}, listo para reproducir ${player.playWhenReady}, posición ${player.currentPosition}"
                check(player?.playerError == null) { "El reproductor falló: ${player?.playerError}" }
                player?.isPlaying == true && player.volume > 0f && player.currentPosition in 120..1800
            }
        } finally {
            val up = MotionEvent.obtain(time, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            instrumentation.sendPointerSync(up)
            up.recycle()
            onMain { viewer.finish() }
        }
    }

    @Test
    fun reopenAndRevert() {
        val uri = Uri.parse(state.readText())
        verifySaved(uri)
        val editor = openEditor(uri)
        onMain { editor.findViewById<LinearLayout>(R.id.tabs).getChildAt(3).performClick() }
        val revert = editor.findViewById<TextView>(R.id.reset)
        eventually { revert.visibility == View.VISIBLE && revert.text == "Revertir" }
        onMain { revert.performClick() }
        instrumentation.waitForIdleSync()
        var confirmed = false
        repeat(20) {
            if (!confirmed) {
                val button = instrumentation.uiAutomation.rootInActiveWindow
                    ?.findAccessibilityNodeInfosByText("Revertir")
                    ?.firstOrNull { it.className == "android.widget.Button" }
                confirmed = button?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
                if (!confirmed) SystemClock.sleep(150)
            }
        }
        assertTrue("No apareció el botón de confirmación Revertir", confirmed)
        eventually { editor.isFinishing }
        assertArrayEquals(original.readBytes(), bytes(uri))
        context.contentResolver.delete(uri, null, null)
        original.delete()
        state.delete()
    }

    private fun verifySaved(uri: Uri) {
        val bytes = bytes(uri)
        val playback = MotionPhotoWriter.readPlaybackInfo(context, uri)
        assertTrue(playback.editedClip)
        assertTrue("Marca guardada: ${playback.keyUs} µs", playback.keyUs in 1_600_000L..1_750_000L)
        val head = bytes.copyOfRange(0, minOf(bytes.size, 128 * 1024)).toString(Charsets.ISO_8859_1)
        assertEquals(1, Regex("GCamera:MotionPhotoPresentationTimestampUs=").findAll(head).count())
        assertEquals(fixture.size, MotionPhotoWriter.videoLength(head))
        val jpegSize = bytes.size - fixture.size
        assertArrayEquals(fixture, bytes.copyOfRange(jpegSize, bytes.size))
        val cover = checkNotNull(MediaRepo.loadFull(context, uri, 720, software = true))
        try {
            assertEquals(360, cover.width)
            assertEquals(240, cover.height)
            val color = cover.getPixel(cover.width / 2, cover.height / 2)
            assertTrue(Color.blue(color) > 200 && Color.red(color) < 25)
        } finally {
            cover.recycle()
        }
        val exif = ExifInterface(bytes.inputStream(0, jpegSize))
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertEquals("2025:04:20 11:15:00", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals("Camaratrix test", exif.getAttribute(ExifInterface.TAG_MAKE))
        assertEquals("Foto original de prueba", exif.getAttribute(ExifInterface.TAG_USER_COMMENT))
    }

    private fun bytes(uri: Uri) = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private fun openEditor(uri: Uri): Activity = instrumentation.startActivitySync(
        Intent(context, EditorActivity::class.java).setData(uri)
            .putExtra(EditorActivity.EXTRA_OWN, true).putExtra(EditorActivity.EXTRA_LIVE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    private fun send(view: View, down: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync { action() }

    private fun eventually(timeout: Long = 25_000, detail: () -> String = { "" }, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < deadline) {
            var done = false
            onMain { done = predicate() }
            if (done) return
            SystemClock.sleep(80)
        }
        throw AssertionError("La condición no se cumplió en ${timeout} ms. ${detail()}")
    }
}
