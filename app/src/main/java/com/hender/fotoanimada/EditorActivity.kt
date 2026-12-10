package com.hender.fotoanimada

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.ColorMatrixColorFilter
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Editor tipo iPhone: Ajustar, Filtros y Recortar. */
class EditorActivity : ComponentActivity() {

    private lateinit var image: ImageView
    private lateinit var busy: TextView
    private lateinit var adjustPanel: View
    private lateinit var filterPanel: View
    private lateinit var cropPanel: View
    private lateinit var adjustSeek: SeekBar
    private lateinit var adjustValue: TextView
    private lateinit var adjustList: LinearLayout
    private lateinit var filterList: LinearLayout
    private lateinit var cropList: LinearLayout
    private lateinit var tabs: LinearLayout

    private val io = Executors.newSingleThreadExecutor()
    private var uri: Uri? = null
    private var isOwn = false
    private var isLive = false
    private var base: Bitmap? = null      // foto reducida para la vista previa
    private var geo: Bitmap? = null       // con giro/recorte aplicado
    private var edit = Processing.Edit()
    private var activeTab = 0
    private var session: LiveCoverStore.Session? = null
    private var pinned = -1
    private var writing = false
    private var loadingLive = false
    private lateinit var filmstrip: LiveFilmstrip
    private lateinit var makeCover: TextView
    private lateinit var coverDetail: TextView
    private lateinit var resetButton: TextView
    private lateinit var done: View

    private val coverChanged get() = session?.let { pinned != it.currentIndex } == true
    private val hasChanges get() = coverChanged || edit != Processing.Edit()

    enum class Adjust(val label: String) {
        EXPOSURE("Exposición"), CONTRAST("Contraste"), SATURATION("Saturación"),
        WARMTH("Calidez"), VIGNETTE("Viñeta")
    }

    private var adjust = Adjust.EXPOSURE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)
        image = findViewById(R.id.image)
        busy = findViewById(R.id.busy)
        adjustPanel = findViewById(R.id.adjustPanel)
        filterPanel = findViewById(R.id.filterPanel)
        cropPanel = findViewById(R.id.cropPanel)
        adjustSeek = findViewById(R.id.adjustSeek)
        adjustValue = findViewById(R.id.adjustValue)
        adjustList = findViewById(R.id.adjustList)
        filterList = findViewById(R.id.filterList)
        cropList = findViewById(R.id.cropList)
        tabs = findViewById(R.id.tabs)

        uri = intent.data
        isOwn = intent.getBooleanExtra(EXTRA_OWN, false)
        isLive = intent.getBooleanExtra(EXTRA_LIVE, false)

        filmstrip = findViewById(R.id.liveFilmstrip)
        makeCover = findViewById(R.id.makeCover)
        coverDetail = findViewById(R.id.coverDetail)
        resetButton = findViewById(R.id.reset)
        done = findViewById(R.id.done)
        findViewById<View>(R.id.cancel).setOnClickListener { leave() }
        resetButton.setOnClickListener { if (activeTab == LIVE_TAB) revertCover() else reset() }
        done.setOnClickListener {
            if (activeTab == LIVE_TAB) saveCover() else if (!writing) save()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leave()
        })
        filmstrip.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                previewFrame(value)
                if (fromUser && value % 4 == 0) bar.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true; showCallout(false) }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                showCallout(bar.progress != pinned)
            }
        })
        makeCover.setOnClickListener {
            pinned = filmstrip.progress
            filmstrip.mark(pinned)
            showCallout(false)
            updateCoverDetail(pinned)
            done.isEnabled = coverChanged
            done.alpha = if (coverChanged) 1f else .45f
        }

        buildTabs()
        buildAdjust()
        buildFilters()
        buildCrop()
        showTab(0)

        adjustSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val v = (p - 100) / 100f
                when (adjust) {
                    Adjust.EXPOSURE -> edit.exposure = v
                    Adjust.CONTRAST -> edit.contrast = v
                    Adjust.SATURATION -> edit.saturation = v
                    Adjust.WARMTH -> edit.warmth = v
                    Adjust.VIGNETTE -> edit.vignette = (p / 200f)
                }
                if (p == 100) sb.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                showValue()
                refreshColor(adjust == Adjust.VIGNETTE)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                if (adjust == Adjust.VIGNETTE) refreshGeometry()
            }
        })

        val u = uri ?: return finish()
        io.execute {
            val bmp = MediaRepo.loadFull(this, u, 1600, software = true)
            runOnUiThread {
                busy.visibility = View.GONE
                if (bmp == null) {
                    if (isLive && isOwn && LiveCoverStore.hasOriginal(this, u)) showTab(LIVE_TAB)
                    else {
                        Toast.makeText(this, "No se pudo leer la foto. Revisa el acceso a la galería y vuelve a abrirla.", Toast.LENGTH_LONG).show()
                        finish()
                    }
                } else {
                    base = bmp
                    if (activeTab != LIVE_TAB) refreshGeometry()
                    else if (session == null) image.setImageBitmap(base)
                }
            }
        }
    }

    private fun chip(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xFFFFFFFF.toInt())
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setBackgroundResource(R.drawable.bg_filter_chip)
        setOnClickListener { onClick() }
    }

    private fun addChip(parent: LinearLayout, v: View) {
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) }
        parent.addView(v, lp)
    }

    private fun select(parent: LinearLayout, index: Int) {
        for (i in 0 until parent.childCount) {
            val v = parent.getChildAt(i) as TextView
            v.isSelected = i == index
            v.setTextColor(if (i == index) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        }
    }

    private fun buildTabs() {
        val tools = buildList {
            add("Ajustar" to R.drawable.ic_tune)
            add("Filtros" to R.drawable.ic_filters)
            add("Recortar" to R.drawable.ic_crop)
            if (isLive) add("Live" to R.drawable.ic_live_on)
        }
        tools.forEachIndexed { i, (label, icon) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                gravity = android.view.Gravity.CENTER
                compoundDrawablePadding = dp(4)
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setOnClickListener { switchTab(i) }
            }
            tabs.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun switchTab(i: Int) {
        if (writing || i == activeTab) return
        if (i == LIVE_TAB && !isOwn) {
            errorDialog("Android protege las fotos de otras apps. Abre una foto Live tomada con Camaratrix para editar su foto principal.")
            return
        }
        val crossesLive = (i == LIVE_TAB) != (activeTab == LIVE_TAB)
        if (crossesLive && hasChanges) {
            confirmDiscard {
                if (activeTab == LIVE_TAB) session?.let { pinned = it.currentIndex; filmstrip.bind(it) }
                else reset()
                showTab(i)
            }
        } else showTab(i)
    }

    private fun showTab(i: Int) {
        activeTab = i
        val live = i == LIVE_TAB
        findViewById<View>(R.id.liveCoverPanel).visibility = if (live) View.VISIBLE else View.GONE
        resetButton.text = if (live) "Revertir" else "RESTABLECER"
        resetButton.visibility = if (!live || session?.canRevert == true) View.VISIBLE else View.INVISIBLE
        done.isEnabled = !live || coverChanged
        done.alpha = if (done.isEnabled) 1f else .45f
        if (live) {
            image.colorFilter = null
            session?.let { showSavedFrame(it) } ?: loadLive()
        } else {
            busy.visibility = View.GONE
            refreshGeometry()
        }
        adjustPanel.visibility = if (i == 0) View.VISIBLE else View.GONE
        filterPanel.visibility = if (i == 1) View.VISIBLE else View.GONE
        cropPanel.visibility = if (i == 2) View.VISIBLE else View.GONE
        for (k in 0 until tabs.childCount) {
            val t = tabs.getChildAt(k) as TextView
            val col = if (k == i) 0xFF00E676.toInt() else 0x99FFFFFF.toInt()
            t.setTextColor(col)
            t.compoundDrawablesRelative[1]?.setTint(col)
        }
    }

    private var dragging = false

    private fun loadLive() {
        if (loadingLive) return
        val u = uri ?: return
        loadingLive = true
        filmstrip.isEnabled = false
        image.setImageBitmap(base)
        busy.text = "Cargando fotogramas…"
        busy.visibility = View.VISIBLE
        io.execute {
            val result = runCatching { LiveCoverStore.load(this, u) }
            runOnUiThread {
                loadingLive = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (activeTab == LIVE_TAB) busy.visibility = View.GONE
                result.onSuccess {
                    session = it
                    pinned = it.currentIndex
                    if (activeTab == LIVE_TAB) showSavedFrame(it)
                }.onFailure {
                    if (activeTab == LIVE_TAB) {
                        if (LiveCoverStore.hasOriginal(this, u)) {
                            resetButton.visibility = View.VISIBLE
                            coverDetail.text = "Usa Revertir para recuperar la foto original"
                        } else showTab(0)
                        reportCoverError("No se pudo abrir el editor Live", it)
                    }
                }
            }
        }
    }

    private fun showSavedFrame(data: LiveCoverStore.Session) {
        filmstrip.bind(data)
        filmstrip.isEnabled = true
        filmstrip.mark(pinned)
        filmstrip.progress = pinned
        resetButton.visibility = if (data.canRevert) View.VISIBLE else View.INVISIBLE
        image.setImageBitmap(base)
        showCallout(false)
        updateCoverDetail(pinned)
    }

    private fun previewFrame(index: Int) {
        val data = session ?: return
        image.setImageBitmap(data.frames[index].preview)
        updateCoverDetail(index)
        if (!dragging) showCallout(index != pinned)
    }

    private fun updateCoverDetail(index: Int) {
        val data = session ?: return
        val source = "${data.originalWidth} × ${data.originalHeight}"
        val target = "${data.frameWidth} × ${data.frameHeight}"
        val fewerPixels = data.frameWidth.toLong() * data.frameHeight <
            data.originalWidth.toLong() * data.originalHeight
        coverDetail.text = when {
            fewerPixels && (index != data.currentIndex || coverChanged) -> "Resolución: $source → $target px"
            else -> "El punto marca la foto original"
        }
    }

    private fun showCallout(show: Boolean) {
        makeCover.animate().cancel()
        if (!show) {
            makeCover.visibility = View.INVISIBLE
            return
        }
        val parent = makeCover.parent as View
        val x = filmstrip.position(filmstrip.progress) - makeCover.width / 2f
        makeCover.translationX = x.coerceIn(0f, (parent.width - makeCover.width).coerceAtLeast(0).toFloat())
        if (makeCover.visibility != View.VISIBLE) {
            makeCover.alpha = 0f
            makeCover.translationY = dp(4).toFloat()
            makeCover.visibility = View.VISIBLE
            makeCover.animate().alpha(1f).translationY(0f).setDuration(150).start()
        }
    }

    private fun leave() {
        if (writing) return
        if (hasChanges) confirmDiscard { finish() } else finish()
    }

    private fun confirmDiscard(confirmed: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("¿Descartar cambios?")
            .setMessage("Los cambios de esta edición todavía no se han guardado.")
            .setNegativeButton("Seguir editando", null)
            .setPositiveButton("Descartar") { _, _ -> confirmed() }
            .show()
    }

    private fun saveCover() {
        val data = session ?: return
        val index = pinned
        if (!coverChanged) return
        writeCover("Guardando foto principal…") { u ->
            LiveCoverStore.save(this, u, index, data.frames[index].timeUs)
        }
    }

    private fun revertCover() {
        val u = uri ?: return
        if (writing || !LiveCoverStore.hasOriginal(this, u)) return
        AlertDialog.Builder(this).setTitle("¿Revertir a la original?")
            .setMessage("Se restaurará la foto principal original con su animación.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Revertir") { _, _ ->
                writeCover("Restaurando foto original…") { u -> LiveCoverStore.revert(this, u) }
            }.show()
    }

    private fun writeCover(message: String, action: (Uri) -> Unit) {
        val u = uri ?: return
        if (writing) return
        writing = true
        done.isEnabled = false
        filmstrip.isEnabled = false
        resetButton.isEnabled = false
        showCallout(false)
        busy.text = message
        busy.visibility = View.VISIBLE
        io.execute {
            val result = runCatching { action(u) }
            runOnUiThread {
                writing = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy.visibility = View.GONE
                done.isEnabled = coverChanged
                filmstrip.isEnabled = true
                resetButton.isEnabled = true
                result.onSuccess {
                    setResult(RESULT_OK)
                    finish()
                }.onFailure { reportCoverError("No se pudo actualizar la foto", it) }
            }
        }
    }

    private fun errorDialog(message: String) {
        AlertDialog.Builder(this).setTitle("Editor Live").setMessage(message)
            .setPositiveButton("Entendido", null).show()
    }

    private fun reportCoverError(title: String, error: Throwable) {
        android.util.Log.e("Camaratrix", title, error)
        val message = when (error) {
            is SecurityException -> "Android no dio permiso para modificar esta foto. Abre una foto Live tomada por esta instalación de Camaratrix."
            is java.io.IOException -> error.message ?: "No se pudo leer o escribir el archivo. Revisa el espacio y el acceso a la galería, y vuelve a intentar."
            else -> "Android no pudo procesar el archivo. Cierra el editor y vuelve a abrir la foto. Si vuelve a fallar, comparte el registro desde Ajustes."
        }
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("Entendido", null).show()
    }

    private fun buildAdjust() {
        Adjust.entries.forEachIndexed { i, a ->
            addChip(adjustList, chip(a.label) {
                adjust = a
                select(adjustList, i)
                adjustSeek.progress = when (a) {
                    Adjust.EXPOSURE -> (edit.exposure * 100 + 100).roundToInt()
                    Adjust.CONTRAST -> (edit.contrast * 100 + 100).roundToInt()
                    Adjust.SATURATION -> (edit.saturation * 100 + 100).roundToInt()
                    Adjust.WARMTH -> (edit.warmth * 100 + 100).roundToInt()
                    Adjust.VIGNETTE -> (edit.vignette * 200).roundToInt()
                }
                showValue()
            })
        }
        select(adjustList, 0)
        showValue()
    }

    private fun showValue() {
        val v = when (adjust) {
            Adjust.EXPOSURE -> edit.exposure
            Adjust.CONTRAST -> edit.contrast
            Adjust.SATURATION -> edit.saturation
            Adjust.WARMTH -> edit.warmth
            Adjust.VIGNETTE -> edit.vignette
        }
        adjustValue.text = "${adjust.label}  ${(v * 100).roundToInt()}"
    }

    private fun buildFilters() {
        PhotoFilter.entries.forEachIndexed { i, f ->
            addChip(filterList, chip(f.label) {
                edit.filter = f
                select(filterList, i)
                refreshColor(false)
            })
        }
        select(filterList, 0)
    }

    private fun buildCrop() {
        val opts = listOf<Pair<String, () -> Unit>>(
            "↺ Girar" to { edit.rotation = (edit.rotation + 270) % 360 },
            "⇋ Espejo" to { edit.flip = !edit.flip },
            "Original" to { edit.aspect = 0f },
            "Cuadrado" to { edit.aspect = 1f },
            "4:5" to { edit.aspect = 4f / 5f },
            "3:4" to { edit.aspect = 3f / 4f },
            "9:16" to { edit.aspect = 9f / 16f },
            "16:9" to { edit.aspect = 16f / 9f },
            "Marco instantánea" to { edit.polaroid = !edit.polaroid },
        )
        for ((label, action) in opts) {
            addChip(cropList, chip(label) {
                action()
                refreshGeometry()
            })
        }
    }

    /** Giro/recorte/viñeta/marco: rehace la imagen de vista previa. */
    private fun refreshGeometry() {
        val b = base ?: return
        io.execute {
            val noColor = edit.copy(
                exposure = 0f, contrast = 0f, saturation = 0f, warmth = 0f, filter = PhotoFilter.ORIGINAL
            )
            val out = Processing.render(b, noColor)
            runOnUiThread {
                geo?.takeIf { it !== base }?.recycle()
                geo = out
                image.setImageBitmap(out)
                refreshColor(false)
            }
        }
    }

    /** Color: se aplica en vivo con un filtro de color sobre la vista previa. */
    private fun refreshColor(fromVignette: Boolean) {
        if (fromVignette) return
        image.colorFilter = ColorMatrixColorFilter(Processing.colorMatrix(edit))
    }

    private fun reset() {
        edit.exposure = 0f; edit.contrast = 0f; edit.saturation = 0f; edit.warmth = 0f
        edit.vignette = 0f; edit.filter = PhotoFilter.ORIGINAL; edit.rotation = 0
        edit.flip = false; edit.aspect = 0f; edit.polaroid = false
        adjustSeek.progress = if (adjust == Adjust.VIGNETTE) 0 else 100
        select(filterList, 0)
        showValue()
        refreshGeometry()
    }

    private fun save() {
        val u = uri ?: return
        writing = true
        busy.text = "Guardando…"
        busy.visibility = View.VISIBLE
        io.execute {
            val msg = try {
                val full = MediaRepo.loadFull(this, u, 4096, software = true)
                    ?: throw IllegalStateException("no se pudo abrir")
                val out = Processing.render(full, edit)
                full.recycle()
                val jpeg = Processing.encode(out, 95)
                out.recycle()
                // Igual que iPhone: las fotos propias se reemplazan; las demás y los Live se guardan como copia
                val replaced = isOwn && !isLive && try {
                    contentResolver.openOutputStream(u, "wt")!!.use { it.write(jpeg) }
                    true
                } catch (_: SecurityException) {
                    false
                }
                if (replaced) {
                    "Cambios guardados"
                } else {
                    MotionPhotoWriter.save(this, jpeg, null, "_EDIT")
                    if (isLive) "Guardada como copia (sin movimiento)" else "Guardada como copia"
                }
            } catch (e: Throwable) {
                "No se pudo guardar: ${e.message}"
            }
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    companion object {
        private const val LIVE_TAB = 3
        const val EXTRA_OWN = "own"
        const val EXTRA_LIVE = "live"
    }
}
