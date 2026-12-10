package com.familyvault.app.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import com.familyvault.app.crypto.VaultCryptoManager
import com.familyvault.app.domain.DocumentParserEngine
import com.familyvault.app.domain.NameResolutionEngine
import com.familyvault.app.domain.ParsedDocumentPayload
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max

data class EncryptedPageAttachment(
    val pageOrder: Int,
    val encryptedFilePath: String,
    val sha256Hash: String
)

data class ScanExecutionResult(
    val parsedPayload: ParsedDocumentPayload,
    val qualityReport: String,
    val attachments: List<EncryptedPageAttachment>,
    val encryptedFilePath: String,
    val sha256Hash: String,
    val qrVerified: Boolean,
    val ocrConfidence: Double? = null,
    val textLength: Int = 0
)

object ScanAndVoiceProcessor {

    private data class SpatialLine(
        val text: String,
        val box: Rect,
        val centerY: Int,
        val centerX: Int,
        val height: Int,
        val width: Int
    )

    suspend fun processScannedDocumentUri(
        context: Context,
        imageUri: Uri,
        cryptoManager: VaultCryptoManager
    ): ScanExecutionResult = processScannedDocumentPages(context, listOf(imageUri), cryptoManager)

    /** Camera / gallery pages: decoded with EXIF orientation and memory-safe down-sampling. */
    suspend fun processScannedDocumentPages(
        context: Context,
        imageUris: List<Uri>,
        cryptoManager: VaultCryptoManager
    ): ScanExecutionResult {
        val appContext = context.applicationContext
        return processPages(appContext, imageUris.size, { i -> PageDecoder.decodeImage(appContext, imageUris[i]) }, cryptoManager, "scan")
    }

    /**
     * Shared OCR pipeline for the camera scanner and the folder import. Pages are loaded one at a
     * time (so a 10-page PDF never sits in memory at once), auto-rotated, OCR'd in two passes,
     * merged without near-duplicate lines, then re-encoded as WebP and encrypted into the vault.
     */
    suspend fun processPages(
        context: Context,
        pageCount: Int,
        loadPage: (Int) -> Bitmap?,
        cryptoManager: VaultCryptoManager,
        filePrefix: String
    ): ScanExecutionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val barcodeScanner = BarcodeScanning.getClient()

        val allOrderedLines = mutableListOf<String>()
        val qrHints = mutableListOf<String>()
        val spatialHints = mutableListOf<String>()
        val encryptedAttachments = mutableListOf<EncryptedPageAttachment>()
        val vaultDir = File(appContext.filesDir, com.familyvault.app.data.local.VaultDatabase.VAULT_SCAN_DIR).apply { mkdirs() }
        var confWeighted = 0.0
        var confChars = 0
        val stamp = System.currentTimeMillis()

        try {
            for (idx in 0 until pageCount) {
                val rawBmp = try { loadPage(idx) } catch (_: OutOfMemoryError) { null } ?: continue
                val normBmp = scaleBitmap(rawBmp)
                if (normBmp !== rawBmp) rawBmp.recycle()

                val page = recognizeBestOrientation(textRecognizer, normBmp)
                val upright = if (page.rotation == 0) normBmp else rotate(normBmp, page.rotation)

                val barcodes: List<Barcode> = try {
                    barcodeScanner.process(InputImage.fromBitmap(upright, 0)).awaitTask()
                } catch (_: Throwable) {
                    emptyList()
                }
                barcodes.mapNotNull { it.rawValue }.forEach { qrHints.add(decodeQrPayload(it)) }

                spatialHints.addAll(page.hints)
                mergeWithoutNearDuplicates(allOrderedLines, page.lines)
                if (page.confidence != null) {
                    confWeighted += page.confidence * page.charCount
                    confChars += page.charCount
                }

                val out = ByteArrayOutputStream()
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                upright.compress(fmt, 90, out)
                val destFile = File(vaultDir, "${filePrefix}_${stamp}_${System.nanoTime()}_p${idx + 1}.enc")
                val sha = cryptoManager.encryptStreamToVaultFile(
                    ByteArrayInputStream(out.toByteArray()),
                    destFile,
                    VaultCryptoManager.SCAN_AAD
                )
                encryptedAttachments.add(EncryptedPageAttachment(encryptedAttachments.size + 1, destFile.absolutePath, sha))
                if (upright !== normBmp) upright.recycle()
                normBmp.recycle()
            }
        } catch (t: Throwable) {
            // Never leave half-written encrypted pages behind.
            encryptedAttachments.forEach { File(it.encryptedFilePath).delete() }
            throw t
        } finally {
            try { textRecognizer.close() } catch (_: Throwable) {}
            try { barcodeScanner.close() } catch (_: Throwable) {}
        }

        val fullMergedInput = buildString {
            if (qrHints.isNotEmpty()) appendLine(qrHints.distinct().joinToString("\n"))
            if (spatialHints.isNotEmpty()) appendLine(spatialHints.distinct().joinToString("\n"))
            allOrderedLines.forEach { appendLine(it) }
        }.trim()

        val parsed = DocumentParserEngine.parseDocumentText(
            fullMergedInput.ifEmpty { "General Document\nName : Unknown Member" }
        )
        val firstAtt = encryptedAttachments.firstOrNull()

        ScanExecutionResult(
            parsedPayload = parsed,
            qualityReport = "${encryptedAttachments.size} Page(s) Processed",
            attachments = encryptedAttachments,
            encryptedFilePath = firstAtt?.encryptedFilePath.orEmpty(),
            sha256Hash = firstAtt?.sha256Hash.orEmpty(),
            qrVerified = qrHints.isNotEmpty(),
            ocrConfidence = if (confChars > 0) confWeighted / confChars else null,
            textLength = allOrderedLines.sumOf { it.length }
        )
    }

    private data class PageOcr(
        val lines: List<String>,
        val hints: List<String>,
        val confidence: Double?,
        val charCount: Int,
        val rotation: Int
    ) {
        /** Readable characters weighted by how sure the recognizer was. */
        val quality: Double get() = charCount * (confidence ?: 0.7)
    }

    /**
     * Photos of documents are often sideways with no EXIF tag. If the upright pass reads little
     * text, the other three orientations are tried and the best one wins. The winning orientation
     * then gets a second, contrast-enhanced grayscale pass that rescues faint print.
     */
    private suspend fun recognizeBestOrientation(recognizer: TextRecognizer, bmp: Bitmap): PageOcr {
        var best = ocrPass(recognizer, bmp, 0)
        if (best.charCount < 60 || (best.confidence ?: 1.0) < 0.55) {
            for (deg in intArrayOf(90, 270, 180)) {
                val candidate = ocrPass(recognizer, bmp, deg)
                if (candidate.quality > best.quality * 1.25) best = candidate
            }
        }
        val gray = createCrispGrayscaleBitmap(bmp)
        val grayPass = try { ocrPass(recognizer, gray, best.rotation) } finally { gray.recycle() }
        val (primary, secondary) = if (grayPass.quality > best.quality) grayPass to best else best to grayPass
        val merged = primary.lines.toMutableList()
        mergeWithoutNearDuplicates(merged, secondary.lines)
        return primary.copy(lines = merged, hints = (primary.hints + secondary.hints).distinct())
    }

    private suspend fun ocrPass(recognizer: TextRecognizer, bmp: Bitmap, rotation: Int): PageOcr {
        val text = try {
            recognizer.process(InputImage.fromBitmap(bmp, rotation)).awaitTask()
        } catch (_: Throwable) {
            return PageOcr(emptyList(), emptyList(), null, 0, rotation)
        }
        var weighted = 0.0
        var chars = 0
        var scoredChars = 0
        for (block in text.textBlocks) for (line in block.lines) for (el in line.elements) {
            val len = el.text.count { it.isLetterOrDigit() }
            chars += len
            val c = el.confidence
            if (c != null && c > 0f) { weighted += c * len; scoredChars += len }
        }
        val (lines, hints) = extractOrderedSpatialLines(text)
        return PageOcr(lines, hints, if (scoredChars > 0) weighted / scoredChars else null, chars, rotation)
    }

    /** Adds lines from a second OCR pass only when they are not a slightly different reading of a line we already have. */
    private fun mergeWithoutNearDuplicates(target: MutableList<String>, extra: List<String>) {
        for (line in extra) {
            val key = line.uppercase().replace(" ", "")
            val dup = target.any { existing ->
                val k = existing.uppercase().replace(" ", "")
                k == key || (k.length >= 6 && key.length >= 6 &&
                    NameResolutionEngine.jaroWinklerSimilarity(k, key) >= 0.92)
            }
            if (!dup) target.add(line)
        }
    }

    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun scaleBitmap(src: Bitmap): Bitmap {
        val maxD = max(src.width, src.height)
        if (maxD in 1600..2400) return src
        val s = 2200f / maxD.coerceAtLeast(1)
        return Bitmap.createScaledBitmap(
            src,
            (src.width * s).toInt().coerceAtLeast(1),
            (src.height * s).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun createCrispGrayscaleBitmap(src: Bitmap): Bitmap {
        val bmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = 1.25f
        val t = -15f
        val cm = ColorMatrix(
            floatArrayOf(
                0.299f * c, 0.587f * c, 0.114f * c, 0f, t,
                0.299f * c, 0.587f * c, 0.114f * c, 0f, t,
                0.299f * c, 0.587f * c, 0.114f * c, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
        Canvas(bmp).drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        })
        return bmp
    }

    /**
     * Preserves each visual text block in top-to-bottom, left-to-right reading order without
     * corrupting multi-column fields, and extracts spatial badge-name hints above standalone IDs.
     */
    private fun extractOrderedSpatialLines(visionText: Text): Pair<List<String>, List<String>> {
        val rawLines = mutableListOf<SpatialLine>()
        val hints = mutableListOf<String>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val cleanWords = line.elements
                    .filter { it.confidence == null || it.confidence == 0f || it.confidence >= 0.35f }
                    .map { sanitizeToken(it.text) }
                    .filter { it.isNotEmpty() }

                val joined = cleanWords.joinToString(" ").trim()
                if (joined.length >= 2 && joined.any { it.isLetterOrDigit() }) {
                    rawLines.add(
                        SpatialLine(
                            text = joined,
                            box = box,
                            centerY = box.centerY(),
                            centerX = box.centerX(),
                            height = box.height().coerceAtLeast(10),
                            width = box.width().coerceAtLeast(10)
                        )
                    )
                }
            }
        }

        if (rawLines.isEmpty()) return Pair(emptyList(), emptyList())

        val sorted = rawLines.sortedWith(
            Comparator { a, b ->
                val yDiff = abs(a.centerY - b.centerY)
                val threshold = (max(a.height, b.height) * 0.55).toInt()
                if (yDiff <= threshold) a.box.left.compareTo(b.box.left)
                else a.centerY.compareTo(b.centerY)
            }
        )

        val standaloneIdRegex = Regex("^[0-9]{6,12}$")
        for (i in sorted.indices) {
            val curText = sorted[i].text.replace(" ", "")
            if (standaloneIdRegex.matches(curText) && !curText.startsWith("1800") && curText.length != 6) {
                hints.add("SPATIAL_ID_CANDIDATE : $curText")
                val nameParts = mutableListOf<String>()
                var back = i - 1
                while (back >= 0 && nameParts.size < 3) {
                    val candidate = sorted[back].text.trim()
                    if (isCleanBadgeNameWord(candidate)) {
                        nameParts.add(0, candidate)
                        back--
                    } else {
                        break
                    }
                }
                if (nameParts.isNotEmpty()) {
                    hints.add("SPATIAL_BADGE_NAME : ${nameParts.joinToString(" ")}")
                }
            }
        }

        return Pair(sorted.map { it.text }, hints)
    }

    private fun isCleanBadgeNameWord(text: String): Boolean {
        val t = text.trim()
        if (t.length !in 3..32 || t.contains(":") || !Regex("^[A-Za-z.\\s]+$").matches(t)) return false
        val blocked = setOf(
            "JIO", "RELIANCE", "SIGNATURE", "AUTHORITY", "ISSUING", "HOLDER", "INDIA",
            "GOVT", "GOVERNMENT", "LIMITED", "LTD", "PVT", "CORP", "CORPORATE", "PARK",
            "ROAD", "MUMBAI", "THANE", "BELAPUR", "INCOME", "TAX", "DEPARTMENT", "CARD",
            "UNIQUE", "IDENTIFICATION", "ELECTION", "COMMISSION", "DRIVING", "LICENCE",
            "PASSPORT", "REPUBLIC", "PASSBOOK", "BANK", "CENTRAL", "CELL", "DUTY", "LOSS",
            "REL", "PRO", "PROP", "MANSER", "RETURN", "FOUND", "ONCE", "REPORTED", "WHILE"
        )
        val words = t.uppercase().replace(".", "").split("\\s+".toRegex()).filter { it.isNotEmpty() }
        return words.isNotEmpty() && words.size <= 4 && words.none { it in blocked }
    }

    private fun sanitizeToken(token: String): String {
        val s = token.replace(Regex("[^\\x20-\\x7E]"), "")
            .replace(Regex("[|~^`•§¤«»©®™]"), "")
            .trim()
        return if (s.length == 1 && !s[0].isLetterOrDigit()) "" else s
    }

    private fun decodeQrPayload(raw: String): String {
        val out = mutableListOf<String>()
        Regex("name\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(raw)?.let {
            out.add("QR_NAME : ${it.groupValues[1].trim()}")
        }
        Regex("(?:dob|yob)\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(raw)?.let {
            out.add("QR_DOB : ${it.groupValues[1].trim()}")
        }
        Regex("uid\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(raw)?.let {
            val d = it.groupValues[1].filter { c -> c.isDigit() }
            if (d.length >= 4) out.add("QR_UID_LAST4 : ${d.takeLast(4)}")
        }
        return if (out.isEmpty()) raw else out.joinToString("\n")
    }

    fun formatVoiceTranscriptForParser(spokenText: String): String = spokenText.trim()

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { if (cont.isActive) cont.resume(it) }
        addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
        addOnCanceledListener { if (cont.isActive) cont.cancel() }
    }
}