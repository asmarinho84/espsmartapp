package com.espsmartapp

import android.net.Uri

sealed class MirrorSource {
    data class RemoteUrl(
        val url: String,
        val headers: Map<String, String> = emptyMap()
    ) : MirrorSource()

    data class LocalUri(
        val uri: Uri,
        val mimeType: String = "video/mp4"
    ) : MirrorSource()
}

enum class PlayerType {
    MP4, M3U8, EMBED, DASH
}

data class StreamOption(
    val id: String,
    val label: String,
    val url: String,
    val provider: StreamerProvider = StreamerProvider.fromUrl(url),
    val playerType: PlayerType = if (url.contains(".m3u8", true)) PlayerType.M3U8 else PlayerType.MP4,
    val headers: Map<String, String> = emptyMap(),
    val subtitleUrl: String? = null
)

data class EpisodeItem(
    val id: String,
    val season: Int,
    val number: Int,
    val title: String,
    val streams: List<StreamOption>
)

data class VideoCatalogItem(
    val id: String,
    val title: String,
    val originalTitle: String = "",
    val category: String,
    val genres: List<String> = emptyList(),
    val year: Int? = null,
    val posterUrl: String = "",
    val isLive: Boolean = false,
    val streams: List<StreamOption> = emptyList(),
    val episodes: List<EpisodeItem> = emptyList()
)

object SampleCatalogData {
    fun defaultItems(): List<VideoCatalogItem> = listOf(
        VideoCatalogItem(
            id = "live_1",
            title = "Transmissão Teste HLS (Akamai CDN)",
            category = "TV ao Vivo",
            genres = listOf("Demonstração", "HD"),
            isLive = true,
            streams = listOf(
                StreamOption(
                    id = "s1",
                    label = "Akamai HLS 1080p",
                    url = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                    provider = StreamerProvider.AKAMAI,
                    playerType = PlayerType.M3U8
                ),
                StreamOption(
                    id = "s2",
                    label = "Direto M3U8 Backup",
                    url = "https://cph-p2p-msl.akamaized.net/hls/live/2000341/test/master.m3u8",
                    provider = StreamerProvider.AKAMAI,
                    playerType = PlayerType.M3U8
                )
            )
        ),
        VideoCatalogItem(
            id = "mov_1",
            title = "Big Buck Bunny (MP4 Direto)",
            originalTitle = "Big Buck Bunny",
            category = "Filmes",
            genres = listOf("Animação", "Comédia"),
            year = 2008,
            streams = listOf(
                StreamOption(
                    id = "m1",
                    label = "GoogleVideo / Direto MP4",
                    url = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4",
                    provider = StreamerProvider.GOOGLE_VIDEO,
                    playerType = PlayerType.MP4
                )
            )
        ),
        VideoCatalogItem(
            id = "mov_2",
            title = "Tears of Steel (Ficção Científica)",
            originalTitle = "Tears of Steel",
            category = "Filmes",
            genres = listOf("Ficção Científica", "Ação"),
            year = 2012,
            streams = listOf(
                StreamOption(
                    id = "m2",
                    label = "Fonte Direta MP4",
                    url = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/TearsOfSteel.mp4",
                    provider = StreamerProvider.DIRETO,
                    playerType = PlayerType.MP4
                )
            )
        ),
        VideoCatalogItem(
            id = "ser_1",
            title = "Sintel - Série Demonstração",
            originalTitle = "Sintel",
            category = "Séries",
            genres = listOf("Fantasia", "Aventura"),
            year = 2010,
            episodes = listOf(
                EpisodeItem(
                    id = "ep_1",
                    season = 1,
                    number = 1,
                    title = "Episódio 1 - A Jornada",
                    streams = listOf(
                        StreamOption(
                            id = "ep1_s1",
                            label = "Link Direto MP4",
                            url = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/Sintel.mp4",
                            provider = StreamerProvider.DIRETO,
                            playerType = PlayerType.MP4
                        )
                    )
                )
            )
        )
    )
}
