package com.familyvault.app.importer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.familyvault.app.MainActivity
import com.familyvault.app.crypto.VaultCryptoManager
import com.familyvault.app.domain.ExtractionQuality
import com.familyvault.app.domain.NameSimilarity
import com.familyvault.app.scanner.PageDecoder
import com.familyvault.app.scanner.ScanAndVoiceProcessor
import java.security.MessageDigest

/**
 * Background folder scan (WorkManager, so it survives the app being closed and resumes after
 * the OS stops it). For every supported file under the picked folder it:
 *  1. hashes the original bytes (SHA-256) and skips files already imported or already staged;
 *  2. decodes it (EXIF-aware images, PDFs page by page), runs the on-device OCR pipeline;
 *  3. parses fields, scores confidence, and stores an encrypted staged record for review.
 * Nothing leaves the device, and progress data contains only counts (no names or file names),
 * because WorkManager's own database is not encrypted.
 */
class FolderScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private data class Entry(val uri: Uri, val relativePath: String, val name: String, val topFolder: String?, val mime: String, val size: Long)

    /** Required for expedited work on Android 11 and older. */
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 0)

    override suspend fun doWork(): Result {
        val tree = inputData.getString(KEY_TREE)?.let(Uri::parse) ?: return Result.failure()
        val ctx = applicationContext
        try { setForeground(foregroundInfo(0, 0)) } catch (_: Throwable) { /* runs as normal background work */ }

        val store = ImportStagingStore(ctx)
        val crypto = VaultCryptoManager(ctx)
        val entries = try { walk(tree) } catch (t: Throwable) {
            return Result.failure(workDataOf(KEY_ERROR to "Folder can't be read. Pick it again."))
        }
        val known = store.readKnownSourceHashes().toMutableSet().apply { addAll(store.ids()) }
        var staged = 0; var skipped = 0; var failed = 0

        for ((i, e) in entries.withIndex()) {
            if (isStopped) break
            setProgress(workDataOf(P_DONE to i, P_TOTAL to entries.size, P_STAGED to staged, P_SKIPPED to skipped, P_FAILED to failed))
            if (i % 5 == 0) try { setForeground(foregroundInfo(i, entries.size)) } catch (_: Throwable) {}

            if (e.size > MAX_FILE_BYTES) { skipped++; continue }
            val sha = try { sha256(e.uri) } catch (_: Throwable) { failed++; continue }
            if (!known.add(sha)) { skipped++; continue }

            val folderDisplay = e.topFolder?.let { NameSimilarity.displayNameFromFolder(it).ifBlank { it } }
            try {
                val isPdf = e.mime == "application/pdf" || e.name.endsWith(".pdf", ignoreCase = true)
                var truncatedNote: String? = null
                val result = if (isPdf) {
                    PageDecoder.PdfPages(ctx, e.uri, MAX_PDF_PAGES).use { pdf ->
                        if (pdf.totalPages > pdf.pageCount) truncatedNote = "Only the first ${pdf.pageCount} of ${pdf.totalPages} pages were read"
                        ScanAndVoiceProcessor.processPages(ctx, pdf.pageCount, { idx -> pdf.render(idx) }, crypto, "import")
                    }
                } else {
                    ScanAndVoiceProcessor.processPages(ctx, 1, { PageDecoder.decodeImage(ctx, e.uri) }, crypto, "import")
                }
                if (result.attachments.isEmpty()) {
                    store.write(failedRecord(sha, e, "This file couldn't be opened as an image"))
                    failed++
                    continue
                }
                val (payload, hinted) = ExtractionQuality.applyFileNameHint(result.parsedPayload, e.name)
                val report = ExtractionQuality.assess(payload, result.ocrConfidence, folderDisplay, result.textLength)
                val issues = report.issues.toMutableList()
                if (hinted) issues += "Type guessed from file name"
                truncatedNote?.let { issues += it }
                store.write(
                    StagedDocument(
                        id = sha, relativePath = e.relativePath, fileName = e.name, folderName = e.topFolder,
                        pages = result.attachments, payload = payload, ocrConfidence = result.ocrConfidence,
                        score = report.score, issues = issues, needsReview = report.needsReview, usedFileNameHint = hinted
                    )
                )
                staged++
            } catch (se: SecurityException) {
                store.write(failedRecord(sha, e, "Password-protected or restricted file"))
                failed++
            } catch (oom: OutOfMemoryError) {
                store.write(failedRecord(sha, e, "File too large to process"))
                failed++
            } catch (t: Throwable) {
                store.write(failedRecord(sha, e, t.localizedMessage ?: "Couldn't read this file"))
                failed++
            }
        }

        val out = workDataOf(P_DONE to entries.size, P_TOTAL to entries.size, P_STAGED to staged, P_SKIPPED to skipped, P_FAILED to failed)
        if (!isStopped) notifyFinished(staged, failed)
        return Result.success(out)
    }

    private fun failedRecord(sha: String, e: Entry, msg: String) = StagedDocument(
        id = sha, relativePath = e.relativePath, fileName = e.name, folderName = e.topFolder, pages = emptyList(),
        payload = com.familyvault.app.domain.ParsedDocumentPayload(
            "NATIONAL_CERT", ExtractionQuality.GENERIC_SUBTYPE, "", ExtractionQuality.UNKNOWN_NAME, "UNPARSED-NO", null, null, null, "{}", ""
        ),
        ocrConfidence = null, score = 0.0, issues = listOf("!$msg"), needsReview = true, usedFileNameHint = false, error = msg
    )

    /** Breadth-first walk with DocumentsContract (one query per folder, much faster than DocumentFile). */
    private fun walk(tree: Uri): List<Entry> {
        val cr = applicationContext.contentResolver
        val out = mutableListOf<Entry>()
        data class Dir(val docId: String, val path: String, val top: String?, val depth: Int)
        val queue = ArrayDeque<Dir>().apply { add(Dir(DocumentsContract.getTreeDocumentId(tree), "", null, 0)) }
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE
        )
        while (queue.isNotEmpty() && out.size < MAX_FILES) {
            val d = queue.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, d.docId)
            cr.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    if (name.startsWith(".")) continue
                    val rel = if (d.path.isEmpty()) name else "${d.path}/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (d.depth < MAX_DEPTH) queue.add(Dir(id, rel, d.top ?: name, d.depth + 1))
                    } else if (isSupported(mime, name)) {
                        out += Entry(DocumentsContract.buildDocumentUriUsingTree(tree, id), rel, name, d.top, mime, size)
                    }
                }
            }
        }
        return out.sortedBy { it.relativePath.lowercase() }
    }

    private fun isSupported(mime: String, name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return mime.startsWith("image/") || mime == "application/pdf" ||
            ext in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "pdf")
    }

    private fun sha256(uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        applicationContext.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        } ?: throw IllegalStateException("unreadable")
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun foregroundInfo(done: Int, total: Int): ForegroundInfo {
        createChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Scanning documents folder")
            .setContentText(if (total > 0) "$done of $total files" else "Preparing…")
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, n)
        }
    }

    private fun notifyFinished(staged: Int, failed: Int) {
        val ctx = applicationContext
        createChannel(ctx)
        val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(ctx, 2, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "$staged document(s) ready to review" + if (failed > 0) ", $failed couldn't be read" else ""
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Folder scan finished")
            .setContentText(text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(DONE_NOTIFICATION_ID, n) } catch (_: SecurityException) {}
    }

    companion object {
        const val WORK_NAME = "familyvault_folder_scan"
        const val KEY_TREE = "tree"
        const val KEY_ERROR = "error"
        const val P_DONE = "done"
        const val P_TOTAL = "total"
        const val P_STAGED = "staged"
        const val P_SKIPPED = "skipped"
        const val P_FAILED = "failed"
        private const val CHANNEL_ID = "folder_import"
        private const val NOTIFICATION_ID = 2001
        private const val DONE_NOTIFICATION_ID = 2002
        private const val MAX_FILE_BYTES = 60L * 1024 * 1024
        private const val MAX_PDF_PAGES = 10
        private const val MAX_FILES = 5000
        private const val MAX_DEPTH = 6

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Folder import", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }

        fun start(context: Context, tree: Uri) {
            val req = OneTimeWorkRequestBuilder<FolderScanWorker>()
                .setInputData(workDataOf(KEY_TREE to tree.toString()))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
