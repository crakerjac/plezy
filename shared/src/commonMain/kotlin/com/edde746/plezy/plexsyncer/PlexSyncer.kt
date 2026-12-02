package com.edde746.plezy.plexsyncer

// PlexSyncer fork: imports media that PlexSyncer (https://github.com/crakerjac/PlexSyncer) synced into the custom SAF
// download folder's `PlexSyncer/` subfolder as completed downloads, from its `_plezy_meta/manifest.json`. Everything
// PlexSyncer-specific lives in this file; the upstream files only gain small hooks marked `PlexSyncer`.

import com.edde746.plezy.backend.ApiCacheStore
import com.edde746.plezy.data.downloads.DownloadLibraryRepository
import com.edde746.plezy.data.settings.DeviceSetting
import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.downloads.DownloadStorageService
import com.edde746.plezy.downloads.SafStorageOperations
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.BackendKind
import com.edde746.plezy.model.ServerId
import com.edde746.plezy.model.buildGlobalKey
import com.edde746.plezy.plex.PlexCacheParser
import com.edde746.plezy.servers.PlexProfileScopeId
import com.edde746.plezy.strings.T
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** The folder under the custom download folder PlexSyncer syncs into; PLEXSYNCER_DIR in plex_hardlink_sync.py. */
const val PLEX_SYNCER_FOLDER = "PlexSyncer"

/** The manifest, relative to [PLEX_SYNCER_FOLDER]. */
private val MANIFEST_PATH = listOf("_plezy_meta", "manifest.json")

/** The `generatedAt` of the last manifest imported, so opening Downloads can say when a newer one arrived. */
internal data object PlexSyncerLastImported : DeviceSetting<String?>("plexsyncer.lastImportedGeneratedAt", null, String.serializer().nullable)

/** `_plezy_meta/manifest.json` as PlexSyncer writes it. */
@Serializable
internal data class PlexSyncerManifest(
    val serverId: String = "",
    val serverName: String = "",
    val generatedAt: String = "",
    val items: List<PlexSyncerManifestItem> = emptyList(),
)

/** One synced file; the parent and grandparent fields are an episode's season and show. */
@Serializable
internal data class PlexSyncerManifestItem(
    val ratingKey: String = "",
    val type: String = "",
    val relativePath: String = "",
    val title: String = "",
    val summary: String? = null,
    val thumb: String? = null,
    val art: String? = null,
    val duration: Long? = null,
    val year: Int? = null,
    val grandparentTitle: String? = null,
    val grandparentRatingKey: String? = null,
    val grandparentThumb: String? = null,
    val grandparentArt: String? = null,
    val grandparentYear: Int? = null,
    val parentTitle: String? = null,
    val parentRatingKey: String? = null,
    val parentThumb: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

/** What an import did; [error] when it couldn't run at all. */
data class PlexSyncerSummary(
    val imported: Int = 0,
    val skipped: Int = 0,
    val missing: Int = 0,
    val pruned: Int = 0,
    val error: String? = null,
) {
    val isError: Boolean get() = error != null

    val message: String
        get() = error ?: listOfNotNull(
            T.plexSyncer.added(imported).takeIf { imported > 0 },
            T.plexSyncer.alreadyPresent(skipped).takeIf { skipped > 0 },
            T.plexSyncer.removed(pruned).takeIf { pruned > 0 },
            T.plexSyncer.notOnDevice(missing).takeIf { missing > 0 },
        ).joinToString(" ").ifEmpty { T.plexSyncer.upToDate }
}

/**
 * The offline half of an import: the rows and cache entries [PlexSyncerImporter.import] wrote. [importedKeys] are the
 * global keys it registered (to enrich from the server while it's reachable), [staleKeys] the PlexSyncer downloads the
 * manifest no longer lists (PlexSyncer rotated them out), for the caller to delete as the user would.
 */
internal data class PlexSyncerImport(
    val summary: PlexSyncerSummary,
    val serverId: ServerId? = null,
    val importedKeys: List<String> = emptyList(),
    val showKeys: Set<String> = emptySet(),
    val staleKeys: List<String> = emptyList(),
)

/**
 * Reads the manifest and registers every listed file present on the device as a completed download of the active
 * profile: a `downloaded_media` row pointing at the file's SAF URI, the profile's ownership, and pinned Plex metadata
 * (item, season and show) in the profile's cache namespace, which is all offline browsing reads. Needs no server.
 */
internal class PlexSyncerImporter(
    private val library: DownloadLibraryRepository,
    private val storage: DownloadStorageService,
    private val saf: SafStorageOperations,
    private val settings: DeviceSettingsRepository,
    private val cache: ApiCacheStore,
) {
    /** Whether this platform can hold a SAF download folder at all (Android). */
    val isAvailable: Boolean get() = saf.isAvailable

    /** Whether the manifest's `generatedAt` differs from the last imported one; false when it can't be read. */
    suspend fun hasUpdate(): Boolean = try {
        val manifest = (readManifest() as? ManifestRead.Read)?.manifest
        manifest != null && manifest.generatedAt.isNotEmpty() && manifest.generatedAt != settings.value(PlexSyncerLastImported)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d(TAG) { "Manifest update check failed: $e" }
        false
    }

    suspend fun import(profileId: String): PlexSyncerImport {
        val read = readManifest()
        if (read !is ManifestRead.Read) return PlexSyncerImport(PlexSyncerSummary(error = (read as ManifestRead.Failed).error))
        val manifest = read.manifest
        if (manifest.serverId.isEmpty()) return PlexSyncerImport(PlexSyncerSummary(error = T.plexSyncer.noServerId))

        val serverId = ServerId(manifest.serverId)
        val scope = PlexProfileScopeId.of(serverId, profileId).value
        val existing = library.getAllDownloads()
        val existingKeys = existing.mapTo(HashSet()) { it.global_key }
        val manifestKeys = HashSet<String>()
        val stubbed = HashSet<String>()
        val imported = mutableListOf<String>()
        val showKeys = linkedSetOf<String>()
        var skipped = 0
        var missing = 0

        for ((index, item) in manifest.items.withIndex()) {
            if (index % 10 == 9) yield()
            if (item.ratingKey.isEmpty() || item.type.isEmpty() || item.relativePath.isEmpty()) {
                Log.w(TAG) { "Skipping an incomplete manifest item: ${item.ratingKey} ${item.relativePath}" }
                continue
            }
            val globalKey = buildGlobalKey(serverId, item.ratingKey)
            manifestKeys += globalKey
            if (globalKey in existingKeys) {
                skipped++
                continue
            }
            // The SAF walk is the slow part (each level a provider query), so only for items not registered yet.
            val segments = item.relativePath.split('/').filter { it.isNotEmpty() }
            val file = saf.getChild(read.rootUri, segments)
            if (file == null || file.isDir) {
                Log.w(TAG) { "Not on the device yet: ${item.relativePath}" }
                missing++
                continue
            }

            val isEpisode = item.type == "episode"
            if (isEpisode) {
                item.grandparentRatingKey?.takeIf { it.isNotEmpty() && stubbed.add(it) }?.let { showKey ->
                    pin(scope, showKey, showJson(manifest, item, showKey))
                    showKeys += buildGlobalKey(serverId, showKey)
                }
                item.parentRatingKey?.takeIf { it.isNotEmpty() && stubbed.add(it) }?.let { seasonKey ->
                    pin(scope, seasonKey, seasonJson(manifest, item, seasonKey))
                }
            }
            pin(scope, item.ratingKey, itemJson(manifest, item))
            library.insertCompletedExternalDownload(
                serverId = serverId.value,
                clientScopeId = scope,
                ratingKey = item.ratingKey,
                globalKey = globalKey,
                type = item.type,
                parentRatingKey = item.parentRatingKey?.takeIf { isEpisode },
                grandparentRatingKey = item.grandparentRatingKey?.takeIf { isEpisode },
                videoFilePath = file.uri,
                sizeBytes = file.length.takeIf { it >= 0 } ?: saf.size(file.uri) ?: 0L,
                safRootUri = saf.resolvePersistedPermissionUri(file.uri),
                thumbPath = item.thumb,
                profileId = profileId,
                backendId = BackendKind.PLEX.id,
            )
            imported += globalKey
            Log.i(TAG) { "Registered $globalKey -> ${file.uri}" }
        }

        // A PlexSyncer download is one whose file lies under the PlexSyncer folder; one the manifest no longer lists
        // was rotated out by PlexSyncer.
        val rootDocument = documentId(read.rootUri)
        val stale = existing.filter { row ->
            val path = row.video_file_path ?: return@filter false
            path.startsWith("content://") && rootDocument != null &&
                documentId(path)?.startsWith("$rootDocument%2F") == true && row.global_key !in manifestKeys
        }.map { it.global_key }

        if (manifest.generatedAt.isNotEmpty()) settings.set(PlexSyncerLastImported, manifest.generatedAt)
        Log.i(TAG) { "Imported ${imported.size}, skipped $skipped, missing $missing, stale ${stale.size}" }
        return PlexSyncerImport(
            PlexSyncerSummary(imported = imported.size, skipped = skipped, missing = missing),
            serverId,
            imported,
            showKeys,
            stale,
        )
    }

    private sealed interface ManifestRead {
        data class Read(val rootUri: String, val manifest: PlexSyncerManifest) : ManifestRead
        data class Failed(val error: String) : ManifestRead
    }

    private suspend fun readManifest(): ManifestRead {
        val base = storage.safBaseUri ?: return ManifestRead.Failed(T.plexSyncer.noSafFolder)
        val root = saf.getChild(base, listOf(PLEX_SYNCER_FOLDER))?.takeIf { it.isDir }
            ?: return ManifestRead.Failed(T.plexSyncer.folderNotFound)
        val file = saf.getChild(root.uri, MANIFEST_PATH) ?: return ManifestRead.Failed(T.plexSyncer.manifestUnreadable)
        val bytes = readAll(file.uri, file.length) ?: return ManifestRead.Failed(T.plexSyncer.manifestUnreadable)
        val manifest = try {
            JSON.decodeFromString(PlexSyncerManifest.serializer(), bytes.decodeToString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, e) { "Invalid manifest.json" }
            return ManifestRead.Failed(T.plexSyncer.manifestInvalid)
        }
        return ManifestRead.Read(root.uri, manifest)
    }

    private suspend fun readAll(uri: String, knownLength: Long): ByteArray? {
        val length = knownLength.takeIf { it >= 0 } ?: saf.size(uri) ?: return null
        if (length > MAX_MANIFEST_BYTES) return null
        val out = ByteArray(length.toInt())
        var offset = 0
        while (offset < out.size) {
            val chunk = saf.read(uri, offset.toLong(), minOf(CHUNK, out.size - offset)) ?: return null
            if (chunk.isEmpty()) break
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return if (offset == out.size) out else out.copyOf(offset)
    }

    /** Writes [json] as the item's Plex metadata row over what's cached (keeping the server's richer fields) and pins it. */
    private suspend fun pin(scope: String, ratingKey: String, json: JsonObject) {
        val endpoint = "/library/metadata/$ratingKey"
        val cached = PlexCacheParser.extractFirstMetadata(cache.get(scope, endpoint))
        val merged = if (cached != null) JsonObject(cached + json) else json
        cache.put(scope, endpoint, buildJsonObject { put("MediaContainer", buildJsonObject { put("Metadata", JsonArray(listOf(merged))) }) })
        cache.pin(scope, endpoint)
    }

    private fun itemJson(manifest: PlexSyncerManifest, item: PlexSyncerManifestItem) = plexJson(
        "ratingKey" to item.ratingKey,
        "type" to item.type,
        "title" to item.title,
        "summary" to item.summary,
        "thumb" to item.thumb,
        "art" to item.art,
        "duration" to item.duration,
        "year" to item.year?.takeIf { item.type == "movie" },
        "index" to item.episodeNumber,
        "parentIndex" to item.seasonNumber,
        "parentRatingKey" to item.parentRatingKey,
        "parentTitle" to item.parentTitle,
        "parentThumb" to item.parentThumb,
        "grandparentRatingKey" to item.grandparentRatingKey,
        "grandparentTitle" to item.grandparentTitle,
        "grandparentThumb" to item.grandparentThumb,
        "grandparentArt" to item.grandparentArt,
        "serverName" to manifest.serverName.ifEmpty { null },
    )

    private fun showJson(manifest: PlexSyncerManifest, item: PlexSyncerManifestItem, showKey: String) = plexJson(
        "ratingKey" to showKey,
        "type" to "show",
        "title" to item.grandparentTitle,
        "thumb" to item.grandparentThumb,
        "art" to item.grandparentArt,
        "year" to item.grandparentYear,
        "serverName" to manifest.serverName.ifEmpty { null },
    )

    private fun seasonJson(manifest: PlexSyncerManifest, item: PlexSyncerManifestItem, seasonKey: String) = plexJson(
        "ratingKey" to seasonKey,
        "type" to "season",
        "title" to item.parentTitle,
        "index" to item.seasonNumber,
        "thumb" to (item.parentThumb ?: item.grandparentThumb),
        "art" to item.grandparentArt,
        "parentRatingKey" to item.grandparentRatingKey,
        "parentTitle" to item.grandparentTitle,
        "parentThumb" to item.grandparentThumb,
        "serverName" to manifest.serverName.ifEmpty { null },
    )

    private companion object {
        const val TAG = "PlexSyncer"
        const val CHUNK = 256 * 1024
        const val MAX_MANIFEST_BYTES = 64L * 1024 * 1024
        val JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }

        /** Plex wire-format metadata of the non-null [fields]. */
        fun plexJson(vararg fields: Pair<String, Any?>): JsonObject = JsonObject(
            fields.mapNotNull { (key, value) ->
                val element: JsonElement = when (value) {
                    null -> return@mapNotNull null
                    is String -> JsonPrimitive(value)
                    is Number -> JsonPrimitive(value)
                    else -> JsonPrimitive(value.toString())
                }
                key to element
            }.toMap(),
        )

        /** The (still percent-encoded) document id of a SAF document URI: `primary%3APlezy%2FPlexSyncer`. */
        fun documentId(uri: String): String? = uri.substringAfterLast("/document/", "").ifEmpty { null }
    }
}
