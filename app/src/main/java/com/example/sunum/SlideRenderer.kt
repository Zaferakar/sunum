package com.example.sunum

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.AlignmentSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

interface SlideSource {
    val count: Int
    fun render(index: Int, width: Int): Bitmap
    fun close()
}

// ======================= PDF =======================

class PdfSlides(ctx: Context, uri: Uri) : SlideSource {
    private val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IllegalStateException("Dosya açılamadı")
    private val renderer = PdfRenderer(pfd)

    override val count: Int get() = renderer.pageCount

    @Synchronized
    override fun render(index: Int, width: Int): Bitmap {
        val page = renderer.openPage(index)
        try {
            val h = (width.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        } finally {
            page.close()
        }
    }

    @Synchronized
    override fun close() {
        try { renderer.close(); pfd.close() } catch (_: Exception) {}
    }
}

// ======================= PPTX (basit çizici) =======================

private const val A = "http://schemas.openxmlformats.org/drawingml/2006/main"
private const val P = "http://schemas.openxmlformats.org/presentationml/2006/main"
private const val RN = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
private const val EMU_PER_PT = 12700.0

private class Box(val x: Long, val y: Long, val w: Long, val h: Long)
private class Tf(val ox: Double, val oy: Double, val sx: Double, val sy: Double)
private class Ctx(
    val canvas: Canvas,
    val scale: Double,
    val rels: Map<String, String>,
    val layout: Document?,
    val master: Document?,
    val textColor: Int,
    val skipPh: Boolean
)

private fun Element.kids(ns: String, name: String): List<Element> {
    val out = ArrayList<Element>()
    var n = firstChild
    while (n != null) {
        if (n is Element && n.namespaceURI == ns && n.localName == name) out.add(n)
        n = n.nextSibling
    }
    return out
}

private fun Element.kid(ns: String, name: String): Element? = kids(ns, name).firstOrNull()

class PptxSlides(ctx: Context, uri: Uri) : SlideSource {
    private val file = File(ctx.cacheDir, "current.pptx")
    private val zip: ZipFile
    private val slidePaths = ArrayList<String>()
    private var slideW = 9144000L
    private var slideH = 5143500L
    private val theme = HashMap<String, Int>()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override val count: Int get() = slidePaths.size

    init {
        ctx.contentResolver.openInputStream(uri)!!.use { i ->
            file.outputStream().use { o -> i.copyTo(o) }
        }
        zip = ZipFile(file)
        val pres = parse("ppt/presentation.xml")
            ?: throw IllegalStateException("Geçerli bir PPTX değil")
        (pres.getElementsByTagNameNS(P, "sldSz").item(0) as? Element)?.let {
            slideW = it.getAttribute("cx").toLong()
            slideH = it.getAttribute("cy").toLong()
        }
        val rels = relMap("ppt/presentation.xml")
        val ids = pres.getElementsByTagNameNS(P, "sldId")
        for (i in 0 until ids.length) {
            val rid = (ids.item(i) as Element).getAttributeNS(RN, "id")
            rels[rid]?.let { slidePaths.add(it) }
        }
        if (slidePaths.isEmpty()) throw IllegalStateException("Slayt bulunamadı")
        loadTheme()
    }

    // ---- ZIP / XML yardımcıları ----

    private fun parse(path: String): Document? {
        val e = zip.getEntry(path) ?: return null
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        return zip.getInputStream(e).use { f.newDocumentBuilder().parse(it) }
    }

    private fun resolve(baseDir: String, target: String): String {
        if (target.startsWith("/")) return target.substring(1)
        val parts = ArrayList<String>()
        if (baseDir.isNotEmpty()) parts.addAll(baseDir.split("/"))
        for (p in target.split("/")) {
            when (p) {
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                ".", "" -> {}
                else -> parts.add(p)
            }
        }
        return parts.joinToString("/")
    }

    private fun relMap(part: String): Map<String, String> {
        val dir = part.substringBeforeLast('/', "")
        val name = part.substringAfterLast('/')
        val doc = parse((if (dir.isEmpty()) "" else "$dir/") + "_rels/$name.rels") ?: return emptyMap()
        val out = HashMap<String, String>()
        val list = doc.getElementsByTagName("Relationship")
        for (i in 0 until list.length) {
            val e = list.item(i) as Element
            if (e.getAttribute("TargetMode") == "External") continue
            out[e.getAttribute("Id")] = resolve(dir, e.getAttribute("Target"))
        }
        return out
    }

    private fun loadTheme() {
        val doc = parse("ppt/theme/theme1.xml") ?: return
        val cs = doc.getElementsByTagNameNS(A, "clrScheme").item(0) as? Element ?: return
        var n = cs.firstChild
        while (n != null) {
            if (n is Element) {
                val c = n.kid(A, "srgbClr")?.getAttribute("val")
                    ?: n.kid(A, "sysClr")?.getAttribute("lastClr")
                if (c != null && c.length == 6) theme[n.localName] = Color.parseColor("#$c")
            }
            n = n.nextSibling
        }
        theme["tx1"] = theme["dk1"] ?: Color.BLACK
        theme["bg1"] = theme["lt1"] ?: Color.WHITE
        theme["tx2"] = theme["dk2"] ?: Color.BLACK
        theme["bg2"] = theme["lt2"] ?: Color.WHITE
    }

    private fun colorIn(fill: Element?): Int? {
        if (fill == null) return null
        fill.kid(A, "srgbClr")?.let { return Color.parseColor("#" + it.getAttribute("val")) }
        fill.kid(A, "schemeClr")?.let { return theme[it.getAttribute("val")] }
        return null
    }

    private fun bgOf(d: Document?): Int? {
        val bg = d?.getElementsByTagNameNS(P, "bg")?.item(0) as? Element ?: return null
        return colorIn(bg.kid(P, "bgPr")?.kid(A, "solidFill"))
    }

    private fun xfrmOf(spPr: Element?): Box? {
        val x = spPr?.kid(A, "xfrm") ?: return null
        val off = x.kid(A, "off") ?: return null
        val ext = x.kid(A, "ext") ?: return null
        return Box(
            off.getAttribute("x").toLong(), off.getAttribute("y").toLong(),
            ext.getAttribute("cx").toLong(), ext.getAttribute("cy").toLong()
        )
    }

    private fun norm(t: String) = when (t) {
        "", "subTitle" -> "body"
        "ctrTitle" -> "title"
        else -> t
    }

    private fun phBox(doc: Document?, type: String, idx: String, useIdx: Boolean): Box? {
        if (doc == null) return null
        val sps = doc.getElementsByTagNameNS(P, "sp")
        for (i in 0 until sps.length) {
            val sp = sps.item(i) as Element
            val ph = sp.kid(P, "nvSpPr")?.kid(P, "nvPr")?.kid(P, "ph") ?: continue
            val ok = if (useIdx && idx.isNotEmpty()) ph.getAttribute("idx") == idx
            else norm(ph.getAttribute("type")) == norm(type)
            if (!ok) continue
            xfrmOf(sp.kid(P, "spPr"))?.let { return it }
        }
        return null
    }

    // ---- Çizim ----

    @Synchronized
    override fun render(index: Int, width: Int): Bitmap {
        val scale = width.toDouble() / slideW
        val height = (slideH * scale).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val path = slidePaths[index]
        val doc = parse(path)
        if (doc == null) { bmp.eraseColor(Color.WHITE); return bmp }
        val rels = relMap(path)
        val layoutPath = rels.values.firstOrNull { it.contains("slideLayouts/") }
        val layout = layoutPath?.let { parse(it) }
        val layoutRels = layoutPath?.let { relMap(it) } ?: emptyMap()
        val masterPath = layoutRels.values.firstOrNull { it.contains("slideMasters/") }
        val master = masterPath?.let { parse(it) }
        val masterRels = masterPath?.let { relMap(it) } ?: emptyMap()

        val bg = bgOf(doc) ?: bgOf(layout) ?: bgOf(master) ?: Color.WHITE
        canvas.drawColor(bg)
        val lum = (Color.red(bg) * 299 + Color.green(bg) * 587 + Color.blue(bg) * 114) / 1000
        val textColor = if (lum < 128) Color.WHITE else Color.BLACK

        fun paint(d: Document?, r: Map<String, String>, skipPh: Boolean) {
            val tree = d?.getElementsByTagNameNS(P, "spTree")?.item(0) as? Element ?: return
            drawTree(tree, Tf(0.0, 0.0, 1.0, 1.0), Ctx(canvas, scale, r, layout, master, textColor, skipPh))
        }
        paint(master, masterRels, true)   // master/layout'taki logo, çizgi vb. (placeholder'sız)
        paint(layout, layoutRels, true)
        paint(doc, rels, false)
        return bmp
    }

    private fun drawTree(parent: Element, tf: Tf, c: Ctx) {
        var n = parent.firstChild
        while (n != null) {
            if (n is Element && n.namespaceURI == P) {
                when (n.localName) {
                    "sp" -> drawSp(n, tf, c)
                    "pic" -> drawPic(n, tf, c)
                    "grpSp" -> {
                        val xf = n.kid(P, "grpSpPr")?.kid(A, "xfrm")
                        val off = xf?.kid(A, "off")
                        val ext = xf?.kid(A, "ext")
                        val cho = xf?.kid(A, "chOff")
                        val che = xf?.kid(A, "chExt")
                        var t2 = tf
                        if (off != null && ext != null && cho != null && che != null) {
                            val cw = che.getAttribute("cx").toDouble()
                            val ch = che.getAttribute("cy").toDouble()
                            if (cw > 0 && ch > 0) {
                                val sx2 = tf.sx * ext.getAttribute("cx").toDouble() / cw
                                val sy2 = tf.sy * ext.getAttribute("cy").toDouble() / ch
                                t2 = Tf(
                                    tf.ox + tf.sx * off.getAttribute("x").toDouble() - sx2 * cho.getAttribute("x").toDouble(),
                                    tf.oy + tf.sy * off.getAttribute("y").toDouble() - sy2 * cho.getAttribute("y").toDouble(),
                                    sx2, sy2
                                )
                            }
                        }
                        drawTree(n, t2, c)
                    }
                }
            }
            n = n.nextSibling
        }
    }

    private fun rectOf(box: Box, tf: Tf, c: Ctx): RectF {
        val left = ((tf.ox + tf.sx * box.x) * c.scale).toFloat()
        val top = ((tf.oy + tf.sy * box.y) * c.scale).toFloat()
        val w = (tf.sx * box.w * c.scale).toFloat()
        val h = (tf.sy * box.h * c.scale).toFloat()
        return RectF(left, top, left + w, top + h)
    }

    private fun drawSp(sp: Element, tf: Tf, c: Ctx) {
        val ph = sp.kid(P, "nvSpPr")?.kid(P, "nvPr")?.kid(P, "ph")
        if (ph != null && c.skipPh) return
        val spPr = sp.kid(P, "spPr")
        val phType = ph?.getAttribute("type") ?: ""
        var box = xfrmOf(spPr)
        if (box == null && ph != null) {
            val idx = ph.getAttribute("idx")
            box = phBox(c.layout, phType, idx, true) ?: phBox(c.master, phType, idx, false)
        }
        if (box == null) return
        val rect = rectOf(box, tf, c)

        val geom = spPr?.kid(A, "prstGeom")?.getAttribute("prst") ?: "rect"
        val fill = colorIn(spPr?.kid(A, "solidFill"))
        if (fill != null) {
            fillPaint.style = Paint.Style.FILL
            fillPaint.color = fill
            drawShape(c.canvas, rect, geom)
        }
        val ln = spPr?.kid(A, "ln")
        val lc = colorIn(ln?.kid(A, "solidFill"))
        if (lc != null) {
            val wEmu = ln?.getAttribute("w")?.toDoubleOrNull() ?: 12700.0
            fillPaint.style = Paint.Style.STROKE
            fillPaint.strokeWidth = (wEmu * c.scale).toFloat().coerceAtLeast(1f)
            fillPaint.color = lc
            drawShape(c.canvas, rect, geom)
        }

        val tx = sp.kid(P, "txBody") ?: return
        drawText(tx, rect, phType, ph != null, c)
    }

    private fun drawShape(canvas: Canvas, r: RectF, geom: String) {
        when (geom) {
            "ellipse" -> canvas.drawOval(r, fillPaint)
            "roundRect" -> {
                val rad = minOf(r.width(), r.height()) * 0.1f
                canvas.drawRoundRect(r, rad, rad, fillPaint)
            }
            else -> canvas.drawRect(r, fillPaint)
        }
    }

    private fun drawText(tx: Element, rect: RectF, phType: String, hasPh: Boolean, c: Ctx) {
        val bodyPr = tx.kid(A, "bodyPr")
        fun inset(name: String, def: Long) =
            ((bodyPr?.getAttribute(name)?.toLongOrNull() ?: def) * c.scale).toFloat()

        val li = inset("lIns", 91440)
        val ti = inset("tIns", 45720)
        val ri = inset("rIns", 91440)
        val bi = inset("bIns", 45720)
        val fs = (bodyPr?.kid(A, "normAutofit")?.getAttribute("fontScale")?.toDoubleOrNull()
            ?: 100000.0) / 100000.0
        val defSz = when {
            phType == "title" || phType == "ctrTitle" -> 4000.0
            hasPh -> 2400.0
            else -> 1800.0
        }
        fun px(sz100: Double) = (sz100 / 100.0 * EMU_PER_PT * fs * c.scale).toInt().coerceAtLeast(1)

        val sb = SpannableStringBuilder()
        val paras = tx.kids(A, "p")
        val flag = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        for ((pi, p) in paras.withIndex()) {
            val start = sb.length
            val pPr = p.kid(A, "pPr")
            val runs = p.kids(A, "r")
            val hasText = runs.any { it.kid(A, "t")?.textContent?.isNotEmpty() == true } ||
                    p.kids(A, "fld").any { it.kid(A, "t")?.textContent?.isNotEmpty() == true }

            if (hasText && pPr?.kid(A, "buChar") != null) {
                val psz = runs.firstOrNull()?.kid(A, "rPr")?.getAttribute("sz")?.toDoubleOrNull() ?: defSz
                val bs = sb.length
                sb.append("• ")
                sb.setSpan(AbsoluteSizeSpan(px(psz), false), bs, sb.length, flag)
                sb.setSpan(ForegroundColorSpan(c.textColor), bs, sb.length, flag)
            }

            var n = p.firstChild
            while (n != null) {
                if (n is Element && n.namespaceURI == A) {
                    when (n.localName) {
                        "r", "fld" -> {
                            val txt = n.kid(A, "t")?.textContent ?: ""
                            if (txt.isNotEmpty()) {
                                val rPr = n.kid(A, "rPr")
                                val s = sb.length
                                sb.append(txt)
                                val sz = rPr?.getAttribute("sz")?.toDoubleOrNull() ?: defSz
                                sb.setSpan(AbsoluteSizeSpan(px(sz), false), s, sb.length, flag)
                                sb.setSpan(
                                    ForegroundColorSpan(colorIn(rPr?.kid(A, "solidFill")) ?: c.textColor),
                                    s, sb.length, flag
                                )
                                val bold = rPr?.getAttribute("b") == "1"
                                val ital = rPr?.getAttribute("i") == "1"
                                if (bold || ital) {
                                    val style = when {
                                        bold && ital -> Typeface.BOLD_ITALIC
                                        bold -> Typeface.BOLD
                                        else -> Typeface.ITALIC
                                    }
                                    sb.setSpan(StyleSpan(style), s, sb.length, flag)
                                }
                            }
                        }
                        "br" -> sb.append('\n')
                    }
                }
                n = n.nextSibling
            }

            if (!hasText) {
                val sz = p.kid(A, "endParaRPr")?.getAttribute("sz")?.toDoubleOrNull() ?: defSz
                val s = sb.length
                sb.append(" ")
                sb.setSpan(AbsoluteSizeSpan(px(sz), false), s, sb.length, flag)
            }
            if (pi < paras.size - 1) sb.append('\n')

            val al = when (pPr?.getAttribute("algn")) {
                "ctr" -> Layout.Alignment.ALIGN_CENTER
                "r" -> Layout.Alignment.ALIGN_OPPOSITE
                "l" -> Layout.Alignment.ALIGN_NORMAL
                else -> if (phType == "ctrTitle" || phType == "subTitle") Layout.Alignment.ALIGN_CENTER
                else Layout.Alignment.ALIGN_NORMAL
            }
            sb.setSpan(AlignmentSpan.Standard(al), start, sb.length, flag)
        }
        if (sb.isBlank()) return

        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
        tp.textSize = px(defSz).toFloat()
        tp.color = c.textColor
        val wPx = (rect.width() - li - ri).toInt().coerceAtLeast(1)
        val sl = StaticLayout.Builder.obtain(sb, 0, sb.length, tp, wPx).build()

        val availH = rect.height() - ti - bi
        val dy = when (bodyPr?.getAttribute("anchor")) {
            "ctr" -> (availH - sl.height) / 2f
            "b" -> availH - sl.height
            else -> 0f
        }
        c.canvas.save()
        c.canvas.translate(rect.left + li, rect.top + ti + dy)
        sl.draw(c.canvas)
        c.canvas.restore()
    }

    private fun drawPic(pic: Element, tf: Tf, c: Ctx) {
        val box = xfrmOf(pic.kid(P, "spPr")) ?: return
        val rid = pic.kid(P, "blipFill")?.kid(A, "blip")?.getAttributeNS(RN, "embed") ?: return
        val path = c.rels[rid] ?: return
        val entry = zip.getEntry(path) ?: return
        val rect = rectOf(box, tf, c)
        val bytes = zip.getInputStream(entry).use { it.readBytes() }

        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (rect.width() > 1 && o.outWidth / (sample * 2) >= rect.width()) sample *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = sample
        val bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2) ?: return
        c.canvas.drawBitmap(bm, null, rect, Paint(Paint.FILTER_BITMAP_FLAG))
        bm.recycle()
    }

    @Synchronized
    override fun close() {
        try { zip.close(); file.delete() } catch (_: Exception) {}
    }
}
