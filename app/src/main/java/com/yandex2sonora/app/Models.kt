package com.yandex2sonora.app

import android.net.Uri

data class YaAccount(
    val uid: String,
    val displayName: String,
    val login: String
)

data class YaPlaylist(
    val id: String, // "likes" or kind string
    val title: String,
    val trackCount: Int,
    val isLikes: Boolean = false
)

data class YaTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationSec: Int,
    val genreRaw: String = "",
    val genreRu: String = "Другое",
    val mood: String = "any",
    val coverUrl: String = ""
)

data class LocalAudioTrack(
    val id: String,
    val uri: Uri,
    val displayName: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationSec: Int,
    val sizeBytes: Long,
    val mimeType: String,
    val folderName: String = ""
)

data class TrackMatch(
    val yaTrack: YaTrack,
    val localTrack: LocalAudioTrack?,
    val score: Double
)

object GenreMapper {

    fun toRussianBucket(rawGenre: String?): String {
        val g = (rawGenre ?: "").trim().lowercase()
        if (g.isEmpty()) return "Другое"
        return when {
            g.contains("metal") || g.contains("hardcore") || g.contains("core") && g.contains("metal") -> "Метал"
            g.contains("rock") || g.contains("punk") || g.contains("grunge") || g.contains("postpunk") -> "Рок"
            g.contains("rap") || g.contains("hiphop") || g.contains("hip-hop") || g.contains("trap") || g.contains("phonk") -> "Хип-хоп / Рэп"
            g.contains("electr") || g.contains("dance") || g.contains("house") || g.contains("techno") ||
                g.contains("trance") || g.contains("dnb") || g.contains("drum") || g.contains("edm") ||
                g.contains("dubstep") || g.contains("synth") || g.contains("ambient") || g.contains("lofi") -> "Электроника"
            g.contains("indie") || g.contains("alt") || g.contains("shoegaze") || g.contains("britpop") -> "Альтернатива / Инди"
            g.contains("jazz") || g.contains("blues") || g.contains("soul") || g.contains("funk") || g.contains("rnb") -> "Джаз / Блюз"
            g.contains("classic") || g.contains("instr") || g.contains("neoclassic") || g.contains("piano") -> "Классика / Инструментал"
            g.contains("soundtrack") || g.contains("ost") || g.contains("film") || g.contains("game") || g.contains("anime") -> "Саундтреки"
            g.contains("shanson") || g.contains("chanson") || g.contains("folk") || g.contains("bard") || g.contains("ethnic") || g.contains("country") -> "Шансон / Фолк"
            g.contains("pop") || g.contains("disco") || g.contains("estrada") || g.contains("kpop") -> "Поп"
            else -> "Другое"
        }
    }

    /**
     * Maps Yandex genre & playlist name into Sonora's offline "Моя волна" moods:
     * energetic | chill | sad | drive | any
     */
    fun toSonoraMood(rawGenre: String?, playlistTitle: String = ""): String {
        val g = (rawGenre ?: "").trim().lowercase()
        val p = playlistTitle.trim().lowercase()
        val combined = "$g $p"
        return when {
            Regex("(груст|печал|лирик|дожд|осен|меланх|sad|melanchol|blues|emo|doomer)").containsMatchIn(combined) -> "sad"
            Regex("(дорог|машин|авто|трасс|ночной город|drive|car|road|synthwave|retrowave|phonk)").containsMatchIn(combined) -> "drive"
            Regex("(спокой|чил|релакс|сон|ноч|уют|лоуфай|lofi|lo-fi|ambient|chill|relax|jazz|classic|acoustic|folk|ballad)").containsMatchIn(combined) -> "chill"
            Regex("(бодр|спорт|тренир|бег|драйв|клуб|танц|рок|метал|rock|metal|punk|dance|house|techno|dnb|edm|dubstep|trap|rap|hiphop|pop|disco|electr|party|workout)").containsMatchIn(combined) -> "energetic"
            else -> "any"
        }
    }
}
