package com.samyak.neotube.data.video

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.samyak.neotube.data.local.dao.DownloadDao
import com.samyak.neotube.data.local.entity.DownloadFileType
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class VideoDownloadManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private val context: Context = mockk(relaxed = true)
    private val contentResolver: ContentResolver = mockk(relaxed = true)
    private val downloadDao: DownloadDao = mockk(relaxed = true)
    private lateinit var manager: VideoDownloadManager

    @Before
    fun setup() {
        filesDir = tempFolder.newFolder("files")
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns tempFolder.newFolder("cache")
        every { context.getExternalFilesDir(any()) } returns tempFolder.newFolder("ext")
        every { context.contentResolver } returns contentResolver

        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0

        manager = VideoDownloadManager(context, downloadDao)
    }

    @After
    fun teardown() {
        unmockkAll()
    }

    @Test
    fun `requiresStagingExport returns true for SAF content uri and false for internal dir`() {
        assertThat(manager.requiresStagingExport("content://com.android.externalstorage.documents/tree/primary%3AMovies"))
            .isTrue()
        assertThat(manager.requiresStagingExport(File(filesDir, "downloads").absolutePath))
            .isFalse()
    }

    @Test
    fun `doesDownloadExist handles file paths and content uris`() {
        val existing = tempFolder.newFile("sample.mp4")
        assertThat(manager.doesDownloadExist(existing.absolutePath)).isTrue()
        assertThat(manager.doesDownloadExist(File(filesDir, "missing.mp4").absolutePath)).isFalse()
        assertThat(manager.doesDownloadExist("")).isFalse()

        mockkStatic(Uri::class)
        val mockUri = mockk<Uri>()
        val afd = mockk<AssetFileDescriptor>(relaxed = true)
        every { Uri.parse("content://media/external/downloads/42") } returns mockUri
        every { contentResolver.openAssetFileDescriptor(mockUri, "r") } returns afd

        assertThat(manager.doesDownloadExist("content://media/external/downloads/42")).isTrue()
    }

    @Test
    fun `finalizeToDestination exports staging file to SAF tree and deletes staging file`() {
        val stagingFile = File(manager.getStagingDir(), "vid1_Test.mp4").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        }
        val treeUriStr = "content://com.android.externalstorage.documents/tree/primary%3AMovies"
        val treeUri = mockk<Uri>()
        val parentDocUri = mockk<Uri>()
        val destDocUri = mockk<Uri>()
        val capturedOut = ByteArrayOutputStream()

        mockkStatic(Uri::class)
        mockkStatic(DocumentsContract::class)
        every { Uri.parse(treeUriStr) } returns treeUri
        every { DocumentsContract.getTreeDocumentId(treeUri) } returns "primary:Movies"
        every { DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Movies") } returns parentDocUri
        every {
            DocumentsContract.createDocument(contentResolver, parentDocUri, "video/mp4", "Test.mp4")
        } returns destDocUri
        every { destDocUri.toString() } returns "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2FTest.mp4"
        every { contentResolver.openOutputStream(destDocUri, "w") } returns capturedOut

        val (finalPath, finalName) = manager.finalizeToDestination(
            stagingFile = stagingFile,
            fileName = "Test.mp4",
            mimeType = "video/mp4",
            fileType = DownloadFileType.VIDEO,
            customLocation = treeUriStr
        )

        assertThat(finalPath).startsWith("content://")
        assertThat(finalName).isEqualTo("Test.mp4")
        assertThat(capturedOut.toByteArray()).isEqualTo(byteArrayOf(1, 2, 3, 4, 5))
        assertThat(stagingFile.exists()).isFalse()
    }

    @Test
    fun `formatSafUriDisplay formats primary and sdcard tree ids`() {
        mockkStatic(Uri::class)
        mockkStatic(DocumentsContract::class)

        val primaryUri = mockk<Uri>()
        every { Uri.parse("content://tree/primary") } returns primaryUri
        every { DocumentsContract.getTreeDocumentId(primaryUri) } returns "primary:Movies/NeoTube"
        assertThat(manager.formatSafUriDisplay("content://tree/primary")).isEqualTo("Movies/NeoTube")

        val sdUri = mockk<Uri>()
        every { Uri.parse("content://tree/sd") } returns sdUri
        every { DocumentsContract.getTreeDocumentId(sdUri) } returns "1234-5678:Videos"
        assertThat(manager.formatSafUriDisplay("content://tree/sd")).isEqualTo("1234-5678/Videos")
    }
}
