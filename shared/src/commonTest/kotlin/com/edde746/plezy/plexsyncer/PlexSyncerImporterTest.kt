package com.edde746.plezy.plexsyncer

import com.edde746.plezy.data.downloads.DownloadedMediaStatus
import com.edde746.plezy.downloads.DmsHarness
import com.edde746.plezy.downloads.SafDocumentFile
import com.edde746.plezy.downloads.SafStorageOperations
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.plex.PlexApiCache
import com.edde746.plezy.servers.PlexProfileScopeId
import com.edde746.plezy.model.ServerId
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// PlexSyncer fork.
class PlexSyncerImporterTest {
    private val base = "content://com.android.externalstorage.documents/tree/primary%3APlezy/document/primary%3APlezy"
    private val harnesses = mutableListOf<DmsHarness>()

    @AfterTest
    fun close() = harnesses.forEach { it.close() }

    private suspend fun setUp(saf: TreeSaf): Pair<DmsHarness, PlexSyncerImporter> {
        val harness = DmsHarness.create(safBaseUri = base).also { harnesses += it }
        return harness to PlexSyncerImporter(harness.library, harness.storage, saf, harness.data.deviceSettings, harness.data.apiCache)
    }

    private fun manifest(generatedAt: String, vararg items: String) =
        """{"serverId":"srv","serverName":"Home","generatedAt":"$generatedAt","futureField":1,"items":[${items.joinToString(",")}]}"""

    private val movie = """{"ratingKey":"10","type":"movie","relativePath":"Movies/Alien (1979)/Alien.mkv","title":"Alien","year":1979,"duration":7000000,"thumb":"/library/metadata/10/thumb/1"}"""

    private fun episode(key: String, number: Int, file: String) =
        """{"ratingKey":"$key","type":"episode","relativePath":"TV Shows/ALF (1986)/Season 01/$file","title":"Ep $number",""" +
            """"grandparentTitle":"ALF","grandparentRatingKey":"100","grandparentThumb":"/library/metadata/100/thumb/2","grandparentYear":1986,""" +
            """"parentTitle":"Season 1","parentRatingKey":"101","seasonNumber":1,"episodeNumber":$number}"""

    private fun tree() = TreeSaf(base).apply {
        file("PlexSyncer/Movies/Alien (1979)/Alien.mkv", ByteArray(5))
        file("PlexSyncer/TV Shows/ALF (1986)/Season 01/S01E01.mp4", ByteArray(3))
        file("PlexSyncer/TV Shows/ALF (1986)/Season 01/S01E02.mp4", ByteArray(3))
    }

    @Test
    fun importsPresentFilesAsCompletedDownloadsWithPinnedProfileMetadata() = runTest {
        val saf = tree()
        saf.file(
            "PlexSyncer/_plezy_meta/manifest.json",
            manifest("t1", movie, episode("11", 1, "S01E01.mp4"), episode("12", 2, "S01E02.mp4"), episode("13", 3, "S01E03.mp4")).encodeToByteArray(),
        )
        val (harness, importer) = setUp(saf)

        val result = importer.import("p1")

        assertNull(result.summary.error)
        assertEquals(3, result.summary.imported)
        assertEquals(1, result.summary.missing)
        assertEquals(listOf("srv:10", "srv:11", "srv:12"), result.importedKeys)
        assertEquals(setOf("srv:100"), result.showKeys)

        val row = assertNotNull(harness.library.getDownloadedMedia("srv:11"))
        assertEquals(DownloadedMediaStatus.COMPLETED.code, row.status)
        assertEquals(100L, row.progress)
        assertEquals(saf.uriOf("PlexSyncer/TV Shows/ALF (1986)/Season 01/S01E01.mp4"), row.video_file_path)
        assertEquals("101", row.parent_rating_key)
        assertEquals("100", row.grandparent_rating_key)
        assertEquals(setOf("srv:10", "srv:11", "srv:12"), harness.library.getDownloadOwnerKeysForProfile("p1"))

        val scope = PlexProfileScopeId.of(ServerId("srv"), "p1").value
        val pinned = PlexApiCache(harness.data.apiCache).getAllPinnedMetadata(setOf(scope))
        assertEquals(setOf("srv:10", "srv:11", "srv:12", "srv:100", "srv:101"), pinned.keys)
        assertEquals(MediaKind.SHOW, pinned.getValue("srv:100").kind)
        assertEquals("ALF", pinned.getValue("srv:11").grandparentTitle)
        assertEquals(2, pinned.getValue("srv:12").index)
        assertEquals(1979, pinned.getValue("srv:10").year)
    }

    @Test
    fun rescanSkipsKnownItemsAndReportsRotatedOutOnesAsStale() = runTest {
        val saf = tree()
        saf.file("PlexSyncer/_plezy_meta/manifest.json", manifest("t1", movie, episode("11", 1, "S01E01.mp4"), episode("12", 2, "S01E02.mp4")).encodeToByteArray())
        val (harness, importer) = setUp(saf)
        importer.import("p1")
        // A download Plezy made itself, outside the PlexSyncer folder, is never PlexSyncer's to remove.
        harness.library.insertCompletedExternalDownload(
            "srv", null, "50", "srv:50", "movie", null, null, saf.uriOf("srv/50/movie.mkv"), 1, null, null, "p1", "plex",
        )

        saf.file("PlexSyncer/_plezy_meta/manifest.json", manifest("t2", movie, episode("12", 2, "S01E02.mp4")).encodeToByteArray())
        val second = importer.import("p1")

        assertEquals(0, second.summary.imported)
        assertEquals(2, second.summary.skipped)
        assertEquals(listOf("srv:11"), second.staleKeys)
    }

    @Test
    fun hasUpdateFollowsTheManifestsGeneratedAt() = runTest {
        val saf = tree()
        saf.file("PlexSyncer/_plezy_meta/manifest.json", manifest("t1", movie).encodeToByteArray())
        val (_, importer) = setUp(saf)

        assertTrue(importer.hasUpdate())
        importer.import("p1")
        assertFalse(importer.hasUpdate())
        saf.file("PlexSyncer/_plezy_meta/manifest.json", manifest("t2", movie).encodeToByteArray())
        assertTrue(importer.hasUpdate())
    }

    @Test
    fun missingFolderOrBadManifestIsAnError() = runTest {
        val (_, noFolder) = setUp(TreeSaf(base))
        assertNotNull(noFolder.import("p1").summary.error)

        val saf = tree()
        saf.file("PlexSyncer/_plezy_meta/manifest.json", "not json".encodeToByteArray())
        val (_, badJson) = setUp(saf)
        assertNotNull(badJson.import("p1").summary.error)

        saf.file("PlexSyncer/_plezy_meta/manifest.json", """{"items":[]}""".encodeToByteArray())
        assertNotNull(badJson.import("p1").summary.error)
    }
}

/** A document tree in memory: a child's URI is its parent's with `%2F` and the encoded name, as Android's are. */
private class TreeSaf(private val root: String) : SafStorageOperations {
    private val files = mutableMapOf<String, ByteArray>()
    private val dirs = mutableSetOf(root)

    fun uriOf(path: String) = path.split('/').fold(root) { parent, name -> child(parent, name) }

    fun file(path: String, bytes: ByteArray) {
        val names = path.split('/')
        var current = root
        for (name in names.dropLast(1)) {
            current = child(current, name)
            dirs += current
        }
        files[child(current, names.last())] = bytes
    }

    private fun child(parent: String, name: String) = "$parent%2F${name.replace(" ", "%20")}"

    override val isAvailable: Boolean get() = true

    override suspend fun getChild(parentUri: String, names: List<String>): SafDocumentFile? {
        val uri = names.fold(parentUri) { parent, name -> child(parent, name) }
        return when (uri) {
            in dirs -> SafDocumentFile(uri, names.last(), isDir = true)
            in files -> SafDocumentFile(uri, names.last(), length = files.getValue(uri).size.toLong())
            else -> null
        }
    }

    override suspend fun size(uri: String): Long? = files[uri]?.size?.toLong()

    override suspend fun read(uri: String, offset: Long, length: Int): ByteArray? =
        files[uri]?.let { it.copyOfRange(offset.toInt(), minOf(it.size, offset.toInt() + length)) }

    override suspend fun resolvePersistedPermissionUri(uri: String): String? = root.substringBefore("/document/")

    override suspend fun createNestedDirectories(parentUri: String, pathComponents: List<String>): String? = null

    override suspend fun delete(uri: String, isDir: Boolean): Boolean = false

    override suspend fun exists(uri: String, isDir: Boolean): Boolean = uri in files || uri in dirs

    override suspend fun list(uri: String): List<SafDocumentFile>? = null

    override suspend fun getPersistedPermissionUris(): List<String>? = listOf(root.substringBefore("/document/"))

    override suspend fun releasePersistedPermission(uri: String): Boolean = true
}
