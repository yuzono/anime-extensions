package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import android.util.Base64
import eu.kanade.tachiyomi.animeextension.all.animex.Animex
import eu.kanade.tachiyomi.animeextension.all.animex.AnimexProxy
import eu.kanade.tachiyomi.animeextension.all.animex.GetAnimeResponse
import eu.kanade.tachiyomi.animeextension.all.animex.GraphQLRequest
import eu.kanade.tachiyomi.animeextension.all.animex.GraphQLVariables
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.util.asJsoup
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object KotoHostResolver : HostResolver {
    override val id = "koto"
    override val displayName = "Koto"

    private const val MEGAPLAY_ORIGIN = "https://megaplay.buzz"
    private const val SOURCE_ENC_KEY = "i?LMTAx0Q6,:}50U"
    private const val SOURCE_ENC_IV = "W0;27ToaUpl_P%'c"

    private val malIdCache = ConcurrentHashMap<Int, Int>()

    @Serializable
    private data class MegaPlaySourcesResponse(
        val enc: String? = null,
        val sources: List<MegaPlaySourceItem>? = null,
        val tracks: List<MegaPlayTrackItem>? = null,
    )

    @Serializable
    private data class MegaPlaySourceItem(
        val file: String? = null,
        val url: String? = null,
    )

    @Serializable
    private data class MegaPlayTrackItem(
        val file: String? = null,
        val label: String? = null,
        val kind: String? = null,
    )

    @Serializable
    private data class DecryptedSourcePayload(
        val file: String? = null,
    )

    override suspend fun getVideos(
        slug: String,
        epNum: String,
        type: String,
        subStyle: String,
        client: OkHttpClient,
        baseHeaders: Headers,
        proxy: AnimexProxy,
        json: Json,
        watchPath: String,
    ): List<Video> {
        val lang = if (type.equals("dub", ignoreCase = true)) "dub" else "sub"
        val anilistId = extractAnilistId(slug, watchPath)
        val malId = anilistId?.let { resolveMalId(it, client, baseHeaders, json) }

        val candidateIds = buildList {
            if (malId != null && malId > 0) add(malId.toString())
            if (anilistId != null && anilistId > 0 && anilistId != malId) add(anilistId.toString())
            if (isEmpty()) add(slug)
        }

        val embedHeaders = baseHeaders.newBuilder()
            .set("Referer", "https://animex.one/")
            .build()

        var dataId: String? = null
        var resolvedEmbedUrl: String? = null

        for (candidateId in candidateIds) {
            val embedUrl = "$MEGAPLAY_ORIGIN/stream/ani/$candidateId/$epNum/$lang"
            val doc = try {
                client.newCall(GET(embedUrl, embedHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.asJsoup()
                }
            } catch (_: Exception) {
                null
            } ?: continue

            val playerId = doc.selectFirst("#megaplay-player[data-id]")?.attr("data-id")?.trim()
            if (!playerId.isNullOrBlank()) {
                dataId = playerId
                resolvedEmbedUrl = embedUrl
                break
            }
        }

        val streamId = dataId ?: return emptyList()
        val refererUrl = resolvedEmbedUrl ?: "$MEGAPLAY_ORIGIN/"

        val apiHeaders = baseHeaders.newBuilder()
            .set("Referer", refererUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Accept", "application/json, */*")
            .build()

        val sourcesData = try {
            client.newCall(GET("$MEGAPLAY_ORIGIN/stream/getSources?id=$streamId", apiHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                json.decodeFromString<MegaPlaySourcesResponse>(resp.body.string())
            }
        } catch (_: Exception) {
            return emptyList()
        }

        val m3u8Url = sourcesData.enc?.takeIf { it.isNotBlank() }?.let { decryptEnc(it, json) }
            ?: sourcesData.sources?.firstOrNull()?.let { it.file ?: it.url }
            ?: return emptyList()

        val subtitleTracks = sourcesData.tracks
            ?.filter { it.kind.equals("captions", ignoreCase = true) || it.kind.isNullOrBlank() }
            ?.mapNotNull { track ->
                val file = track.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Track(file, track.label ?: "English")
            } ?: emptyList()

        val thumbnailInternalData = sourcesData.tracks
            ?.firstOrNull { it.kind.equals("thumbnails", ignoreCase = true) }
            ?.file
            ?.takeIf { it.isNotBlank() }
            ?.let { "${Animex.THUMBNAILS_PREFIX}$it" }
            .orEmpty()

        val streamHeaders = baseHeaders.newBuilder()
            .set("Referer", "$MEGAPLAY_ORIGIN/")
            .set("Origin", MEGAPLAY_ORIGIN)
            .build()

        return try {
            val playlistUtils = PlaylistUtils(client, baseHeaders)
            playlistUtils.extractFromHls(
                playlistUrl = m3u8Url,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                subtitleList = subtitleTracks,
                videoNameGen = { q -> "KOTO: $q (${lang.uppercase()})" },
            ).map { video ->
                Video(
                    videoUrl = proxy.getProxyUrl(video.videoUrl, streamHeaders),
                    videoTitle = video.videoTitle,
                    subtitleTracks = video.subtitleTracks,
                    audioTracks = video.audioTracks,
                    headers = streamHeaders,
                    internalData = thumbnailInternalData,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractAnilistId(slug: String, watchPath: String): Int? {
        if (watchPath.contains("-episode-")) {
            watchPath.substringBefore("-episode-").substringAfterLast("-").toIntOrNull()?.let { return it }
        }
        return slug.substringAfterLast("-").toIntOrNull()
    }

    private fun resolveMalId(
        anilistId: Int,
        client: OkHttpClient,
        baseHeaders: Headers,
        json: Json,
    ): Int? {
        malIdCache[anilistId]?.let { return it }
        val queryBody = GraphQLRequest(
            query = """
                query GetAnime(${'$'}anilistId: Int) {
                  anime(anilistId: ${'$'}anilistId) {
                    malId
                  }
                }
            """.trimIndent(),
            variables = GraphQLVariables(anilistId = anilistId),
        )
        val body = json.encodeToString(queryBody).toRequestBody("application/json; charset=utf-8".toMediaType())
        return try {
            client.newCall(POST("https://graphql.animex.one/graphql", baseHeaders, body)).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val malId = json.decodeFromString<GetAnimeResponse>(resp.body.string()).data?.anime?.malId
                if (malId != null && malId > 0) malIdCache[anilistId] = malId
                malId
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptEnc(enc: String, json: Json): String? = try {
        val keyBytes = ByteArray(32).also { out ->
            val src = SOURCE_ENC_KEY.toByteArray(Charsets.UTF_8)
            System.arraycopy(src, 0, out, 0, minOf(src.size, 32))
        }
        val ivBytes = ByteArray(16).also { out ->
            val src = SOURCE_ENC_IV.toByteArray(Charsets.UTF_8)
            System.arraycopy(src, 0, out, 0, minOf(src.size, 16))
        }
        val cipherBytes = Base64.decode(enc, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val plain = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        json.decodeFromString<DecryptedSourcePayload>(plain).file?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }
}
