package com.yandex2sonora.app

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlin.math.abs

object LocalAudioScanner {

    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "alac")

    fun scanMediaStore(context: Context, minDurationSec: Int = 15): List<LocalAudioTrack> {
        val results = mutableListOf<LocalAudioTrack>()
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE
        )

        val selection = "${MediaStore.Audio.Media.DURATION} >= ? AND ${MediaStore.Audio.Media.SIZE} > 0"
        val selectionArgs = arrayOf((minDurationSec * 1000L).toString())
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        context.contentResolver.query(collection, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val displayName = cursor.getString(nameCol)?.trim().orEmpty()
                val ext = displayName.substringAfterLast('.', "").lowercase()
                val mime = cursor.getString(mimeCol)?.trim().orEmpty()
                if (ext.isNotEmpty() && ext !in AUDIO_EXTS && !mime.startsWith("audio/")) continue

                val uri = ContentUris.withAppendedId(collection, id)
                val rawTitle = cursor.getString(titleCol)?.trim().orEmpty()
                val rawArtist = cursor.getString(artistCol)?.trim().orEmpty()
                val rawAlbum = cursor.getString(albumCol)?.trim().orEmpty()
                val durSec = (cursor.getLong(durCol) / 1000L).toInt()
                val size = cursor.getLong(sizeCol)

                val (fallbackArtist, fallbackTitle) = parseFilename(displayName)
                val cleanArtist = if (rawArtist.isBlank() || rawArtist == "<unknown>") fallbackArtist else rawArtist
                val cleanTitle = if (rawTitle.isBlank() || rawTitle == "<unknown>") fallbackTitle else rawTitle
                val cleanAlbum = if (rawAlbum == "<unknown>") "" else rawAlbum

                results.add(
                    LocalAudioTrack(
                        id = "ms_$id",
                        uri = uri,
                        displayName = displayName.ifBlank { "$cleanTitle.mp3" },
                        title = cleanTitle.ifBlank { displayName },
                        artist = cleanArtist.ifBlank { "Неизвестный исполнитель" },
                        album = cleanAlbum,
                        durationSec = durSec,
                        sizeBytes = size,
                        mimeType = mime.ifBlank { guessMime(displayName) }
                    )
                )
            }
        }
        return results
    }

    fun scanDocumentTree(context: Context, treeUri: Uri): List<LocalAudioTrack> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val found = mutableListOf<LocalAudioTrack>()
        walkDocumentFile(context, root, found)
        return found
    }

    fun scanPickedFiles(context: Context, uris: List<Uri>): List<LocalAudioTrack> {
        return uris.mapNotNull { uri ->
            val doc = DocumentFile.fromSingleUri(context, uri)
            val name = doc?.name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "track.mp3"
            val size = doc?.length() ?: 0L
            val mime = doc?.type ?: guessMime(name)
            buildTrackFromUri(context, uri, name, size, mime)
        }
    }

    private fun walkDocumentFile(context: Context, dir: DocumentFile, out: MutableList<LocalAudioTrack>) {
        val children = dir.listFiles()
        for (child in children) {
            if (child.isDirectory) {
                walkDocumentFile(context, child, out)
            } else if (child.isFile) {
                val name = child.name ?: continue
                val ext = name.substringAfterLast('.', "").lowercase()
                val mime = child.type.orEmpty()
                if (ext !in AUDIO_EXTS && !mime.startsWith("audio/")) continue
                buildTrackFromUri(
                    context = context,
                    uri = child.uri,
                    displayName = name,
                    size = child.length(),
                    mime = mime.ifBlank { guessMime(name) }
                )?.let { out.add(it) }
            }
        }
    }

    private fun buildTrackFromUri(
        context: Context,
        uri: Uri,
        displayName: String,
        size: Long,
        mime: String
    ): LocalAudioTrack? {
        val (fallbackArtist, fallbackTitle) = parseFilename(displayName)
        var title = fallbackTitle
        var artist = fallbackArtist
        var album = ""
        var durationSec = 0

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                title = it
            }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                artist = it
            }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                album = it
            }
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let {
                durationSec = (it / 1000L).toInt()
            }
        } catch (_: Exception) {
            // Fallback to filename metadata
        } finally {
            runCatching { mmr.release() }
        }

        return LocalAudioTrack(
            id = "uri_${uri.toString().hashCode().toUInt()}",
            uri = uri,
            displayName = displayName,
            title = title.ifBlank { displayName },
            artist = artist.ifBlank { "Неизвестный исполнитель" },
            album = album,
            durationSec = durationSec,
            sizeBytes = size,
            mimeType = mime
        )
    }

    private fun parseFilename(displayName: String): Pair<String, String> {
        val base = displayName.substringBeforeLast('.').replace('_', ' ').trim()
        for (sep in listOf(" — ", " – ", " - ")) {
            val idx = base.indexOf(sep)
            if (idx > 0 && idx < base.length - sep.length) {
                return base.substring(0, idx).trim() to base.substring(idx + sep.length).trim()
            }
        }
        return "" to base
    }

    fun guessMime(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4", "aac" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            else -> "audio/mpeg"
        }
    }

    // ---------- Smart Fuzzy Matcher (matches Sonora's yandex-import.js) ----------

    fun normalizeText(str: String?): String {
        if (str.isNullOrBlank()) return ""
        return str.lowercase()
            .replace('ё', 'е')
            .replace(Regex("\\((?:feat\\.?|ft\\.?|prod\\.?|remix|remaster|version|live|radio edit|explicit)[^)]*\\)", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\[(?:feat\\.?|ft\\.?|prod\\.?|remix|remaster|version|live|explicit)[^\\]]*\\]", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\b(?:feat\\.?|ft\\.?|featuring)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun tokenSet(str: String): Set<String> {
        val n = normalizeText(str)
        if (n.isEmpty()) return emptySet()
        return n.split(' ').filter { it.isNotEmpty() }.toSet()
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var inter = 0
        for (w in a) if (w in b) inter++
        val union = a.size + b.size - inter
        return if (union == 0) 0.0 else inter.toDouble() / union.toDouble()
    }

    fun matchScore(ya: YaTrack, local: LocalAudioTrack): Double {
        val yTitle = normalizeText(ya.title)
        val lTitle = normalizeText(local.title)
        val yArtist = normalizeText(ya.artist)
        val lArtist = normalizeText(local.artist)
        val lFile = normalizeText(local.displayName.substringBeforeLast('.'))

        if (yTitle.isEmpty()) return 0.0

        var score = if (yTitle == lTitle && yArtist.isNotEmpty() && lArtist.isNotEmpty() &&
            (yArtist == lArtist || lArtist.contains(yArtist) || yArtist.contains(lArtist))
        ) {
            1.0
        } else {
            val titleSim = if (yTitle == lTitle) 1.0 else jaccard(tokenSet(yTitle), tokenSet(lTitle))
            val artistSim = if (yArtist.isNotEmpty() && lArtist.isNotEmpty()) {
                if (yArtist == lArtist || lArtist.contains(yArtist) || yArtist.contains(lArtist)) 1.0
                else jaccard(tokenSet(yArtist), tokenSet(lArtist))
            } else 0.0

            val fullYa = tokenSet("${ya.artist} ${ya.title}")
            val fullLocal = tokenSet("${local.artist} ${local.title}")
            val fullFile = tokenSet(lFile)
            val combinedSim = maxOf(jaccard(fullYa, fullLocal), jaccard(fullYa, fullFile))

            if (yArtist.isNotEmpty() && lArtist.isNotEmpty()) {
                maxOf(titleSim * 0.65 + artistSim * 0.35, combinedSim * 0.95)
            } else {
                maxOf(titleSim * 0.85, combinedSim)
            }
        }

        // Small duration agreement boost/penalty when both durations are known
        if (ya.durationSec > 0 && local.durationSec > 0) {
            val diff = abs(ya.durationSec - local.durationSec)
            if (diff <= 4) score = (score + 0.05).coerceAtMost(1.0)
            else if (diff > 40) score *= 0.85
        }
        return score
    }

    fun findBestMatch(
        ya: YaTrack,
        locals: List<LocalAudioTrack>,
        threshold: Double = 0.60
    ): TrackMatch {
        var best: LocalAudioTrack? = null
        var bestScore = 0.0
        for (local in locals) {
            val s = matchScore(ya, local)
            if (s > bestScore) {
                bestScore = s
                best = local
            }
        }
        return if (best != null && bestScore >= threshold) {
            TrackMatch(ya, best, bestScore)
        } else {
            TrackMatch(ya, null, bestScore)
        }
    }
}
