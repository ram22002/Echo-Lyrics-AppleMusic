package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingTextInput
import dev.brahmkshatriya.echo.common.settings.Settings

/**
 * Apple Music.
 *
 * Candidate discovery uses the keyless iTunes Search API. The lyric TTML itself is served by
 * amp-api.music.apple.com and requires BOTH a developer token and the user's subscriber
 * `media-user-token`. Only the latter can be supplied by a user, so on its own it is not
 * enough; this extension therefore reports a clear error instead of guessing.
 */
internal class AppleMusicSource : LyricsSource {

    private val throttle = Throttle(400)

    override suspend fun search(track: Track, settings: Settings?): List<Lyrics> {
        val query = track.query()
        if (query.title.isBlank() || query.artist.isBlank()) return emptyList()
        throttle.await()
        val term = Http.encode(track.title + " " + query.artist)
        val body = runCatching {
            Http.get("https://itunes.apple.com/search?term=$term&entity=song&limit=5")
        }.getOrNull() ?: return emptyList()
        val results = runCatching { Http.json(body).obj()?.arr("results").objects() }.getOrNull()
            ?: return emptyList()

        return results.mapNotNull { item ->
            val id = item.long("trackId") ?: return@mapNotNull null
            val title = item.str("trackName") ?: return@mapNotNull null
            val artist = item.str("artistName").orEmpty()
            val album = item.str("collectionName").orEmpty()
            val duration = (item.long("trackTimeMillis") ?: 0L) / 1000
            Triple(id, Candidate(title, artist, album, duration), item)
        }.filter { Match.accept(query, it.second) }
            .sortedByDescending { Match.score(query, it.second) }
            .take(5)
            .map { (id, candidate, _) ->
                Lyrics(
                    id = "applemusic:$id",
                    title = candidate.title,
                    subtitle = candidate.artist + " • Apple Music",
                    lyrics = null,
                    extras = mapOf("id" to id.toString()),
                )
            }
    }

    override suspend fun load(lyrics: Lyrics, settings: Settings?): Lyrics {
        val token = settings?.getString(KEY_TOKEN)?.trim().orEmpty()
        if (token.isEmpty()) {
            throw LyricsException(
                "Apple Music lyrics need a subscriber media-user-token, which Echo extensions " +
                    "cannot obtain. Set one in the extension settings if you have it; Apple also " +
                    "requires a developer token that this extension does not have.",
            )
        }
        val id = lyrics.extras["id"] ?: throw LyricsException("Apple candidate is missing its track id")
        val storefront = settings?.getString(KEY_STOREFRONT)?.trim().orEmpty().ifEmpty { "us" }
        throttle.await()
        val url = "https://amp-api.music.apple.com/v1/catalog/$storefront/songs/$id" +
            "?include[lyrics]&extend=ttmlLocalizations&l=en-us"
        val body = Http.get(
            url,
            mapOf(
                "media-user-token" to token,
                "Origin" to "https://music.apple.com",
                "Referer" to "https://music.apple.com/",
            ),
        )
        val root = Http.json(body).obj() ?: throw LyricsException("Empty Apple Music response")
        val ttml = root.arr("data").objects().firstOrNull()
            ?.obj("attributes")?.str("ttmlLocalizations")
            ?: root.arr("data").objects().firstOrNull()?.obj("attributes")?.str("ttml")
            ?: throw LyricsException("Apple Music returned no TTML for this track")
        val lines = Ttml.parse(ttml)
        if (lines.isEmpty()) throw LyricsException("Apple Music TTML could not be parsed")
        return lyrics.copy(lyrics = timed(lines, lines.any { it.words.size > 1 }))
    }

    companion object {
        const val KEY_TOKEN = "media_user_token"
        const val KEY_STOREFRONT = "storefront"

        fun settings(): List<Setting> = listOf(
            SettingTextInput(
                title = "Apple media-user-token",
                key = KEY_TOKEN,
                summary = "Subscriber token. Apple also requires a developer token; see README.",
                defaultValue = "",
            ),
            SettingTextInput(
                title = "Storefront",
                key = KEY_STOREFRONT,
                summary = "Two letter storefront, for example us or jp.",
                defaultValue = "us",
            ),
        )
    }
}
