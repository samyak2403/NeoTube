package com.samyak.neotube.data.video

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.samyak.neotube.data.local.dao.DownloadDao
import com.samyak.neotube.data.local.entity.DownloadEntity
import com.samyak.neotube.data.local.entity.DownloadFileType
import com.samyak.neotube.data.local.entity.DownloadItemEntity
import com.samyak.neotube.data.local.entity.DownloadItemStatus
import com.samyak.neotube.data.local.entity.DownloadWithItems
import com.samyak.neotube.data.model.Video
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Progress update emitted during active downloads.
 */
data class DownloadProgressUpdate(
    val videoId: String,
    val itemId: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val status: DownloadItemStatus,
    val isMerging: Boolean = false
) {
    val progress: Float
        get() = if (totalBytes > 0) downloadedBytes.toFloat() / totalBytes.toFloat() else 0f
}

/**
 * Legacy compat — wraps DownloadWithItems for backward compatibility with existing UI.
 */
data class DownloadedVideo(
    val video: Video,
    val filePath: String,
    val downloadedAt: Long = System.currentTimeMillis(),
    val fileSize: Long = 0,
    val downloadId: Long = -1,
    val quality: String = "Unknown",
    val isAudioOnly: Boolean = false
)

/**
 * Manages all video/audio download persistence and file operations.
 * Backed by Room database via DownloadDao.
 */
@Singleton
class VideoDownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadDao: DownloadDao
) {
    companion object {
        private const val TAG = "VideoDownloadManager"
        const val VIDEO_DIR = "NeoTube"
        const val AUDIO_DIR = "NeoTube"

        /**
         * Legacy bridge — callers that still use getInstance() will get a crash
         * with a clear message telling them to switch to DI.
         */
        @Deprecated("Use Hilt injection instead", level = DeprecationLevel.ERROR)
        fun getInstance(context: Context): VideoDownloadManager {
            throw UnsupportedOperationException(
                "VideoDownloadManager is now Hilt-managed. Use @Inject instead of getInstance()."
            )
        }
    }

   
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** In-memory guard: paths whose DB entry was deleted but whose file deletion is in-flight. */
    private val recentlyDeletedPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Persistent tombstone: file paths deleted from the DB by the user but whose physical
     * file could not be removed (e.g. Android 11+ scoped storage issue, file in use).
     * Prevents scanAndRecoverDownloads() from re-inserting them across app restarts.
     */
    private val tombstonePrefs by lazy {
        context.getSharedPreferences("flow_file_tombstones", Context.MODE_PRIVATE)
    }

    // Progress updates emitted by NeoTubeDownloadService
    private val _progressUpdates = MutableSharedFlow<DownloadProgressUpdate>(extraBufferCapacity = 64)
    val progressUpdates: SharedFlow<DownloadProgressUpdate> = _progressUpdates.asSharedFlow()

    fun emitProgress(update: DownloadProgressUpdate) {
        _progressUpdates.tryEmit(update)
    }

    // ===== Directory Management =====

    /** Custom download location set by user (null = use defaults; may be a content:// SAF tree URI or a local path) */
    @Volatile
    var customDownloadPath: String? = null

    /** Local staging directory used during parallel download and muxing before exporting to SAF/MediaStore. */
    fun getStagingDir(): File {
        val dir = File(context.filesDir, "dl_staging")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Returns true when the download should first be written and muxed in local staging
     * storage and then copied into the final SAF tree URI or MediaStore collection.
     */
    fun requiresStagingExport(location: String? = customDownloadPath): Boolean {
        if (location?.startsWith("content://") == true) return true
        val internalPath = getInternalDownloadDir().absolutePath
        val extVideoPath = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { File(it, VIDEO_DIR).absolutePath }
        val extAudioPath = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.let { File(it, AUDIO_DIR).absolutePath }
        if (location == internalPath || location == extVideoPath || location == extAudioPath) {
            return false
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    /**
     * Tell the Android system to scan the newly downloaded file.
     * This adds the file into the system's MediaStore index so it's instantly
     * visible to external gallery and media player apps, without needing a duplicate copy.
     */
    fun scanFile(filePath: String, mimeType: String = "video/mp4") {
        if (filePath.startsWith("content://")) return
        try {
            val file = File(filePath)
            if (!file.exists()) {
                Log.e(TAG, "scanFile: File does not exist: $filePath")
                return
            }

            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                arrayOf(mimeType)
            ) { path, uri ->
                Log.d(TAG, "scanFile: Scanned $path: -> uri=$uri")
            }
        } catch (e: Exception) {
            Log.e(TAG, "scanFile failed", e)
        }
    }

    /**
     * Get a direct writable directory when downloading without SAF/MediaStore staging
     * (App-private storage or API < 29 public directories).
     */
    fun getVideoDownloadDir(): File {
        customDownloadPath?.takeIf { !it.startsWith("content://") }?.let { custom ->
            val dir = File(custom)
            if (!dir.exists()) dir.mkdirs()
            if (dir.exists() && dir.canWrite()) return dir
            Log.w(TAG, "Custom download path not directly writable: $custom, falling back")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                val downloadsDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    VIDEO_DIR
                )
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                if (downloadsDir.canWrite()) return downloadsDir
            } catch (e: Exception) {
                Log.w(TAG, "Could not use Downloads dir", e)
            }
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), VIDEO_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Get a direct writable audio directory when downloading without SAF/MediaStore staging.
     */
    fun getAudioDownloadDir(): File {
        customDownloadPath?.takeIf { !it.startsWith("content://") }?.let { custom ->
            val dir = File(custom)
            if (!dir.exists()) dir.mkdirs()
            if (dir.exists() && dir.canWrite()) return dir
            Log.w(TAG, "Custom audio download path not directly writable: $custom, falling back")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                val downloadsDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    AUDIO_DIR
                )
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                if (downloadsDir.canWrite()) return downloadsDir
            } catch (e: Exception) {
                Log.w(TAG, "Could not use Downloads dir for audio", e)
            }
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), AUDIO_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Fallback to internal app storage if external isn't available */
    fun getInternalDownloadDir(): File {
        val dir = File(context.filesDir, "downloads")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Get appropriate direct-writable download dir based on file type and storage availability */
    fun getDownloadDir(fileType: DownloadFileType): File {
        return try {
            val externalDir = if (fileType == DownloadFileType.AUDIO) getAudioDownloadDir() else getVideoDownloadDir()
            if (externalDir.canWrite()) externalDir else getInternalDownloadDir()
        } catch (e: Exception) {
            Log.w(TAG, "External storage not available, using internal", e)
            getInternalDownloadDir()
        }
    }

    /**
     * Export a completed staging file to the configured SAF tree URI (`content://...`)
     * or public MediaStore folder (Android 10+), falling back to app-private storage on error.
     * Deletes [stagingFile] once copied.
     *
     * @return Pair of (finalPathOrContentUri, finalDisplayName)
     */
    fun finalizeToDestination(
        stagingFile: File,
        fileName: String,
        mimeType: String,
        fileType: DownloadFileType,
        customLocation: String? = customDownloadPath
    ): Pair<String, String> {
        if (!stagingFile.exists()) {
            return stagingFile.absolutePath to fileName
        }

        // 1. User-selected SAF tree URI
        if (customLocation?.startsWith("content://") == true) {
            exportToSafTree(stagingFile, Uri.parse(customLocation), fileName, mimeType)?.let { result ->
                stagingFile.delete()
                return result
            }
            Log.w(TAG, "SAF export failed for $customLocation, falling back to MediaStore/app storage")
        }

        // 2. Public MediaStore collection on Android 10+ (requires zero storage permissions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportToMediaStore(stagingFile, fileName, mimeType, fileType, customLocation)?.let { result ->
                stagingFile.delete()
                return result
            }
            Log.w(TAG, "MediaStore export failed, falling back to app-private storage")
        }

        // 3. Fallback: direct File destination
        val destDir = getDownloadDir(fileType)
        val destFile = resolveUniqueFile(destDir, fileName)
        return try {
            if (stagingFile.canonicalPath != destFile.canonicalPath) {
                if (!stagingFile.renameTo(destFile)) {
                    stagingFile.inputStream().use { input ->
                        destFile.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    }
                    stagingFile.delete()
                }
            }
            destFile.absolutePath to destFile.name
        } catch (e: Exception) {
            Log.e(TAG, "Fallback move failed, keeping staging file", e)
            stagingFile.absolutePath to stagingFile.name
        }
    }

    private fun exportToSafTree(
        sourceFile: File,
        treeUri: Uri,
        fileName: String,
        mimeType: String
    ): Pair<String, String>? {
        return try {
            val resolver = context.contentResolver
            val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val destUri = DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
                ?: return null
            resolver.openOutputStream(destUri, "w")?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
                out.flush()
            } ?: run {
                try { DocumentsContract.deleteDocument(resolver, destUri) } catch (_: Exception) {}
                return null
            }
            val displayName = queryDisplayName(destUri) ?: fileName
            Log.d(TAG, "Exported to SAF: $destUri ($displayName)")
            destUri.toString() to displayName
        } catch (e: Exception) {
            Log.w(TAG, "exportToSafTree failed for $treeUri", e)
            null
        }
    }

    private fun exportToMediaStore(
        sourceFile: File,
        fileName: String,
        mimeType: String,
        fileType: DownloadFileType,
        customLocation: String?
    ): Pair<String, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val moviesPath = try {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VIDEO_DIR).absolutePath
        } catch (_: Exception) { null }

        val candidates: List<Pair<Uri, String>> = buildList {
            if (customLocation != null && customLocation == moviesPath) {
                if (fileType == DownloadFileType.AUDIO) {
                    add(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_MUSIC}/$AUDIO_DIR")
                } else {
                    add(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_MOVIES}/$VIDEO_DIR")
                }
            }
            add(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_DOWNLOADS}/$VIDEO_DIR")
        }

        val resolver = context.contentResolver
        for ((collectionUri, relativePath) in candidates) {
            var insertedUri: Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                insertedUri = resolver.insert(collectionUri, values) ?: continue
                resolver.openOutputStream(insertedUri, "w")?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
                    out.flush()
                } ?: throw IllegalStateException("Failed to open OutputStream for $insertedUri")

                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(insertedUri, doneValues, null, null)
                val displayName = queryDisplayName(insertedUri) ?: fileName
                Log.d(TAG, "Exported to MediaStore ($relativePath): $insertedUri")
                return insertedUri.toString() to displayName
            } catch (e: Exception) {
                Log.w(TAG, "MediaStore export failed for $collectionUri ($relativePath)", e)
                insertedUri?.let { uri ->
                    try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                }
            }
        }
        return null
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIdx = fileName.lastIndexOf('.')
        val base = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
        val ext = if (dotIdx > 0) fileName.substring(dotIdx) else ""
        var counter = 1
        while (candidate.exists() && counter < 1000) {
            candidate = File(dir, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    /** Check if a downloaded file path or content:// URI exists and is readable. */
    fun doesDownloadExist(pathOrUri: String?): Boolean {
        if (pathOrUri.isNullOrBlank()) return false
        if (pathOrUri.startsWith("content://")) {
            return try {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(pathOrUri), "r")?.use { true } ?: false
            } catch (_: Exception) {
                false
            }
        }
        return File(pathOrUri).exists()
    }

    /** Get a human-readable display name for the current download location */
    fun getDownloadLocationDisplayName(): String {
        customDownloadPath?.let { custom ->
            if (custom.startsWith("content://")) {
                return formatSafUriDisplay(custom)
            }
            return custom
        }
        return "${Environment.DIRECTORY_DOWNLOADS}/$VIDEO_DIR"
    }

    fun formatSafUriDisplay(uriString: String): String {
        return try {
            val uri = Uri.parse(uriString)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            if (parts.size == 2) {
                val volume = parts[0]
                val rel = parts[1].trimStart('/')
                if (volume.equals("primary", ignoreCase = true)) {
                    if (rel.isEmpty()) "Internal Storage" else rel
                } else {
                    if (rel.isEmpty()) volume else "$volume/$rel"
                }
            } else {
                docId
            }
        } catch (_: Exception) {
            Uri.decode(uriString.substringAfterLast('/'))
        }
    }

    // ===== Database Operations =====

    /** All downloads with their items */
    val allDownloads: Flow<List<DownloadWithItems>> = downloadDao.getAllDownloadsWithItems()

    /** Only video downloads */
    val videoDownloads: Flow<List<DownloadWithItems>> = downloadDao.getVideoDownloads()

    /** Only audio-only downloads */
    val audioOnlyDownloads: Flow<List<DownloadWithItems>> = downloadDao.getAudioOnlyDownloads()

    /** Active (in-progress/pending/paused) downloads */
    val activeDownloads: Flow<List<DownloadWithItems>> = downloadDao.getActiveDownloads()

    /**
     * Legacy compatibility — exposes only COMPLETED downloads as DownloadedVideo list.
     * Used by DownloadsScreen and VideoPlayerViewModel for offline playback.
     * Only includes downloads with at least one COMPLETED item and an existing file.
     */
    val downloadedVideos: Flow<List<DownloadedVideo>>
        get() = allDownloads.map { list ->
            list.filter { dwi ->
                dwi.overallStatus == DownloadItemStatus.COMPLETED && !dwi.isAudioOnly
            }.map { toDownloadedVideo(it) }
        }

    /** Save a new download with its items */
    suspend fun saveDownload(
        video: Video,
        items: List<DownloadItemEntity>
    ) {
        downloadDao.insertDownload(
            DownloadEntity(
                videoId = video.id,
                title = video.title,
                uploader = video.channelName,
                duration = video.duration.toLong(),
                thumbnailUrl = video.thumbnailUrl,
                createdAt = System.currentTimeMillis()
            )
        )
        downloadDao.insertItems(items)
    }

    /** Save download with a single muxed file (simplified for completed downloads) */
    suspend fun saveCompletedDownload(
        video: Video,
        filePath: String,
        quality: String,
        fileSize: Long,
        fileType: DownloadFileType = DownloadFileType.VIDEO
    ) {
        val fileName = if (filePath.startsWith("content://")) {
            queryDisplayName(Uri.parse(filePath)) ?: "video.${if (fileType == DownloadFileType.VIDEO) "mp4" else "m4a"}"
        } else {
            File(filePath).name
        }
        downloadDao.insertDownload(
            DownloadEntity(
                videoId = video.id,
                title = video.title,
                uploader = video.channelName,
                duration = video.duration.toLong(),
                thumbnailUrl = video.thumbnailUrl,
                createdAt = System.currentTimeMillis()
            )
        )
        downloadDao.insertItem(
            DownloadItemEntity(
                videoId = video.id,
                fileType = fileType,
                fileName = fileName,
                filePath = filePath,
                format = if (fileType == DownloadFileType.VIDEO) "mp4" else "m4a",
                quality = quality,
                downloadedBytes = fileSize,
                totalBytes = fileSize,
                status = DownloadItemStatus.COMPLETED
            )
        )
    }

    /** Legacy compat — wraps saveCompletedDownload for callers using DownloadedVideo */
    suspend fun saveDownloadedVideo(downloadedVideo: DownloadedVideo) {
        saveCompletedDownload(
            video = downloadedVideo.video,
            filePath = downloadedVideo.filePath,
            quality = downloadedVideo.quality,
            fileSize = downloadedVideo.fileSize,
            fileType = DownloadFileType.VIDEO
        )
    }

    /** Insert a download item and return its generated ID */
    suspend fun insertItem(item: DownloadItemEntity): Int {
        return downloadDao.insertItem(item).toInt()
    }

    /** Update download progress */
    suspend fun updateProgress(itemId: Int, downloadedBytes: Long, status: DownloadItemStatus) {
        downloadDao.updateProgress(itemId, downloadedBytes, status)
    }

    /** Update download item with full info including totalBytes */
    suspend fun updateItemFull(itemId: Int, downloadedBytes: Long, totalBytes: Long, status: DownloadItemStatus) {
        downloadDao.updateItemFull(itemId, downloadedBytes, totalBytes, status)
    }

    /** Update download item upon completion (also persists final SAF/MediaStore URI or path) */
    suspend fun updateItemCompleted(
        itemId: Int,
        filePath: String,
        fileName: String,
        downloadedBytes: Long,
        totalBytes: Long,
        status: DownloadItemStatus
    ) {
        downloadDao.updateItemCompleted(itemId, filePath, fileName, downloadedBytes, totalBytes, status)
    }

    /** Update item status */
    suspend fun updateStatus(itemId: Int, status: DownloadItemStatus) {
        downloadDao.updateStatus(itemId, status)
    }

    /** Update all items for a video */
    suspend fun updateAllItemsStatus(videoId: String, status: DownloadItemStatus) {
        downloadDao.updateAllItemsStatus(videoId, status)
    }

    /** Check if a video is downloaded */
    suspend fun isDownloaded(videoId: String): Boolean {
        return downloadDao.isDownloaded(videoId)
    }

    /** Get download with items */
    suspend fun getDownloadWithItems(videoId: String): DownloadWithItems? {
        return downloadDao.getDownloadWithItems(videoId)
    }

    /** Delete download and its files from disk.
     *
     * Based on NewPipe's deletion order:
     *  1. Collect file paths                    (before DB removal)
     *  2. Guard paths against scanner re-insert (ConcurrentHashMap set)
     *  3. Delete DB entry                       (UI disappears instantly via Room NeoTube)
     *  4. Delete files in app-scoped ioScope    (immune to ViewModel back-press cancellation)
     *  5. Notify MediaScanner each file is gone (removes stale index on Android 10+)
     */
    suspend fun deleteDownload(videoId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val download = downloadDao.getDownloadWithItems(videoId)
                ?: return@withContext false

            val filePaths = download.items.map { it.filePath }
            val thumbPath = download.download.thumbnailPath

            recentlyDeletedPaths.addAll(filePaths)

            downloadDao.deleteDownload(videoId)

            ioScope.launch {
                filePaths.forEach { path ->
                    val fileGone = deleteFileFromDisk(path)
                    if (fileGone) {
                        recentlyDeletedPaths.remove(path)
                        tombstonePrefs.edit().remove(path).apply()
                        if (!path.startsWith("content://")) {
                            MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
                        }
                        Log.d(TAG, "Deleted: $path")
                    } else {
                        tombstonePrefs.edit().putBoolean(path, true).apply()
                        Log.w(TAG, "File not deleted (kept in guard + tombstoned): $path")
                    }
                }
                thumbPath?.let { tp ->
                    try { File(tp).takeIf { it.exists() }?.delete() } catch (_: Exception) {}
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete download: $videoId", e)
            false
        }
    }

    /**
     * Delete a single file or SAF/MediaStore content URI.
     * Returns true if the item is confirmed gone.
     */
    private fun deleteFileFromDisk(path: String): Boolean {
        if (path.startsWith("content://")) {
            return try {
                val uri = Uri.parse(path)
                if (DocumentsContract.isDocumentUri(context, uri)) {
                    DocumentsContract.deleteDocument(context.contentResolver, uri)
                } else {
                    context.contentResolver.delete(uri, null, null) > 0
                }
            } catch (e: Exception) {
                Log.w(TAG, "Content URI delete failed for: $path", e)
                !doesDownloadExist(path)
            }
        }

        val file = File(path)
        if (!file.exists()) return true          
        if (file.delete()) return true           

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val contentUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
                context.contentResolver.query(
                    contentUri,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DATA} = ?",
                    arrayOf(path),
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        val fileUri = ContentUris.withAppendedId(contentUri, id)
                        if (context.contentResolver.delete(fileUri, null, null) > 0) {
                            return !file.exists()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "MediaStore delete fallback failed for: $path", e)
            }
        }

        return !file.exists()  
    }

    /** Legacy compat — same as deleteDownload */
    suspend fun removeDownloadedVideo(videoId: String) {
        deleteDownload(videoId)
    }

    /** Get total storage used by downloads */
    suspend fun getTotalDownloadSize(): Long {
        return downloadDao.getTotalDownloadSize()
    }

    /** Legacy compatibility: convert DownloadWithItems to DownloadedVideo for existing UI */
    fun toDownloadedVideo(dwi: DownloadWithItems): DownloadedVideo {
        return DownloadedVideo(
            video = Video(
                id = dwi.download.videoId,
                title = dwi.download.title,
                channelName = dwi.download.uploader,
                channelId = "local",
                thumbnailUrl = dwi.download.thumbnailUrl,
                duration = dwi.download.duration.toInt(),
                viewCount = 0,
                uploadDate = formatDownloadDate(dwi.download.createdAt),
                description = "Downloaded locally"
            ),
            filePath = dwi.primaryFilePath ?: "",
            downloadedAt = dwi.download.createdAt,
            fileSize = dwi.totalSize,
            downloadId = dwi.download.createdAt,
            quality = dwi.items.firstOrNull()?.quality ?: "Unknown",
            isAudioOnly = dwi.isAudioOnly
        )
    }

    private fun formatDownloadDate(timestampMillis: Long): String {
        if (timestampMillis <= 0L) return ""
        return java.text.SimpleDateFormat("MMM dd, yyyy", java.util.Locale.getDefault())
            .format(java.util.Date(timestampMillis))
    }

    /** Generate a safe filename from title and quality.
     *
     * Supports international characters (Arabic, Chinese, Japanese, etc.) by using
     * Unicode-aware character classes instead of ASCII-only ranges.
     * Only characters that are illegal in filenames on Android/FAT filesystems
     * are replaced with underscores.
     */
    fun generateFileName(title: String, quality: String, extension: String = "mp4"): String {
        val safeTitle = title
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s._-]"), "_")
            .replace(Regex("\\s+"), " ")
            .replace(Regex("_+"), "_")
            .trim('_', ' ')
            .take(100)
            .ifEmpty { "video" }
        return "${safeTitle}_${quality}.$extension"
    }

    /**
     * Scans all known download directories for video/audio files that are not tracked in the
     * database (e.g. after a database wipe) and re-inserts them as completed downloads so they
     * appear in the Downloads screen and can be played back locally.
     *
     * Safe to call repeatedly — files already recorded in the DB are skipped.
     */
    suspend fun scanAndRecoverDownloads() = withContext(Dispatchers.IO) {
        try {
            val videoExtensions = setOf("mp4", "webm", "mkv", "avi", "mov")
            val audioExtensions = setOf("m4a", "mp3", "aac", "opus", "ogg")

            // 1. Scan SAF folder if configured
            customDownloadPath?.takeIf { it.startsWith("content://") }?.let { treeUriStr ->
                scanSafTreeForRecovery(Uri.parse(treeUriStr), videoExtensions, audioExtensions)
            }

            // 2. Scan accessible File directories (app-private dirs + public dirs where readable)
            val dirsToScan = buildList {
                customDownloadPath?.takeIf { !it.startsWith("content://") }?.let { add(File(it)) }
                add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), VIDEO_DIR))
                add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VIDEO_DIR))
                add(File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), VIDEO_DIR))
                add(File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), VIDEO_DIR))
                add(getInternalDownloadDir())
            }

            for (dir in dirsToScan.distinctBy { it.canonicalPath }) {
                if (!dir.exists() || !dir.isDirectory) continue
                val files = dir.listFiles() ?: continue

                for (file in files) {
                    if (!file.isFile) continue
                    val ext = file.extension.lowercase()
                    val isVideo = ext in videoExtensions
                    val isAudio = ext in audioExtensions
                    if (!isVideo && !isAudio) continue

                    recoverMediaEntry(
                        filePath = file.absolutePath,
                        displayName = file.name,
                        extension = ext,
                        isVideo = isVideo,
                        fileSize = file.length(),
                        lastModified = file.lastModified(),
                        contentUri = null
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "scanAndRecoverDownloads failed", e)
        }
    }

    private suspend fun scanSafTreeForRecovery(
        treeUri: Uri,
        videoExtensions: Set<String>,
        audioExtensions: Set<String>
    ) {
        try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    val size = cursor.getLong(3)
                    val modified = cursor.getLong(4)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue

                    val ext = name.substringAfterLast('.', "").lowercase()
                    val isVideo = ext in videoExtensions || mime.startsWith("video/")
                    val isAudio = ext in audioExtensions || mime.startsWith("audio/")
                    if (!isVideo && !isAudio) continue

                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    recoverMediaEntry(
                        filePath = docUri.toString(),
                        displayName = name,
                        extension = ext.ifEmpty { if (isVideo) "mp4" else "m4a" },
                        isVideo = isVideo,
                        fileSize = size,
                        lastModified = modified,
                        contentUri = docUri
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "scanSafTreeForRecovery failed for $treeUri", e)
        }
    }

    private suspend fun recoverMediaEntry(
        filePath: String,
        displayName: String,
        extension: String,
        isVideo: Boolean,
        fileSize: Long,
        lastModified: Long,
        contentUri: Uri?
    ) {
        if (downloadDao.existsByFilePath(filePath)) return
        if (recentlyDeletedPaths.contains(filePath)) return

        if (tombstonePrefs.contains(filePath)) {
            if (deleteFileFromDisk(filePath)) {
                tombstonePrefs.edit().remove(filePath).apply()
            }
            return
        }

        val pseudoId = "recovered_${filePath.hashCode().toLong() and 0xFFFFFFFFL}"

        val mmr = android.media.MediaMetadataRetriever()
        var title = displayName.substringBeforeLast('.')
        var artist = "Local File"
        var durationMs = 0L
        try {
            if (contentUri != null) mmr.setDataSource(context, contentUri) else mmr.setDataSource(filePath)
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }?.let { title = it }
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }?.let { artist = it }
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.let { durationMs = it }
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        val fileType = if (isVideo) DownloadFileType.VIDEO else DownloadFileType.AUDIO

        val thumbnailUrl: String = if (isVideo) {
            try {
                val mmr2 = android.media.MediaMetadataRetriever()
                if (contentUri != null) mmr2.setDataSource(context, contentUri) else mmr2.setDataSource(filePath)
                val bmp = mmr2.getFrameAtTime(
                    1_000_000L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                ) ?: mmr2.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                mmr2.release()
                if (bmp != null) {
                    val thumbFile = File(context.cacheDir, "thumb_$pseudoId.jpg")
                    thumbFile.outputStream().use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it)
                    }
                    bmp.recycle()
                    if (thumbFile.exists() && thumbFile.length() > 0) "file://${thumbFile.absolutePath}" else ""
                } else ""
            } catch (_: Exception) { "" }
        } else ""

        downloadDao.insertDownload(
            DownloadEntity(
                videoId = pseudoId,
                title = title,
                uploader = artist,
                duration = durationMs / 1000,
                thumbnailUrl = thumbnailUrl,
                createdAt = if (lastModified > 0) lastModified else System.currentTimeMillis()
            )
        )
        downloadDao.insertItem(
            DownloadItemEntity(
                videoId = pseudoId,
                fileType = fileType,
                fileName = displayName,
                filePath = filePath,
                format = extension,
                quality = "Local",
                mimeType = if (isVideo) "video/mp4" else "audio/mp4",
                downloadedBytes = fileSize,
                totalBytes = fileSize,
                status = DownloadItemStatus.COMPLETED
            )
        )

        Log.i(TAG, "scanAndRecoverDownloads: recovered '$displayName' as $pseudoId")
    }
}
