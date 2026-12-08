package com.yandex2sonora.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ExportedPlaylistData(
    val playlist: YaPlaylist,
    val tracks: List<YaTrack>
)

data class BuiltSonoraPackage(
    val jsonFile: File,
    val csvFile: File,
    val zipFile: File?,
    val playlistsCount: Int,
    val totalTracksCount: Int,
    val matchedTracksCount: Int,
    val includedAudioCount: Int,
    val totalZipBytes: Long
)

object SonoraBundleBuilder {

    fun getTransferDir(context: Context): File {
        val dir = File(context.cacheDir, "sonora_transfer")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun buildPackage(
        context: Context,
        yandexPlaylists: List<ExportedPlaylistData>,
        localAudioTracks: List<LocalAudioTrack>,
        includeAudioInZip: Boolean,
        includeUnmatchedLocalAudio: Boolean,
        generateGenrePlaylists: Boolean,
        onProgress: (stage: String, current: Int, total: Int) -> Unit
    ): BuiltSonoraPackage {
        val transferDir = getTransferDir(context)
        val jsonFile = File(transferDir, "sonora-export.json")
        val csvFile = File(transferDir, "yandex_music_sonora.csv")
        val zipFile = if (includeAudioInZip) File(transferDir, "sonora-bundle.zip") else null

        // Collect liked track keys from "Мне нравится"
        val likedTrackIds = mutableSetOf<String>()
        val likedNormKeys = mutableSetOf<String>()
        for (plData in yandexPlaylists) {
            if (plData.playlist.isLikes) {
                for (t in plData.tracks) {
                    if (t.id.isNotBlank()) likedTrackIds.add(t.id)
                    likedNormKeys.add(normTrackKey(t.artist, t.title))
                }
            }
        }

        // Match Yandex tracks to local audio files
        val matchCache = mutableMapOf<String, LocalAudioTrack?>()
        val matchedLocalById = linkedMapOf<String, LocalAudioTrack>()
        val enrichedMetaByLocalId = mutableMapOf<String, YaTrack>()
        val likedLocalIds = mutableSetOf<String>()

        val allYaCount = yandexPlaylists.sumOf { it.tracks.size }
        var processedYa = 0
        var matchedYaOccurrences = 0

        val playlistsWithMatches = mutableListOf<Pair<ExportedPlaylistData, List<Pair<YaTrack, LocalAudioTrack?>>>>()

        for (plData in yandexPlaylists) {
            val paired = mutableListOf<Pair<YaTrack, LocalAudioTrack?>>()
            for (t in plData.tracks) {
                val cacheKey = if (t.id.isNotBlank()) "id:${t.id}" else normTrackKey(t.artist, t.title)
                val local = if (localAudioTracks.isEmpty()) {
                    null
                } else {
                    matchCache.getOrPut(cacheKey) {
                        LocalAudioScanner.findBestMatch(t, localAudioTracks).localTrack
                    }
                }
                if (local != null) {
                    matchedYaOccurrences++
                    matchedLocalById[local.id] = local
                    if (!enrichedMetaByLocalId.containsKey(local.id)) {
                        enrichedMetaByLocalId[local.id] = t
                    }
                    if (plData.playlist.isLikes || t.id in likedTrackIds || normTrackKey(t.artist, t.title) in likedNormKeys) {
                        likedLocalIds.add(local.id)
                    }
                }
                paired.add(t to local)
                processedYa++
                if (processedYa % 25 == 0 || processedYa == allYaCount) {
                    onProgress("Сопоставление треков с локальными файлами...", processedYa, allYaCount.coerceAtLeast(1))
                }
            }
            playlistsWithMatches.add(plData to paired)
        }

        // Determine final list of local audio files to pack into ZIP
        val audioToPack = linkedMapOf<String, LocalAudioTrack>()
        if (includeAudioInZip) {
            matchedLocalById.values.forEach { audioToPack[it.id] = it }
            if (includeUnmatchedLocalAudio) {
                localAudioTracks.forEach { audioToPack.putIfAbsent(it.id, it) }
            }
        }

        // Assign deterministic unique safe paths inside ZIP: audio/0001_filename.ext
        val bundlePathByLocalId = mutableMapOf<String, String>()
        val usedNames = mutableSetOf<String>()
        var idx = 1
        for (local in audioToPack.values) {
            val safe = sanitizeZipName(local.displayName, idx)
            var candidate = "audio/${"%04d".format(idx)}_$safe"
            while (!usedNames.add(candidate.lowercase())) {
                idx++
                candidate = "audio/${"%04d".format(idx)}_$safe"
            }
            bundlePathByLocalId[local.id] = candidate
            idx++
        }

        // Optional genre playlists generated from Yandex metadata
        val genrePlaylists = mutableListOf<Pair<String, List<Pair<YaTrack, LocalAudioTrack?>>>>()
        if (generateGenrePlaylists) {
            val byGenre = linkedMapOf<String, MutableList<Pair<YaTrack, LocalAudioTrack?>>>()
            val seenPerGenre = mutableMapOf<String, MutableSet<String>>()
            for ((_, paired) in playlistsWithMatches) {
                for ((track, local) in paired) {
                    val g = track.genreRu.ifBlank { "Другое" }
                    val key = if (track.id.isNotBlank()) track.id else normTrackKey(track.artist, track.title)
                    val seen = seenPerGenre.getOrPut(g) { mutableSetOf() }
                    if (seen.add(key)) {
                        byGenre.getOrPut(g) { mutableListOf() }.add(track to local)
                    }
                }
            }
            byGenre.entries
                .filter { it.value.size >= 3 }
                .sortedByDescending { it.value.size }
                .forEach { (genre, list) ->
                    genrePlaylists.add("Жанр: $genre (ЯМ)" to list)
                }
        }

        // Build JSON export for Sonora
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val rootJson = JSONObject()
        rootJson.put("format", "sonora-export-v1")
        rootJson.put("exportedAt", isoFmt.format(Date()))
        rootJson.put("source", "yandex2sonora")

        val audioCatalogArr = JSONArray()
        for (local in audioToPack.values) {
            val bp = bundlePathByLocalId[local.id] ?: continue
            val yaMeta = enrichedMetaByLocalId[local.id]
            val obj = JSONObject()
            obj.put("bundlePath", bp)
            obj.put("fileName", local.displayName)
            obj.put("title", yaMeta?.title?.ifBlank { local.title } ?: local.title)
            obj.put("artist", yaMeta?.artist?.ifBlank { local.artist } ?: local.artist)
            obj.put("album", yaMeta?.album?.ifBlank { local.album } ?: local.album)
            obj.put("durationSec", if (local.durationSec > 0) local.durationSec else (yaMeta?.durationSec ?: 0))
            obj.put("genre", yaMeta?.genreRu ?: "")
            obj.put("mood", yaMeta?.mood ?: "any")
            obj.put("liked", local.id in likedLocalIds)
            obj.put("mimeType", local.mimeType)
            obj.put("sizeBytes", local.sizeBytes)
            audioCatalogArr.put(obj)
        }
        rootJson.put("audioCatalog", audioCatalogArr)

        val playlistsArr = JSONArray()
        fun appendPlaylistJson(name: String, isLikes: Boolean, source: String, tracks: List<Pair<YaTrack, LocalAudioTrack?>>) {
            val plObj = JSONObject()
            plObj.put("name", name)
            plObj.put("source", source)
            plObj.put("isLikes", isLikes)
            val trArr = JSONArray()
            for ((t, local) in tracks) {
                val isLiked = isLikes || t.id in likedTrackIds || normTrackKey(t.artist, t.title) in likedNormKeys
                val trObj = JSONObject()
                trObj.put("title", t.title)
                trObj.put("artist", t.artist)
                trObj.put("album", t.album)
                trObj.put("durationSec", t.durationSec)
                trObj.put("genre", t.genreRu)
                trObj.put("mood", t.mood)
                trObj.put("liked", isLiked)
                if (t.id.isNotBlank()) trObj.put("yandexTrackId", t.id)
                if (local != null) {
                    bundlePathByLocalId[local.id]?.let { trObj.put("bundlePath", it) }
                    trObj.put("fileName", local.displayName)
                }
                trArr.put(trObj)
            }
            plObj.put("tracks", trArr)
            playlistsArr.put(plObj)
        }

        for ((plData, paired) in playlistsWithMatches) {
            appendPlaylistJson(plData.playlist.title, plData.playlist.isLikes, "yandex", paired)
        }
        for ((genreName, paired) in genrePlaylists) {
            appendPlaylistJson(genreName, false, "yandex", paired)
        }
        rootJson.put("playlists", playlistsArr)

        val statsObj = JSONObject()
        statsObj.put("playlistsCount", playlistsArr.length())
        statsObj.put("tracksCount", allYaCount)
        statsObj.put("matchedAudioCount", matchedLocalById.size)
        statsObj.put("includedAudioCount", audioToPack.size)
        rootJson.put("stats", statsObj)

        val jsonBytes = rootJson.toString(2).toByteArray(Charsets.UTF_8)
        jsonFile.writeBytes(jsonBytes)

        // Build CSV export (compatible with Sonora + generic tools)
        val csvSb = StringBuilder()
        csvSb.append('\uFEFF')
        csvSb.append("Title,Artist,Album,Duration,Genre,Liked,Playlist\n")
        for ((plData, paired) in playlistsWithMatches) {
            for ((t, _) in paired) {
                val isLiked = plData.playlist.isLikes || t.id in likedTrackIds
                csvSb.append(csvEsc(t.title)).append(',')
                    .append(csvEsc(t.artist)).append(',')
                    .append(csvEsc(t.album)).append(',')
                    .append(formatDuration(t.durationSec)).append(',')
                    .append(csvEsc(t.genreRu)).append(',')
                    .append(if (isLiked) "1" else "0").append(',')
                    .append(csvEsc(plData.playlist.title)).append('\n')
            }
        }
        val csvBytes = csvSb.toString().toByteArray(Charsets.UTF_8)
        csvFile.writeBytes(csvBytes)

        // Build STORED ZIP bundle (instant unpacking on iOS Safari with 0% decompression overhead)
        var finalZipBytes = 0L
        if (zipFile != null) {
            if (zipFile.exists()) zipFile.delete()
            val totalFilesToPack = audioToPack.size + 2
            var packed = 0
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile), 65536)).use { zos ->
                putStoredBytes(zos, "sonora-export.json", jsonBytes)
                packed++
                putStoredBytes(zos, "yandex_music_sonora.csv", csvBytes)
                packed++
                onProgress("Упаковка метаданных...", packed, totalFilesToPack)

                val buf = ByteArray(65536)
                for (local in audioToPack.values) {
                    val entryPath = bundlePathByLocalId[local.id] ?: continue
                    val ok = putStoredUri(context, zos, entryPath, local.uri, buf)
                    packed++
                    if (ok) {
                        onProgress("Упаковка аудио: ${local.displayName}", packed, totalFilesToPack)
                    }
                }
            }
            finalZipBytes = zipFile.length()
        }

        return BuiltSonoraPackage(
            jsonFile = jsonFile,
            csvFile = csvFile,
            zipFile = zipFile,
            playlistsCount = playlistsArr.length(),
            totalTracksCount = allYaCount,
            matchedTracksCount = matchedYaOccurrences,
            includedAudioCount = audioToPack.size,
            totalZipBytes = finalZipBytes
        )
    }

    private fun putStoredBytes(zos: ZipOutputStream, name: String, data: ByteArray) {
        val crc = CRC32().apply { update(data) }.value
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = data.size.toLong()
            compressedSize = data.size.toLong()
            this.crc = crc
        }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    private fun putStoredUri(
        context: Context,
        zos: ZipOutputStream,
        entryPath: String,
        uri: Uri,
        buf: ByteArray
    ): Boolean {
        // Pass 1: compute exact byte length and CRC32 (required by ZIP STORED header)
        val crc = CRC32()
        var totalLen = 0L
        val pass1Ok = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    crc.update(buf, 0, r)
                    totalLen += r
                }
                true
            } ?: false
        }.getOrDefault(false)

        if (!pass1Ok || totalLen <= 0L) return false

        // Pass 2: stream bytes directly into ZIP
        return runCatching {
            val entry = ZipEntry(entryPath).apply {
                method = ZipEntry.STORED
                size = totalLen
                compressedSize = totalLen
                this.crc = crc.value
            }
            zos.putNextEntry(entry)
            context.contentResolver.openInputStream(uri)?.use { input ->
                var written = 0L
                while (written < totalLen) {
                    val toRead = minOf(buf.size.toLong(), totalLen - written).toInt()
                    val r = input.read(buf, 0, toRead)
                    if (r <= 0) break
                    zos.write(buf, 0, r)
                    written += r
                }
            }
            zos.closeEntry()
            true
        }.getOrDefault(false)
    }

    fun copyToDownloads(context: Context, sourceFile: File, displayName: String, mimeType: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Sonora")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Не удалось создать файл в Загрузках")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, 65536)
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Загрузки/Sonora/$displayName"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Sonora")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, displayName)
            sourceFile.copyTo(outFile, overwrite = true)
            return outFile.absolutePath
        }
    }

    private fun normTrackKey(artist: String, title: String): String {
        return "${LocalAudioScanner.normalizeText(artist)}::${LocalAudioScanner.normalizeText(title)}"
    }

    private fun sanitizeZipName(name: String, idx: Int): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
        return if (cleaned.isNotEmpty()) cleaned else "track_$idx.mp3"
    }

    private fun csvEsc(v: String): String {
        val needs = v.contains(',') || v.contains('"') || v.contains('\n') || v.contains('\r')
        return if (needs) "\"" + v.replace("\"", "\"\"") + "\"" else v
    }

    private fun formatDuration(sec: Int): String {
        if (sec <= 0) return ""
        return "${sec / 60}:${"%02d".format(sec % 60)}"
    }
}
