package com.yandex2sonora.app

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class YandexMusicApi(private val token: String) {

    companion object {
        const val BASE_URL = "https://api.music.yandex.net"
        const val OAUTH_URL =
            "https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(35, TimeUnit.SECONDS)
        .build()

    private fun getJson(path: String): JSONObject {
        val req = Request.Builder()
            .url(BASE_URL + path)
            .header("Authorization", "OAuth $token")
            .header("X-Yandex-Music-Client", "YandexMusicAndroid/24023621")
            .header("Accept", "application/json")
            .header("Accept-Language", "ru")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Яндекс API HTTP ${resp.code}: ${body.take(180)}")
            }
            return JSONObject(body)
        }
    }

    private fun postFormJson(path: String, form: Map<String, String>): JSONObject {
        val fb = FormBody.Builder()
        form.forEach { (k, v) -> fb.add(k, v) }
        val req = Request.Builder()
            .url(BASE_URL + path)
            .header("Authorization", "OAuth $token")
            .header("X-Yandex-Music-Client", "YandexMusicAndroid/24023621")
            .header("Accept", "application/json")
            .header("Accept-Language", "ru")
            .post(fb.build())
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Яндекс API HTTP ${resp.code}: ${body.take(180)}")
            }
            return JSONObject(body)
        }
    }

    fun fetchAccount(): YaAccount {
        val root = getJson("/account/status")
        val account = root.optJSONObject("result")?.optJSONObject("account")
            ?: throw IOException("Не удалось получить профиль Яндекс Музыки — войдите снова.")
        val uid = account.optString("uid", "").ifEmpty {
            account.optLong("uid", 0L).takeIf { it > 0L }?.toString().orEmpty()
        }
        if (uid.isEmpty()) throw IOException("Пустой UID в ответе Яндекс Музыки.")
        val displayName = account.optString("displayName", "")
            .ifBlank { account.optString("fullName", "") }
            .ifBlank { account.optString("login", "Пользователь") }
        val login = account.optString("login", uid)
        return YaAccount(uid = uid, displayName = displayName, login = login)
    }

    fun fetchPlaylists(uid: String): List<YaPlaylist> {
        val list = mutableListOf<YaPlaylist>()

        // 1. Liked tracks ("Мне нравится")
        val likesCount = runCatching {
            val likesRoot = getJson("/users/$uid/likes/tracks")
            likesRoot.optJSONObject("result")
                ?.optJSONObject("library")
                ?.optJSONArray("tracks")
                ?.length() ?: 0
        }.getOrDefault(0)
        list.add(
            YaPlaylist(
                id = "likes",
                title = "Мне нравится (Яндекс Музыка)",
                trackCount = likesCount,
                isLikes = true
            )
        )

        // 2. User playlists
        val plRoot = getJson("/users/$uid/playlists/list")
        val arr = plRoot.optJSONArray("result") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val kind = obj.optString("kind", "").ifEmpty { obj.optInt("kind", -1).toString() }
            if (kind.isEmpty() || kind == "-1") continue
            val title = obj.optString("title", "Плейлист $kind").ifBlank { "Плейлист $kind" }
            val count = obj.optInt("trackCount", 0)
            list.add(YaPlaylist(id = kind, title = title, trackCount = count, isLikes = false))
        }
        return list
    }

    fun fetchPlaylistTracks(
        uid: String,
        playlist: YaPlaylist,
        onProgress: ((Int, Int) -> Unit)? = null
    ): List<YaTrack> {
        return if (playlist.isLikes) {
            fetchLikedTracks(uid, playlist.title, onProgress)
        } else {
            fetchRegularPlaylistTracks(uid, playlist, onProgress)
        }
    }

    private fun fetchLikedTracks(
        uid: String,
        playlistTitle: String,
        onProgress: ((Int, Int) -> Unit)?
    ): List<YaTrack> {
        val root = getJson("/users/$uid/likes/tracks")
        val arr = root.optJSONObject("result")
            ?.optJSONObject("library")
            ?.optJSONArray("tracks") ?: return emptyList()

        val ids = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            val albumId = obj.optString("albumId", "")
            if (id.isNotEmpty()) {
                ids.add(if (albumId.isNotEmpty()) "$id:$albumId" else id)
            }
        }
        return fetchTracksByIds(ids, playlistTitle, onProgress)
    }

    private fun fetchRegularPlaylistTracks(
        uid: String,
        playlist: YaPlaylist,
        onProgress: ((Int, Int) -> Unit)?
    ): List<YaTrack> {
        val root = getJson("/users/$uid/playlists/${playlist.id}")
        val arr = root.optJSONObject("result")?.optJSONArray("tracks") ?: return emptyList()
        val parsed = mutableListOf<YaTrack>()
        val missingIds = mutableListOf<String>()
        val orderSlots = mutableListOf<Pair<String, YaTrack?>>()

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val trackObj = item.optJSONObject("track")
            if (trackObj != null && trackObj.optString("title", "").isNotBlank()) {
                val tr = parseTrackJson(trackObj, playlist.title)
                if (tr != null) {
                    orderSlots.add(tr.id to tr)
                    parsed.add(tr)
                }
            } else {
                val id = item.optString("id", "")
                val albumId = item.optString("albumId", "")
                if (id.isNotEmpty()) {
                    val key = if (albumId.isNotEmpty()) "$id:$albumId" else id
                    orderSlots.add(id to null)
                    missingIds.add(key)
                }
            }
        }

        if (missingIds.isEmpty()) {
            onProgress?.invoke(parsed.size, parsed.size)
            return parsed
        }

        val fetched = fetchTracksByIds(missingIds, playlist.title, onProgress)
            .associateBy { it.id }

        return orderSlots.mapNotNull { (id, inlineTrack) ->
            inlineTrack ?: fetched[id]
        }
    }

    private fun fetchTracksByIds(
        ids: List<String>,
        playlistTitle: String,
        onProgress: ((Int, Int) -> Unit)?
    ): List<YaTrack> {
        if (ids.isEmpty()) return emptyList()
        val result = mutableListOf<YaTrack>()
        val chunkSize = 100
        var done = 0
        for (chunk in ids.chunked(chunkSize)) {
            val resp = postFormJson("/tracks", mapOf("track-ids" to chunk.joinToString(",")))
            val arr = resp.optJSONArray("result") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseTrackJson(obj, playlistTitle)?.let { result.add(it) }
            }
            done += chunk.size
            onProgress?.invoke(done.coerceAtMost(ids.size), ids.size)
        }
        return result
    }

    private fun parseTrackJson(obj: JSONObject, playlistTitle: String): YaTrack? {
        val title = obj.optString("title", "").trim()
        if (title.isEmpty()) return null
        val version = obj.optString("version", "").trim()
        val fullTitle = if (version.isNotEmpty() && !title.contains(version, ignoreCase = true)) {
            "$title ($version)"
        } else {
            title
        }

        val artistsArr = obj.optJSONArray("artists")
        val artistNames = mutableListOf<String>()
        if (artistsArr != null) {
            for (i in 0 until artistsArr.length()) {
                val name = artistsArr.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
                if (name.isNotEmpty()) artistNames.add(name)
            }
        }
        val artist = artistNames.joinToString(", ").ifBlank { "Неизвестный исполнитель" }

        val albumsArr = obj.optJSONArray("albums")
        val firstAlbum = if (albumsArr != null && albumsArr.length() > 0) albumsArr.optJSONObject(0) else null
        val album = firstAlbum?.optString("title", "")?.trim().orEmpty()
        val genreRaw = firstAlbum?.optString("genre", "")?.trim().orEmpty()
        val durationSec = (obj.optLong("durationMs", 0L) / 1000L).toInt()
        val rawCover = obj.optString("coverUri", "").ifBlank { firstAlbum?.optString("coverUri", "").orEmpty() }
        val coverUrl = if (rawCover.isNotBlank()) {
            "https://" + rawCover.replace("%%", "400x400")
        } else {
            ""
        }

        return YaTrack(
            id = obj.optString("id", ""),
            title = fullTitle,
            artist = artist,
            album = album,
            durationSec = durationSec,
            genreRaw = genreRaw,
            genreRu = GenreMapper.toRussianBucket(genreRaw),
            mood = GenreMapper.toSonoraMood(genreRaw, playlistTitle),
            coverUrl = coverUrl
        )
    }
}
