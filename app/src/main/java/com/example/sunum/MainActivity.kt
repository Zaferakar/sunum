package com.example.sunum

import android.app.Activity
import android.app.Presentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : Activity() {

    private val REQ_PICK = 1
    private val RENDER_WIDTH = 1920

    private val executor = Executors.newSingleThreadExecutor()
    private var source: SlideSource? = null
    private var index = 0
    private val cache = HashMap<Int, Bitmap>()
    private val pending = HashSet<Int>()

    private lateinit var phoneImage: ImageView
    private lateinit var picker: LinearLayout
    private lateinit var status: TextView
    private lateinit var detector: GestureDetector

    private var presentation: Presentation? = null
    private var extImage: ImageView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Uygulama açıkken harici ekran takılırsa / çıkarılırsa otomatik algıla
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            mainHandler.postDelayed({ if (source != null) showExternal() }, 500)
        }

        override fun onDisplayRemoved(displayId: Int) {
            val p = presentation ?: return
            if (p.display.displayId == displayId) {
                try { p.dismiss() } catch (_: Exception) {}
                presentation = null
                extImage = null
            }
        }

        override fun onDisplayChanged(displayId: Int) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        phoneImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(phoneImage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        picker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
        }
        status = TextView(this).apply {
            text = "PDF veya PPTX seç"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
        }
        val pickBtn = Button(this).apply {
            text = "Dosya seç"
            setOnClickListener { pickFile() }
        }
        picker.addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        picker.addView(pickBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(picker, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(root)

        detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (source == null) return false
                if (e.x > phoneImage.width / 2f) goTo(index + 1) else goTo(index - 1)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (source != null) pickFile()   // uzun basınca yeni dosya seç
            }
        })
        phoneImage.setOnTouchListener { _, e -> detector.onTouchEvent(e); true }

        getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displayListener, mainHandler)

        handleIntent(intent)
    }

    // ---- Başka uygulamadan (WhatsApp, Dosyalar vb.) "Birlikte aç" / "Paylaş" ----

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else i.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (uri != null) load(uri)
    }

    // ---- Dosya seçimi ----

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES, arrayOf(
                    "application/pdf",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                )
            )
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            data?.data?.let { load(it) }
        }
    }

    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i) ?: ""
        }
        return ""
    }

    private fun load(uri: Uri) {
        status.text = "Yükleniyor…"
        executor.execute {
            try {
                val name = queryName(uri).lowercase()
                val type = contentResolver.getType(uri) ?: ""
                val s: SlideSource =
                    if (type == "application/pdf" || name.endsWith(".pdf")) PdfSlides(this, uri)
                    else PptxSlides(this, uri)
                val first = s.render(0, RENDER_WIDTH)
                runOnUiThread {
                    val old = source
                    source = s
                    if (old != null) executor.execute { old.close() }
                    cache.clear(); pending.clear()
                    cache[0] = first
                    index = 0
                    picker.visibility = View.GONE
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    hideSystemBars()
                    showExternal()
                    show(first)
                    request(1)
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    status.text = "Açılamadı: ${e.message}"
                    picker.visibility = View.VISIBLE
                }
            }
        }
    }

    // ---- Slayt gezinme ----

    private fun goTo(i: Int) {
        val s = source ?: return
        if (i < 0 || i >= s.count) return
        index = i
        cache.keys.removeAll { abs(it - i) > 2 }
        val cached = cache[i]
        if (cached != null) show(cached) else request(i)
        request(i + 1)
        request(i - 1)
    }

    private fun request(i: Int) {
        val s = source ?: return
        if (i < 0 || i >= s.count || cache.containsKey(i) || !pending.add(i)) return
        executor.execute {
            val b = try { s.render(i, RENDER_WIDTH) } catch (e: Throwable) { null }
            runOnUiThread {
                pending.remove(i)
                if (b != null && source === s && abs(i - index) <= 2) {
                    cache[i] = b
                    if (i == index) show(b)
                }
            }
        }
    }

    private fun show(b: Bitmap) {
        phoneImage.setImageBitmap(b)
        extImage?.setImageBitmap(b)
    }

    // ---- Projeksiyon (ikinci ekran) ----

    private fun showExternal() {
        try {
            val dm = getSystemService(DisplayManager::class.java)
            val d = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()
                ?: return   // ikinci ekran yoksa: yansıtma modunda telefon ekranı zaten projeksiyonda görünür
            val cur = presentation
            if (cur != null && cur.isShowing && cur.display.displayId == d.displayId) return
            cur?.dismiss()
            val p = Presentation(this, d)
            val iv = ImageView(p.context).apply {
                setBackgroundColor(Color.BLACK)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            p.setContentView(iv)
            p.show()
            presentation = p
            extImage = iv
            cache[index]?.let { iv.setImageBitmap(it) }   // o anki slaytı hemen göster
        } catch (e: Exception) {
            // ikinci ekran açılamazsa sessizce geç
        }
    }

    // ---- Tam ekran / tuşlar ----

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (source != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> { goTo(index + 1); return true }
                KeyEvent.KEYCODE_VOLUME_UP -> { goTo(index - 1); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        presentation?.dismiss()
        val s = source
        executor.execute { s?.close() }
        executor.shutdown()
    }
}
