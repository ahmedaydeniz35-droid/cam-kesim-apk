package com.aydeniz.camkesim

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF38BDF8),
                    secondary = Color(0xFF10B981),
                    background = Color(0xFF0F172A),
                    surface = Color(0xFF1E293B),
                    onPrimary = Color(0xFF0F172A),
                    onBackground = Color(0xFFF8FAFC),
                    onSurface = Color(0xFFF8FAFC)
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CamKesimApp()
                }
            }
        }
    }
}

// --- Veri Modelleri ---
data class GlassInputRow(
    val id: Long,
    val width: Double,
    val height: Double,
    val qty: Int
)

data class ParsedDimCandidate(
    val width: Double,
    val height: Double,
    val qty: Int = 1,
    val rawLine: String
)

data class ParsedQuickEntry(
    val width: Double,
    val height: Double,
    val qty: Int
)

data class CutPiece(
    val label: String,
    val pozNumber: Int,
    val width: Double,
    val height: Double,
    val color: Color
)

data class PlacedPiece(
    val piece: CutPiece,
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double
)

data class CutLine(
    val x1: Double,
    val y1: Double,
    val x2: Double,
    val y2: Double
)

data class WasteRect(
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double
)

data class SheetResult(
    val sheetIndex: Int,
    val sheetW: Double,
    val sheetH: Double,
    val placed: List<PlacedPiece>,
    val cutLines: List<CutLine>,
    val wasteRects: List<WasteRect>
) {
    val usedArea: Double get() = placed.sumOf { it.w * it.h }
    val totalArea: Double get() = sheetW * sheetH
    val wastePercent: Double get() = if (totalArea > 0) ((totalArea - usedArea) / totalArea) * 100.0 else 0.0
}

private data class Strip(
    val y: Double,
    val height: Double,
    var cursorX: Double
)

private enum class KeypadTarget {
    NONE,
    COMBINED,
    QTY
}

// --- Yardımcı Fonksiyonlar ---
private fun parseDecimal(text: String): Double? {
    val normalized = text.trim().replace(",", ".")
    val value = normalized.toDoubleOrNull() ?: return null
    return if (value > 0.0) value else null
}

private fun fmt(v: Double): String {
    return if (abs(v - v.toLong()) < 1e-6) {
        v.toLong().toString()
    } else {
        String.format(Locale("tr", "TR"), "%.1f", v)
    }
}

private fun parseQuickEntry(combinedText: String, fallbackQtyText: String): ParsedQuickEntry? {
    val cleaned = combinedText
        .replace('×', 'x')
        .replace('X', 'x')
        .replace('*', 'x')
        .replace('/', 'x')
        .trim()

    if (cleaned.isEmpty()) return null

    val parts = cleaned.split(Regex("""\s+""")).filter { it.isNotBlank() }
    val dimsPart = parts.firstOrNull() ?: return null
    val dims = dimsPart.split("x")
    if (dims.size != 2) return null

    val w = parseDecimal(dims[0]) ?: return null
    val h = parseDecimal(dims[1]) ?: return null

    val qty = when {
        parts.size >= 2 -> parts[1].toIntOrNull()?.coerceAtLeast(1) ?: return null
        fallbackQtyText.isNotBlank() -> fallbackQtyText.toIntOrNull()?.coerceAtLeast(1) ?: 1
        else -> 1
    }
    return ParsedQuickEntry(w, h, qty)
}

private fun rotateBitmap(bitmap: Bitmap, degrees: Float): Bitmap {
    val deg = ((degrees % 360f) + 360f) % 360f
    if (deg == 0f) return bitmap
    val matrix = Matrix().apply { postRotate(deg) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

private fun loadBitmapFromUri(context: Context, uri: Uri): Bitmap? {
    return runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream)
        }
    }.getOrNull()
}

// --- Çizim Motoru (Ekran + JPG + PDF ortak) ---
private fun drawSheetOnCanvas(
    canvas: android.graphics.Canvas,
    sheet: SheetResult,
    leftOffset: Float,
    topOffset: Float,
    drawW: Float,
    drawH: Float
) {
    val scaleX = drawW / sheet.sheetW.toFloat()
    val scaleY = drawH / sheet.sheetH.toFloat()

    val bgPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.parseColor("#0F172A")
        style = android.graphics.Paint.Style.FILL
    }
    canvas.drawRect(leftOffset, topOffset, leftOffset + drawW, topOffset + drawH, bgPaint)

    val wastePaint = android.graphics.Paint().apply {
        color = android.graphics.Color.argb(190, 30, 41, 59)
        style = android.graphics.Paint.Style.FILL
    }
    val wasteLabelPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.argb(215, 226, 232, 240)
        textAlign = android.graphics.Paint.Align.CENTER
        isAntiAlias = true
        isFakeBoldText = true
    }
    val wasteDimPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.argb(175, 148, 163, 184)
        textAlign = android.graphics.Paint.Align.CENTER
        isAntiAlias = true
    }

    sheet.wasteRects.forEach { wr ->
        val l = leftOffset + (wr.x * scaleX).toFloat()
        val t = topOffset + (wr.y * scaleY).toFloat()
        val w = (wr.w * scaleX).toFloat()
        val h = (wr.h * scaleY).toFloat()
        canvas.drawRect(l, t, l + w, t + h, wastePaint)

        val minDim = min(w, h)
        if (minDim > 22f && max(w, h) > 46f) {
            val titleSize = (minDim * 0.25f).coerceIn(13f, 26f)
            val dimSize = (minDim * 0.18f).coerceIn(10f, 19f)
            wasteLabelPaint.textSize = titleSize
            wasteDimPaint.textSize = dimSize
            val cx = l + w / 2f
            val cy = t + h / 2f
            canvas.drawText("Fire", cx, cy - 2f, wasteLabelPaint)
            if (minDim > 40f) {
                canvas.drawText("${fmt(wr.w)}×${fmt(wr.h)}", cx, cy + dimSize + 2f, wasteDimPaint)
            }
        }
    }

    val pieceFillPaint = android.graphics.Paint().apply {
        style = android.graphics.Paint.Style.FILL
    }
    val pieceStrokePaint = android.graphics.Paint().apply {
        color = android.graphics.Color.WHITE
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2f
    }
    val labelPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.WHITE
        textAlign = android.graphics.Paint.Align.CENTER
        isAntiAlias = true
        isFakeBoldText = true
    }
    val dimPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.argb(235, 241, 245, 249)
        textAlign = android.graphics.Paint.Align.CENTER
        isAntiAlias = true
    }

    sheet.placed.forEach { pp ->
        val l = leftOffset + (pp.x * scaleX).toFloat()
        val t = topOffset + (pp.y * scaleY).toFloat()
        val w = (pp.w * scaleX).toFloat()
        val h = (pp.h * scaleY).toFloat()

        pieceFillPaint.color = pp.piece.color.copy(alpha = 0.88f).toArgb()
        canvas.drawRect(l, t, l + w, t + h, pieceFillPaint)
        canvas.drawRect(l, t, l + w, t + h, pieceStrokePaint)

        val minDim = min(w, h)
        if (minDim > 26f) {
            val titleSize = (minDim * 0.24f).coerceIn(16f, 34f)
            val dimSize = (minDim * 0.18f).coerceIn(12f, 24f)
            labelPaint.textSize = titleSize
            dimPaint.textSize = dimSize
            val cx = l + w / 2f
            val cy = t + h / 2f
            canvas.drawText(pp.piece.label, cx, cy - 2f, labelPaint)
            canvas.drawText("${fmt(pp.w)}×${fmt(pp.h)}", cx, cy + dimSize + 2f, dimPaint)
        }
    }

    val cutPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.parseColor("#FDE047")
        strokeWidth = 3f
        isAntiAlias = true
    }
    sheet.cutLines.forEach { line ->
        canvas.drawLine(
            leftOffset + (line.x1 * scaleX).toFloat(),
            topOffset + (line.y1 * scaleY).toFloat(),
            leftOffset + (line.x2 * scaleX).toFloat(),
            topOffset + (line.y2 * scaleY).toFloat(),
            cutPaint
        )
    }

    val borderPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.parseColor("#94A3B8")
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    canvas.drawRect(leftOffset, topOffset, leftOffset + drawW, topOffset + drawH, borderPaint)
}

private fun renderSheetBitmap(sheet: SheetResult, isDoubleGlass: Boolean): Bitmap {
    val bmpW = 1600
    val aspect = (sheet.sheetH / sheet.sheetW).coerceIn(0.35, 2.2)
    val headerH = 120
    val pad = 32
    val canvasH = (bmpW * aspect).toInt() + headerH + pad * 2

    val bitmap = Bitmap.createBitmap(bmpW, canvasH, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    canvas.drawColor(android.graphics.Color.parseColor("#0F172A"))

    val titlePaint = android.graphics.Paint().apply {
        color = android.graphics.Color.WHITE
        textSize = 36f
        isFakeBoldText = true
        isAntiAlias = true
    }
    val subPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.parseColor("#CBD5E1")
        textSize = 24f
        isAntiAlias = true
    }

    val modeText = if (isDoubleGlass) "Çift Cam" else "Tek Cam"
    val wasteStr = String.format(Locale("tr", "TR"), "%.1f", sheet.wastePercent)
    canvas.drawText(
        "Aydeniz Metal • Tabaka ${sheet.sheetIndex} (${fmt(sheet.sheetW)}×${fmt(sheet.sheetH)} cm)",
        pad.toFloat(),
        62f,
        titlePaint
    )
    canvas.drawText(
        "$modeText • ${sheet.placed.size} parça • Fire: %$wasteStr • Dönüş Yok",
        pad.toFloat(),
        98f,
        subPaint
    )

    drawSheetOnCanvas(
        canvas = canvas,
        sheet = sheet,
        leftOffset = pad.toFloat(),
        topOffset = headerH.toFloat(),
        drawW = (bmpW - pad * 2).toFloat(),
        drawH = (canvasH - headerH - pad).toFloat()
    )
    return bitmap
}

private fun saveSheetJpgToDevice(
    context: Context,
    sheet: SheetResult,
    isDoubleGlass: Boolean,
    onResult: (String) -> Unit
) {
    runCatching {
        val fileName = "cam_kesim_tabaka_${sheet.sheetIndex}_${System.currentTimeMillis()}.jpg"
        val bitmap = renderSheetBitmap(sheet, isDoubleGlass)

        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/CamKesim")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore kaydı açılamadı")
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            } ?: error("Çıktı akışı açılamadı")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "CamKesim"
            ).apply { mkdirs() }
            val file = File(dir, fileName)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
        }
        bitmap.recycle()
        onResult("Galeriye kaydedildi: Pictures/CamKesim/$fileName")
    }.onFailure {
        onResult("JPG kaydedilemedi: ${it.localizedMessage ?: "hata"}")
    }
}

private fun saveSheetsPdfToDevice(
    context: Context,
    sheets: List<SheetResult>,
    isDoubleGlass: Boolean,
    onResult: (String) -> Unit
) {
    runCatching {
        val fileName = "cam_kesim_plan_${System.currentTimeMillis()}.pdf"
        val pdf = PdfDocument()
        val pageW = 842
        val pageH = 595
        val margin = 28f

        val titlePaint = android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = 18f
            isFakeBoldText = true
            isAntiAlias = true
        }
        val subPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#CBD5E1")
            textSize = 12f
            isAntiAlias = true
        }

        sheets.forEachIndexed { idx, sheet ->
            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
            val page = pdf.startPage(pageInfo)
            val canvas = page.canvas

            canvas.drawColor(android.graphics.Color.parseColor("#0F172A"))
            val modeText = if (isDoubleGlass) "Çift Cam" else "Tek Cam"
            val wasteStr = String.format(Locale("tr", "TR"), "%.1f", sheet.wastePercent)
            canvas.drawText(
                "Aydeniz Metal — Tabaka ${sheet.sheetIndex}/${sheets.size} (${fmt(sheet.sheetW)}×${fmt(sheet.sheetH)} cm)",
                margin,
                margin + 18f,
                titlePaint
            )
            canvas.drawText(
                "$modeText • ${sheet.placed.size} parça • Fire: %$wasteStr • Boydan boya giyotin (dönüşsüz)",
                margin,
                margin + 38f,
                subPaint
            )

            val top = margin + 54f
            val availW = pageW - margin * 2f
            val availH = pageH - top - margin
            val ratio = (sheet.sheetW / sheet.sheetH).toFloat()

            val drawW: Float
            val drawH: Float
            if (availW / availH > ratio) {
                drawH = availH
                drawW = drawH * ratio
            } else {
                drawW = availW
                drawH = drawW / ratio
            }
            val left = margin + (availW - drawW) / 2f
            val finalTop = top + (availH - drawH) / 2f

            drawSheetOnCanvas(canvas, sheet, left, finalTop, drawW, drawH)
            pdf.finishPage(page)
        }

        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CamKesim")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Downloads kaydı açılamadı")
            resolver.openOutputStream(uri)?.use { out -> pdf.writeTo(out) }
                ?: error("PDF akışı açılamadı")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "CamKesim"
            ).apply { mkdirs() }
            val file = File(dir, fileName)
            FileOutputStream(file).use { out -> pdf.writeTo(out) }
        }
        pdf.close()

        onResult("İndirilenlere kaydedildi: Downloads/CamKesim/$fileName")
    }.onFailure {
        onResult("PDF kaydedilemedi: ${it.localizedMessage ?: "hata"}")
    }
}

private fun extractDimensionsFromOcrText(rawText: String): List<ParsedDimCandidate> {
    val results = mutableListOf<ParsedDimCandidate>()
    val seen = mutableSetOf<String>()

    val normalizedText = rawText
        .replace('×', 'x')
        .replace('X', 'x')
        .replace('*', 'x')
        .replace('/', 'x')

    val pairRegex = Regex("""(\d{1,3}(?:[.,]\d{1,2})?)\s*x\s*(\d{1,3}(?:[.,]\d{1,2})?)(?:\s*(?:adet|x|ad)?\s*(\d+))?""")

    normalizedText.lines().forEach { line ->
        val cleaned = line.trim()
        if (cleaned.isEmpty()) return@forEach
        pairRegex.findAll(cleaned).forEach { match ->
            val w = parseDecimal(match.groupValues[1])
            val h = parseDecimal(match.groupValues[2])
            val qty = match.groupValues.getOrNull(3)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            if (w != null && h != null) {
                val key = "${fmt(w)}x${fmt(h)}x$qty"
                if (seen.add(key)) {
                    results.add(ParsedDimCandidate(w, h, qty, cleaned))
                }
            }
        }
    }

    if (results.isEmpty()) {
        val nums = Regex("""\d{1,3}(?:[.,]\d{1,2})?""")
            .findAll(normalizedText)
            .mapNotNull { parseDecimal(it.value) }
            .toList()

        var i = 0
        while (i + 1 < nums.size) {
            val w = nums[i]
            val h = nums[i + 1]
            val key = "${fmt(w)}x${fmt(h)}x1"
            if (seen.add(key)) {
                results.add(ParsedDimCandidate(w, h, 1, "${fmt(w)}×${fmt(h)}"))
            }
            i += 2
        }
    }

    return results
}

private fun recognizeBestAngle(
    recognizer: TextRecognizer,
    bitmap: Bitmap,
    angles: List<Float> = listOf(0f, 90f, 270f),
    index: Int = 0,
    bestText: String = "",
    bestScore: Int = -1,
    onDone: (String) -> Unit
) {
    if (index >= angles.size) {
        onDone(bestText)
        return
    }

    val angle = angles[index]
    val candidateBitmap = if (angle == 0f) bitmap else rotateBitmap(bitmap, angle)
    val image = InputImage.fromBitmap(candidateBitmap, 0)

    recognizer.process(image)
        .addOnSuccessListener { visionText ->
            val text = visionText.text.trim()
            val dimsCount = extractDimensionsFromOcrText(text).size
            val digitCount = text.count { it.isDigit() }
            val score = dimsCount * 100 + digitCount

            val nextBestText = if (score > bestScore) text else bestText
            val nextBestScore = max(score, bestScore)

            if (dimsCount >= 2) {
                onDone(nextBestText)
            } else {
                recognizeBestAngle(recognizer, bitmap, angles, index + 1, nextBestText, nextBestScore, onDone)
            }
        }
        .addOnFailureListener {
            recognizeBestAngle(recognizer, bitmap, angles, index + 1, bestText, bestScore, onDone)
        }
}

private val pozColors = listOf(
    Color(0xFF0284C7),
    Color(0xFF059669),
    Color(0xFFD97706),
    Color(0xFF7C3AED),
    Color(0xFFDB2777),
    Color(0xFF0D9488),
    Color(0xFFDC2626),
    Color(0xFF4F46E5),
    Color(0xFF65A30D),
    Color(0xFFEA580C)
)

// --- Boydan Boya (Giyotin Şerit) Yerleşim: 0 Kerf, 90° Rotasyon YOK ---
private fun packSheetsGuillotineNoRotate(
    sheetW: Double,
    sheetH: Double,
    pieces: List<CutPiece>
): Pair<List<SheetResult>, List<CutPiece>> {
    val unplaceable = mutableListOf<CutPiece>()
    val remaining = mutableListOf<CutPiece>()

    for (p in pieces) {
        if (p.width <= sheetW + 1e-6 && p.height <= sheetH + 1e-6) {
            remaining.add(p)
        } else {
            unplaceable.add(p)
        }
    }

    remaining.sortWith(compareByDescending<CutPiece> { it.height }.thenByDescending { it.width })

    val sheets = mutableListOf<SheetResult>()

    while (remaining.isNotEmpty()) {
        val strips = mutableListOf<Strip>()
        val placed = mutableListOf<PlacedPiece>()
        val cutLines = mutableListOf<CutLine>()
        var usedY = 0.0

        val iter = remaining.iterator()
        while (iter.hasNext()) {
            val p = iter.next()

            var bestStripIdx = -1
            var bestHeightDiff = Double.MAX_VALUE
            for (i in strips.indices) {
                val s = strips[i]
                val freeW = sheetW - s.cursorX
                if (p.height <= s.height + 1e-6 && p.width <= freeW + 1e-6) {
                    val diff = s.height - p.height
                    if (diff < bestHeightDiff) {
                        bestHeightDiff = diff
                        bestStripIdx = i
                    }
                }
            }

            if (bestStripIdx != -1) {
                val s = strips[bestStripIdx]
                placed.add(PlacedPiece(p, s.cursorX, s.y, p.width, p.height))
                s.cursorX += p.width
                if (s.cursorX < sheetW - 1e-4) {
                    cutLines.add(CutLine(s.cursorX, s.y, s.cursorX, s.y + s.height))
                }
                iter.remove()
            } else if (usedY + p.height <= sheetH + 1e-6) {
                if (usedY > 1e-4) {
                    cutLines.add(CutLine(0.0, usedY, sheetW, usedY))
                }
                val newStrip = Strip(y = usedY, height = p.height, cursorX = 0.0)
                strips.add(newStrip)
                placed.add(PlacedPiece(p, 0.0, usedY, p.width, p.height))
                newStrip.cursorX = p.width
                usedY += p.height
                if (usedY < sheetH - 1e-4) {
                    cutLines.add(CutLine(0.0, usedY, sheetW, usedY))
                }
                if (newStrip.cursorX < sheetW - 1e-4) {
                    cutLines.add(CutLine(newStrip.cursorX, newStrip.y, newStrip.cursorX, newStrip.y + newStrip.height))
                }
                iter.remove()
            }
        }

        if (placed.isEmpty()) {
            unplaceable.addAll(remaining)
            remaining.clear()
            break
        }

        val wasteRects = mutableListOf<WasteRect>()
        for (s in strips) {
            val remW = sheetW - s.cursorX
            if (remW > 0.5 && s.height > 0.5) {
                wasteRects.add(WasteRect(s.cursorX, s.y, remW, s.height))
            }
        }
        val remH = sheetH - usedY
        if (remH > 0.5 && sheetW > 0.5) {
            wasteRects.add(WasteRect(0.0, usedY, sheetW, remH))
        }

        sheets.add(
            SheetResult(
                sheetIndex = sheets.size + 1,
                sheetW = sheetW,
                sheetH = sheetH,
                placed = placed,
                cutLines = cutLines,
                wasteRects = wasteRects
            )
        )
    }

    return sheets to unplaceable
}

// --- Ana Arayüz ---
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CamKesimApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("cam_kesim_prefs", Context.MODE_PRIVATE) }

    var sheetW by remember { mutableStateOf(prefs.getString("sheet_w", "321")?.toDoubleOrNull() ?: 321.0) }
    var sheetH by remember { mutableStateOf(prefs.getString("sheet_h", "225")?.toDoubleOrNull() ?: 225.0) }
    var isDoubleGlass by remember { mutableStateOf(prefs.getBoolean("is_double_glass", true)) }

    var showSettings by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var combinedInput by remember { mutableStateOf("") }
    var inputQty by remember { mutableStateOf("1") }
    var qtyTouched by remember { mutableStateOf(false) }
    var activeKeypad by remember { mutableStateOf(KeypadTarget.NONE) }
    var inputError by remember { mutableStateOf<String?>(null) }

    val glassRows = remember { mutableStateListOf<GlassInputRow>() }
    var resultSheets by remember { mutableStateOf<List<SheetResult>>(emptyList()) }
    var unplaceablePieces by remember { mutableStateOf<List<CutPiece>>(emptyList()) }

    var photoUri by remember { mutableStateOf<Uri?>(null) }
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var photoBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isRecognizing by remember { mutableStateOf(false) }
    var ocrRawText by remember { mutableStateOf("") }
    val ocrCandidates = remember { mutableStateListOf<ParsedDimCandidate>() }

    val recognizer = remember { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    DisposableEffect(Unit) {
        onDispose { recognizer.close() }
    }

    fun applyOcrText(text: String) {
        ocrRawText = text
        val found = extractDimensionsFromOcrText(text)
        ocrCandidates.clear()
        ocrCandidates.addAll(found)
    }

    fun runOcrAuto(bitmap: Bitmap) {
        isRecognizing = true
        recognizeBestAngle(recognizer, bitmap) { text ->
            applyOcrText(text)
            isRecognizing = false
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            val captured = pendingUri
            photoUri = captured
            val bmp = captured?.let { loadBitmapFromUri(context, it) }
            photoBitmap = bmp
            if (bmp != null) {
                runOcrAuto(bmp)
            }
        }
    }

    fun launchCamera() {
        val imagesDir = File(context.cacheDir, "images").apply { mkdirs() }
        val imageFile = File(imagesDir, "cam_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            imageFile
        )
        pendingUri = uri
        takePictureLauncher.launch(uri)
    }

    fun addCurrentInput(): Boolean {
        val parsed = parseQuickEntry(combinedInput, inputQty)
        if (parsed == null) {
            inputError = "Örn: 60×84 veya 43×72,6 2 girin"
            return false
        }
        glassRows.add(
            GlassInputRow(
                id = System.nanoTime(),
                width = parsed.width,
                height = parsed.height,
                qty = parsed.qty
            )
        )
        combinedInput = ""
        inputQty = "1"
        qtyTouched = false
        inputError = null
        return true
    }

    fun onKeypadToken(token: String) {
        inputError = null
        when (activeKeypad) {
            KeypadTarget.COMBINED -> {
                when (token) {
                    "BACK" -> if (combinedInput.isNotEmpty()) combinedInput = combinedInput.dropLast(1)
                    "SPACE" -> if (combinedInput.isNotEmpty() && !combinedInput.endsWith(" ")) combinedInput += " "
                    "MUL" -> if (combinedInput.isNotEmpty() && !combinedInput.contains("×") && !combinedInput.endsWith(" ")) {
                        combinedInput += "×"
                    }
                    "COMMA" -> {
                        val lastToken = combinedInput.substringAfterLast(" ").substringAfterLast("×")
                        if (!lastToken.contains(",")) {
                            combinedInput += if (lastToken.isEmpty()) "0," else ","
                        }
                    }
                    else -> combinedInput += token
                }
            }
            KeypadTarget.QTY -> {
                when (token) {
                    "BACK" -> {
                        qtyTouched = true
                        inputQty = if (inputQty.length > 1) inputQty.dropLast(1) else "1"
                    }
                    "SPACE", "MUL", "COMMA" -> Unit
                    else -> {
                        inputQty = if (!qtyTouched) token else inputQty + token
                        qtyTouched = true
                    }
                }
            }
            KeypadTarget.NONE -> Unit
        }
    }

    fun calculate() {
        val pieces = mutableListOf<CutPiece>()
        var currentPoz = 1
        glassRows.forEach { row ->
            repeat(row.qty) {
                val color = pozColors[(currentPoz - 1) % pozColors.size]
                val label = "Poz $currentPoz"
                if (isDoubleGlass) {
                    pieces.add(CutPiece(label, currentPoz, row.width, row.height, color))
                    pieces.add(CutPiece(label, currentPoz, row.width, row.height, color))
                } else {
                    pieces.add(CutPiece(label, currentPoz, row.width, row.height, color))
                }
                currentPoz++
            }
        }
        val (sheets, unplaceable) = packSheetsGuillotineNoRotate(sheetW, sheetH, pieces)
        resultSheets = sheets
        unplaceablePieces = unplaceable
        statusMessage = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Cam Kesim Optimizasyonu", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "Plaka: ${fmt(sheetW)}×${fmt(sheetH)} cm • ${if (isDoubleGlass) "Çift Cam" else "Tek Cam"} • Dönüş Yok",
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { launchCamera() }) {
                        Icon(Icons.Default.CameraAlt, contentDescription = "Kamera")
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Ayarlar")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        bottomBar = {
            if (activeKeypad != KeypadTarget.NONE) {
                NumericCutKeypad(
                    target = activeKeypad,
                    onToken = { onKeypadToken(it) },
                    onAdd = { addCurrentInput() },
                    onClose = { activeKeypad = KeypadTarget.NONE }
                )
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (statusMessage != null) {
                item {
                    Text(
                        statusMessage!!,
                        fontSize = 12.sp,
                        color = Color(0xFF34D399),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF064E3B), RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            if (photoBitmap != null) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Çekilen Fotoğraf", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    IconButton(onClick = {
                                        val rotated = rotateBitmap(photoBitmap!!, 90f)
                                        photoBitmap = rotated
                                        isRecognizing = true
                                        recognizeBestAngle(recognizer, rotated, listOf(0f)) { text ->
                                            applyOcrText(text)
                                            isRecognizing = false
                                        }
                                    }) {
                                        Icon(Icons.Default.RotateRight, contentDescription = "90° Döndür")
                                    }
                                    IconButton(onClick = { runOcrAuto(photoBitmap!!) }) {
                                        Icon(Icons.Default.Refresh, contentDescription = "Yeniden Tara")
                                    }
                                    TextButton(onClick = {
                                        photoBitmap = null
                                        photoUri = null
                                        ocrRawText = ""
                                        ocrCandidates.clear()
                                    }) {
                                        Text("Kaldır", color = Color(0xFFF87171), fontSize = 12.sp)
                                    }
                                }
                            }
                            Image(
                                bitmap = photoBitmap!!.asImageBitmap(),
                                contentDescription = "Kamera önizleme",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(190.dp)
                                    .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                                    .clip(RoundedCornerShape(8.dp))
                            )

                            if (isRecognizing) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Text("Açılar taranıyor...", fontSize = 12.sp, color = Color(0xFF94A3B8))
                                }
                            } else {
                                OutlinedTextField(
                                    value = ocrRawText,
                                    onValueChange = { ocrRawText = it },
                                    label = { Text("Okunan Ham Metin (düzeltilebilir)") },
                                    modifier = Modifier.fillMaxWidth(),
                                    minLines = 2,
                                    maxLines = 4
                                )
                                Button(
                                    onClick = { applyOcrText(ocrRawText) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Metinden Ölçü Çıkar")
                                }

                                if (ocrCandidates.isNotEmpty()) {
                                    Text(
                                        "Aday Ölçüler:",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF34D399)
                                    )
                                    ocrCandidates.forEach { cand ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "${fmt(cand.width)} × ${fmt(cand.height)} cm (${cand.qty} adet)",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                            TextButton(
                                                onClick = {
                                                    glassRows.add(
                                                        GlassInputRow(
                                                            id = System.nanoTime(),
                                                            width = cand.width,
                                                            height = cand.height,
                                                            qty = cand.qty
                                                        )
                                                    )
                                                    ocrCandidates.remove(cand)
                                                }
                                            ) {
                                                Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("Ekle", fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            ocrCandidates.forEach { cand ->
                                                glassRows.add(
                                                    GlassInputRow(
                                                        id = System.nanoTime() + glassRows.size,
                                                        width = cand.width,
                                                        height = cand.height,
                                                        qty = cand.qty
                                                    )
                                                )
                                            }
                                            ocrCandidates.clear()
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Tüm Adayları Listeye Aktar")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Cam Ölçüsü Ekle (cm — dönüşsüz)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(modifier = Modifier.weight(1f)) {
                                OutlinedTextField(
                                    value = combinedInput,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text("En × Boy") },
                                    placeholder = { Text("60×84 2") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(
                                            width = if (activeKeypad == KeypadTarget.COMBINED) 2.dp else 0.dp,
                                            color = if (activeKeypad == KeypadTarget.COMBINED) MaterialTheme.colorScheme.primary else Color.Transparent,
                                            shape = RoundedCornerShape(4.dp)
                                        )
                                )
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            activeKeypad = KeypadTarget.COMBINED
                                            inputError = null
                                        }
                                )
                            }

                            Box(modifier = Modifier.width(84.dp)) {
                                OutlinedTextField(
                                    value = inputQty,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text("Adet") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .border(
                                            width = if (activeKeypad == KeypadTarget.QTY) 2.dp else 0.dp,
                                            color = if (activeKeypad == KeypadTarget.QTY) MaterialTheme.colorScheme.primary else Color.Transparent,
                                            shape = RoundedCornerShape(4.dp)
                                        )
                                )
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) {
                                            activeKeypad = KeypadTarget.QTY
                                            qtyTouched = false
                                            inputError = null
                                        }
                                )
                            }
                        }
                        if (inputError != null) {
                            Text(inputError!!, color = Color(0xFFF87171), fontSize = 12.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { addCurrentInput() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Ekle")
                            }
                            Button(
                                onClick = {
                                    activeKeypad = KeypadTarget.NONE
                                    calculate()
                                },
                                enabled = glassRows.isNotEmpty(),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Hesapla")
                            }
                        }
                    }
                }
            }

            if (glassRows.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Girilen Ölçüler (${glassRows.sumOf { it.qty }} Poz)", fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = {
                            glassRows.clear()
                            resultSheets = emptyList()
                            unplaceablePieces = emptyList()
                        }) {
                            Text("Tümünü Temizle", color = Color(0xFFF87171), fontSize = 12.sp)
                        }
                    }
                }

                var runningPoz = 1
                val rowPozRanges = glassRows.map { row ->
                    val start = runningPoz
                    val end = runningPoz + row.qty - 1
                    runningPoz += row.qty
                    if (start == end) "Poz $start" else "Poz $start - $end"
                }

                itemsIndexed(glassRows, key = { _, item -> item.id }) { idx, row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(rowPozRanges[idx], fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text(
                                "${fmt(row.width)} × ${fmt(row.height)} cm  •  ${row.qty} adet" +
                                        if (isDoubleGlass) " (${row.qty * 2} parça)" else "",
                                fontSize = 13.sp,
                                color = Color(0xFFCBD5E1)
                            )
                        }
                        IconButton(onClick = { glassRows.removeAt(idx) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Sil", tint = Color(0xFFF87171))
                        }
                    }
                }
            }

            if (unplaceablePieces.isNotEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF7F1D1D)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Plakaya Sığmayan Parçalar Var!", fontWeight = FontWeight.Bold, color = Color.White)
                            unplaceablePieces.distinctBy { it.label }.forEach {
                                Text(
                                    "${it.label}: ${fmt(it.width)}×${fmt(it.height)} cm",
                                    fontSize = 12.sp,
                                    color = Color(0xFFFECACA)
                                )
                            }
                        }
                    }
                }
            }

            if (resultSheets.isNotEmpty()) {
                item {
                    val totalWaste = resultSheets.map { it.wastePercent }.average()
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0C4A6E)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text("Toplam Tabaka", fontSize = 12.sp, color = Color(0xFFBAE6FD))
                                    Text("${resultSheets.size} Adet", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("Ortalama Fire", fontSize = 12.sp, color = Color(0xFFBAE6FD))
                                    Text(
                                        "%${String.format(Locale("tr", "TR"), "%.1f", totalWaste)}",
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF34D399)
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    saveSheetsPdfToDevice(context, resultSheets, isDoubleGlass) { msg ->
                                        statusMessage = msg
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Tüm Tabakaları PDF Kaydet")
                            }
                        }
                    }
                }

                itemsIndexed(resultSheets) { _, sheet ->
                    SheetCard(
                        sheet = sheet,
                        onExportJpg = {
                            saveSheetJpgToDevice(context, sheet, isDoubleGlass) { msg ->
                                statusMessage = msg
                            }
                        }
                    )
                }
            }
        }
    }

    if (showSettings) {
        var tempW by remember { mutableStateOf(fmt(sheetW)) }
        var tempH by remember { mutableStateOf(fmt(sheetH)) }
        var tempDouble by remember { mutableStateOf(isDoubleGlass) }
        var err by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Plaka ve Kesim Ayarları") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = tempW,
                        onValueChange = { tempW = it; err = null },
                        label = { Text("Plaka Eni (cm)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    OutlinedTextField(
                        value = tempH,
                        onValueChange = { tempH = it; err = null },
                        label = { Text("Plaka Boyu (cm)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    if (err != null) {
                        Text(err!!, color = Color(0xFFF87171), fontSize = 12.sp)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Çift Cam (Isıcam)", fontWeight = FontWeight.SemiBold)
                            Text(
                                if (tempDouble) "Her pozdan 2 parça çıkar" else "Tek cam (1 parça)",
                                fontSize = 12.sp,
                                color = Color(0xFF94A3B8)
                            )
                        }
                        Switch(checked = tempDouble, onCheckedChange = { tempDouble = it })
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val nw = parseDecimal(tempW)
                    val nh = parseDecimal(tempH)
                    if (nw == null || nh == null) {
                        err = "Geçerli plaka ebatı girin"
                    } else {
                        sheetW = nw
                        sheetH = nh
                        isDoubleGlass = tempDouble
                        prefs.edit()
                            .putString("sheet_w", nw.toString())
                            .putString("sheet_h", nh.toString())
                            .putBoolean("is_double_glass", tempDouble)
                            .apply()
                        if (glassRows.isNotEmpty()) calculate()
                        showSettings = false
                    }
                }) {
                    Text("Kaydet")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSettings = false }) { Text("İptal") }
            }
        )
    }
}

@Composable
private fun NumericCutKeypad(
    target: KeypadTarget,
    onToken: (String) -> Unit,
    onAdd: () -> Unit,
    onClose: () -> Unit
) {
    Surface(
        color = Color(0xFF0B1220),
        tonalElevation = 8.dp,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF334155))
    ) {
        Column(
            modifier = Modifier
                .navigationBarsPadding()
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                KeypadKey("×", Modifier.weight(1f), Color(0xFF0369A1), enabled = target == KeypadTarget.COMBINED) {
                    onToken("MUL")
                }
                KeypadKey("Boşluk", Modifier.weight(1.4f), Color(0xFF334155), enabled = target == KeypadTarget.COMBINED) {
                    onToken("SPACE")
                }
                KeypadKey(",", Modifier.weight(0.9f), Color(0xFF334155), enabled = target == KeypadTarget.COMBINED) {
                    onToken("COMMA")
                }
                Surface(
                    color = Color(0xFF1E293B),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .weight(0.9f)
                        .height(44.dp)
                        .clickable { onToken("BACK") }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Sil", tint = Color.White)
                    }
                }
                Surface(
                    color = Color(0xFF1E293B),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .width(48.dp)
                        .height(44.dp)
                        .clickable { onClose() }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.KeyboardHide, contentDescription = "Kapat", tint = Color(0xFF94A3B8))
                    }
                }
            }

            val rows = listOf(
                listOf("7", "8", "9"),
                listOf("4", "5", "6"),
                listOf("1", "2", "3")
            )
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    row.forEach { digit ->
                        KeypadKey(digit, Modifier.weight(1f), Color(0xFF1E293B)) {
                            onToken(digit)
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                KeypadKey("0", Modifier.weight(1f), Color(0xFF1E293B)) { onToken("0") }
                KeypadKey("Ekle", Modifier.weight(2f), Color(0xFF059669)) { onAdd() }
            }
        }
    }
}

@Composable
private fun KeypadKey(
    label: String,
    modifier: Modifier,
    containerColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        color = if (enabled) containerColor else containerColor.copy(alpha = 0.35f),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier
            .height(46.dp)
            .clickable(enabled = enabled) { onClick() }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                color = if (enabled) Color.White else Color(0xFF94A3B8),
                fontSize = if (label.length > 2) 14.sp else 19.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun SheetCard(sheet: SheetResult, onExportJpg: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Tabaka ${sheet.sheetIndex}", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        "${sheet.placed.size} parça • Fire: %${String.format(Locale("tr", "TR"), "%.1f", sheet.wastePercent)}",
                        fontSize = 13.sp,
                        color = Color(0xFF94A3B8)
                    )
                }
                OutlinedButton(onClick = onExportJpg) {
                    Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("JPG", fontSize = 12.sp)
                }
            }

            val aspectRatio = (sheet.sheetW / sheet.sheetH).toFloat().coerceIn(0.4f, 3.0f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspectRatio)
                    .background(Color(0xFF0F172A), RoundedCornerShape(6.dp))
                    .border(1.dp, Color(0xFF475569), RoundedCornerShape(6.dp))
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawSheetOnCanvas(
                        canvas = drawContext.canvas.nativeCanvas,
                        sheet = sheet,
                        leftOffset = 0f,
                        topOffset = 0f,
                        drawW = size.width,
                        drawH = size.height
                    )
                }
            }
        }
    }
}
