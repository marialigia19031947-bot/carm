package com.carm.camara

import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabel
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

enum class SceneType(val label: String) {
    NONE("Analizando…"),
    CAR("Coche"),
    PERSON("Persona"),
    LANDSCAPE("Paisaje"),
    OTHER("Escena general")
}

/** Rectángulo con coordenadas normalizadas (0..1) respecto a la pantalla. */
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val cx: Float get() = (left + right) / 2f
    val cy: Float get() = (top + bottom) / 2f
    val area: Float get() = (right - left) * (bottom - top)
}

data class SceneResult(
    val type: SceneType,
    val subject: NormRect?,
    val horizonY: Float?,
    /** Cuántas «pasos de luz» (EV) habría que subir (+) o bajar (-) para exponer bien. */
    val evError: Float? = null,
    /** Texto de diagnóstico que se muestra en pantalla. */
    val debug: String = ""
)

data class Guide(
    val hint: String,
    val ok: Boolean,
    val targetX: Float? = null,
    val targetY: Float? = null
)

private const val THIRD_1 = 1f / 3f
private const val THIRD_2 = 2f / 3f

private fun nearestThird(v: Float): Float =
    if (abs(v - THIRD_1) <= abs(v - THIRD_2)) THIRD_1 else THIRD_2

private fun direction(dx: Float, dy: Float, tol: Float): String? {
    val parts = mutableListOf<String>()
    // Si el sujeto debe moverse a la derecha en pantalla, hay que girar el móvil a la izquierda.
    if (dx > tol) parts.add("gira a la izquierda") else if (dx < -tol) parts.add("gira a la derecha")
    // Si debe bajar en pantalla, hay que inclinar el móvil hacia arriba.
    if (dy > tol) parts.add("inclina hacia arriba") else if (dy < -tol) parts.add("inclina hacia abajo")
    if (parts.isEmpty()) return null
    return parts.joinToString(" y ").replaceFirstChar { it.uppercase() }
}

fun computeGuide(r: SceneResult): Guide {
    val tol = 0.06f
    if (r.type == SceneType.NONE) return Guide("Analizando…", false)

    if (r.type == SceneType.LANDSCAPE) {
        val hy = r.horizonY ?: return Guide("Busca un horizonte claro", false)
        val ty = nearestThird(hy)
        val text = direction(0f, ty - hy, tol)
        return if (text == null) {
            Guide("✓ Horizonte bien colocado", true, null, ty)
        } else {
            Guide("$text (horizonte)", false, null, ty)
        }
    }

    val s = r.subject
    if (s == null) {
        val msg = when (r.type) {
            SceneType.CAR -> "Apunta al coche"
            SceneType.PERSON -> "No veo a la persona completa"
            else -> "Sin sujeto claro"
        }
        return Guide(msg, false)
    }

    val tx = nearestThird(s.cx)
    val ty = nearestThird(s.cy)
    val text = direction(tx - s.cx, ty - s.cy, tol)
    return if (text == null) {
        Guide("✓ Buen encuadre", true, tx, ty)
    } else {
        Guide(text, false, tx, ty)
    }
}

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

/** Suaviza el resultado nuevo con el anterior para que la marca no tiemble. */
fun smooth(prev: SceneResult, new: SceneResult): SceneResult {
    val ps = prev.subject
    val ns = new.subject
    val s = if (ps != null && ns != null) {
        NormRect(
            lerp(ps.left, ns.left, 0.6f),
            lerp(ps.top, ns.top, 0.6f),
            lerp(ps.right, ns.right, 0.6f),
            lerp(ps.bottom, ns.bottom, 0.6f)
        )
    } else ns
    val ph = prev.horizonY
    val nh = new.horizonY
    val h = if (ph != null && nh != null) lerp(ph, nh, 0.6f) else nh
    return new.copy(subject = s, horizonY = h)
}

class SceneAnalyzer {

    private val labeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder().setConfidenceThreshold(0.5f).build()
    )
    private val detector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
            .enableMultipleObjects()
            .build()
    )

    @Volatile
    var busy = false
        private set

    fun close() {
        labeler.close()
        detector.close()
    }

    /** Analiza el fotograma. onResult se llama en el hilo principal. */
    fun analyze(bitmap: Bitmap, onResult: (SceneResult) -> Unit) {
        busy = true
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val grid = makeGrid(bitmap)
            val horizon = findHorizon(grid)
            var labels: List<ImageLabel>? = null
            var objects: List<DetectedObject>? = null
            var errors = ""

            fun finish() {
                val l = labels
                val o = objects
                if (l != null && o != null) {
                    val result = buildResult(bitmap, l, o, horizon, grid, errors)
                    busy = false
                    onResult(result)
                }
            }

            labeler.process(image)
                .addOnSuccessListener { labels = it; finish() }
                .addOnFailureListener {
                    errors += " ERR-etiq:${it.message}"
                    labels = emptyList()
                    finish()
                }
            detector.process(image)
                .addOnSuccessListener { objects = it; finish() }
                .addOnFailureListener {
                    errors += " ERR-obj:${it.message}"
                    objects = emptyList()
                    finish()
                }
        } catch (e: Throwable) {
            busy = false
            onResult(
                SceneResult(
                    SceneType.OTHER, null, null, null,
                    "FALLO análisis: ${e.javaClass.simpleName} ${e.message}"
                )
            )
        }
    }

    private val carWords = setOf(
        "car", "vehicle", "sports car", "supercar", "automotive design", "wheel", "tire",
        "motor vehicle", "land vehicle", "luxury vehicle", "race car", "van", "truck", "motorcycle"
    )
    private val personWords = setOf(
        "person", "face", "selfie", "smile", "head", "skin", "hair", "beard", "portrait"
    )
    private val landscapeWords = setOf(
        "sky", "cloud", "mountain", "sea", "ocean", "beach", "lake", "horizon", "landscape",
        "nature", "sunset", "sunrise", "field", "hill", "valley", "coast", "shore", "water",
        "grassland", "meadow", "forest", "sand", "desert", "cliff", "dusk", "dawn"
    )

    private fun buildResult(
        bitmap: Bitmap,
        labels: List<ImageLabel>,
        objects: List<DetectedObject>,
        horizon: Float?,
        grid: Grid,
        errors: String
    ): SceneResult {
        var car = 0f
        var person = 0f
        var landscape = 0f
        for (l in labels) {
            val t = l.text.lowercase()
            when {
                t in carWords -> car = maxOf(car, l.confidence)
                t in personWords -> person = maxOf(person, l.confidence)
                t in landscapeWords -> landscape = maxOf(landscape, l.confidence)
            }
        }
        val best = maxOf(car, person, landscape)
        val type = when {
            best <= 0f -> SceneType.OTHER
            best == car -> SceneType.CAR
            best == person -> SceneType.PERSON
            else -> SceneType.LANDSCAPE
        }

        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val subject = objects
            .map {
                val b = it.boundingBox
                NormRect(
                    (b.left / w).coerceIn(0f, 1f),
                    (b.top / h).coerceIn(0f, 1f),
                    (b.right / w).coerceIn(0f, 1f),
                    (b.bottom / h).coerceIn(0f, 1f)
                )
            }
            .filter { it.area in 0.02f..0.85f }
            .maxByOrNull { it.area - 0.6f * hypot(it.cx - 0.5f, it.cy - 0.5f) }

        val top = labels.sortedByDescending { it.confidence }.take(3)
            .joinToString { "${it.text} ${(it.confidence * 100).toInt()}%" }
        val hz = if (horizon != null) "%.2f".format(horizon) else "-"
        val dbg = "etiq=[$top] obj=${objects.size} hor=$hz$errors"
        return SceneResult(type, subject, horizon, exposureError(grid, type, subject), dbg)
    }

    private class Grid(val w: Int, val h: Int, val luma: FloatArray)

    private fun makeGrid(bmp: Bitmap): Grid {
        val w = 64
        val h = (w * bmp.height / bmp.width.toFloat()).toInt().coerceAtLeast(16)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        small.recycle()
        val luma = FloatArray(w * h) {
            val c = px[it]
            0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
        }
        return Grid(w, h, luma)
    }

    /** Busca la línea de mayor cambio de brillo (cielo/suelo). Devuelve 0..1 o null. */
    private fun findHorizon(g: Grid): Float? {
        val rows = FloatArray(g.h)
        for (y in 0 until g.h) {
            var sum = 0f
            for (x in 0 until g.w) sum += g.luma[y * g.w + x]
            rows[y] = sum / g.w
        }
        val k = (g.h / 20).coerceAtLeast(3)
        var best = -1f
        var bestY = -1
        for (y in k until g.h - k) {
            var above = 0f
            var below = 0f
            for (i in 1..k) {
                above += rows[y - i]
                below += rows[y + i - 1]
            }
            val d = abs(above / k - below / k)
            if (d > best) {
                best = d
                bestY = y
            }
        }
        val minY = (g.h * 0.15f).toInt()
        val maxY = (g.h * 0.85f).toInt()
        return if (best > 22f && bestY in minY..maxY) bestY / g.h.toFloat() else null
    }

    /**
     * Calcula cuántos pasos de luz (EV) faltan o sobran según el tipo de escena.
     * Mide el sujeto (si lo hay) y el conjunto, y protege las luces altas (cielo quemado).
     */
    private fun exposureError(g: Grid, type: SceneType, subject: NormRect?): Float {
        var sum = 0f
        var hi = 0
        var lo = 0
        for (v in g.luma) {
            sum += v
            if (v > 245f) hi++
            if (v < 12f) lo++
        }
        val n = g.luma.size.toFloat()
        val frameMean = sum / n
        val hiFrac = hi / n
        val loFrac = lo / n

        var measured = frameMean
        if (subject != null && type != SceneType.LANDSCAPE) {
            val x0 = (subject.left * g.w).toInt().coerceIn(0, g.w - 1)
            val x1 = (subject.right * g.w).toInt().coerceIn(x0 + 1, g.w)
            val y0 = (subject.top * g.h).toInt().coerceIn(0, g.h - 1)
            val y1 = (subject.bottom * g.h).toInt().coerceIn(y0 + 1, g.h)
            var s2 = 0f
            var c2 = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                s2 += g.luma[y * g.w + x]
                c2++
            }
            if (c2 >= 4) measured = 0.6f * (s2 / c2) + 0.4f * frameMean
        }

        val target = when (type) {
            SceneType.CAR -> 105f
            SceneType.PERSON -> 120f
            SceneType.LANDSCAPE -> 110f
            else -> 115f
        }

        // El brillo de la imagen está en escala gamma (~2,2): se pasa a pasos de luz.
        var ev = 2.2f * (ln(target / measured.coerceAtLeast(8f)) / ln(2f))

        // Cielo o luces quemadas: bajar. Escena muy oscura sin luces fuertes: subir un poco.
        if (hiFrac > 0.05f) {
            ev = minOf(ev, 0f) - ((hiFrac - 0.05f) * 4f).coerceAtMost(1f)
        } else if (loFrac > 0.4f && hiFrac < 0.02f) {
            ev = maxOf(ev, 0.3f)
        }
        return ev.coerceIn(-3f, 3f)
    }
}
