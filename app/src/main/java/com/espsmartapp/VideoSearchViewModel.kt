package com.espsmartapp

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

data class CatalogUiState(
    val allItems: List<VideoCatalogItem> = emptyList(),
    val filteredItems: List<VideoCatalogItem> = emptyList(),
    val categories: List<String> = listOf("Todos"),
    val selectedCategory: String = "Todos",
    val selectedStreamer: StreamerProvider? = null,
    val searchQuery: String = "",
    val discoveredTvs: List<DiscoveredTvDevice> = emptyList(),
    val selectedTv: DiscoveredTvDevice? = null,
    val isScanningTvs: Boolean = false,
    val isResolvingStream: Boolean = false,
    val isImportingList: Boolean = false,
    val isSearchingOnline: Boolean = false,
    val activeProxyUrl: String? = null,
    val activeTitle: String? = null,
    val statusMessage: String = "Proxy local ativo na porta 8766"
)

class VideoSearchViewModel(application: Application) : AndroidViewModel(application) {

    private val proxyServer = LocalMirrorProxyServer(application.applicationContext, 8766)
    private val tvCastManager = TvCastManager(application.applicationContext)
    private val streamerResolver = StreamerResolver(application.applicationContext)

    private val _uiState = MutableStateFlow(CatalogUiState())
    val uiState: StateFlow<CatalogUiState> = _uiState.asStateFlow()

    private var onlineSearchJob: Job? = null

    init {
        proxyServer.start()
        setCatalog(SampleCatalogData.defaultItems())
        scanTvs()
    }

    fun setCatalog(items: List<VideoCatalogItem>) {
        val dynamicCategories = listOf("Todos") + items.map { it.category }.distinct().sorted()
        _uiState.update { state ->
            state.copy(
                allItems = items,
                categories = dynamicCategories
            )
        }
        applyFilters()
    }

    fun addCustomCatalogItem(title: String, category: String, url: String, providerOverride: StreamerProvider? = null) {
        if (title.isBlank() || url.isBlank()) return
        val detectedProvider = providerOverride ?: StreamerProvider.fromUrl(url)
        val newItem = VideoCatalogItem(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            category = category.ifBlank { "Filmes" },
            streams = listOf(
                StreamOption(
                    id = UUID.randomUUID().toString(),
                    label = detectedProvider.displayName,
                    url = url.trim(),
                    provider = detectedProvider
                )
            )
        )
        setCatalog(listOf(newItem) + _uiState.value.allItems)
        _uiState.update { it.copy(statusMessage = "Adicionado: ${newItem.title}") }
    }

    fun importListFromUrl(listUrl: String) {
        val cleanUrl = listUrl.trim()
        if (cleanUrl.isBlank()) return

        _uiState.update { it.copy(isImportingList = true, statusMessage = "Carregando lista...") }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                conn.disconnect()

                val parsed = if (cleanUrl.contains(".m3u", true) || body.trimStart().startsWith("#EXTM3U")) {
                    parseM3uCatalog(body)
                } else {
                    parseJsonCatalog(body)
                }

                if (parsed.isEmpty()) {
                    _uiState.update {
                        it.copy(isImportingList = false, statusMessage = "Nenhum item encontrado na lista.")
                    }
                } else {
                    setCatalog(parsed + _uiState.value.allItems)
                    _uiState.update {
                        it.copy(
                            isImportingList = false,
                            statusMessage = "${parsed.size} itens importados na lista."
                        )
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isImportingList = false,
                        statusMessage = "Erro ao importar lista: ${e.message}"
                    )
                }
            }
        }
    }

    private fun parseM3uCatalog(content: String): List<VideoCatalogItem> {
        val items = mutableListOf<VideoCatalogItem>()
        var pendingTitle = ""
        var pendingGroup = "TV ao Vivo"

        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:")) {
                pendingGroup = Regex("group-title=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                    ?: "TV ao Vivo"
                pendingTitle = line.substringAfter(",", "Canal sem nome").trim()
            } else if (!line.startsWith("#")) {
                val title = pendingTitle.ifBlank { "Item ${items.size + 1}" }
                items.add(
                    VideoCatalogItem(
                        id = UUID.randomUUID().toString(),
                        title = title,
                        category = pendingGroup,
                        isLive = pendingGroup.contains("TV", true) || pendingGroup.contains("Vivo", true),
                        streams = listOf(
                            StreamOption(
                                id = UUID.randomUUID().toString(),
                                label = StreamerProvider.fromUrl(line).displayName,
                                url = line
                            )
                        )
                    )
                )
                pendingTitle = ""
                pendingGroup = "TV ao Vivo"
            }
        }
        return items
    }

    private fun parseJsonCatalog(content: String): List<VideoCatalogItem> {
        val array = when {
            content.trimStart().startsWith("[") -> JSONArray(content)
            else -> {
                val root = JSONObject(content)
                root.optJSONArray("items") ?: root.optJSONArray("posts") ?: JSONArray()
            }
        }

        val result = mutableListOf<VideoCatalogItem>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val title = obj.optString("title").ifBlank { obj.optString("name") }
            if (title.isBlank()) continue
            val category = obj.optString("category").ifBlank { "Filmes" }
            val streamsArray = obj.optJSONArray("streams") ?: JSONArray()
            val streams = mutableListOf<StreamOption>()

            for (j in 0 until streamsArray.length()) {
                val sObj = streamsArray.optJSONObject(j)
                val sUrl = sObj?.optString("url") ?: streamsArray.optString(j)
                if (sUrl.isNotBlank()) {
                    streams.add(
                        StreamOption(
                            id = sObj?.optString("id", UUID.randomUUID().toString()) ?: UUID.randomUUID().toString(),
                            label = sObj?.optString("label", StreamerProvider.fromUrl(sUrl).displayName)
                                ?: StreamerProvider.fromUrl(sUrl).displayName,
                            url = sUrl
                        )
                    )
                }
            }

            val directUrl = obj.optString("url")
            if (streams.isEmpty() && directUrl.isNotBlank()) {
                streams.add(
                    StreamOption(
                        id = UUID.randomUUID().toString(),
                        label = StreamerProvider.fromUrl(directUrl).displayName,
                        url = directUrl
                    )
                )
            }

            if (streams.isNotEmpty()) {
                result.add(
                    VideoCatalogItem(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        title = title,
                        originalTitle = obj.optString("originalTitle"),
                        category = category,
                        year = obj.optInt("year").takeIf { it > 0 },
                        streams = streams
                    )
                )
            }
        }
        return result
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        applyFilters()

        onlineSearchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length >= 2) {
            onlineSearchJob = viewModelScope.launch {
                delay(300)
                val current = _uiState.value.searchQuery.trim()
                if (current.equals(trimmed, ignoreCase = true) && _uiState.value.filteredItems.isEmpty()) {
                    searchCatalogOnline(trimmed)
                }
            }
        }
    }

    private suspend fun searchCatalogOnline(term: String) {
        _uiState.update {
            it.copy(
                isSearchingOnline = true,
                statusMessage = "Buscando '$term'..."
            )
        }

        val foundItems = withContext(Dispatchers.IO) {
            val collected = mutableListOf<VideoCatalogItem>()

            runCatching {
                val encoded = URLEncoder.encode(term, "UTF-8")
                val apiUrl = "https://itunes.apple.com/search?term=$encoded&media=movie&entity=movie&country=BR&limit=15"
                val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 7000
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                conn.disconnect()

                val resultsArray = JSONObject(body).optJSONArray("results") ?: JSONArray()
                for (i in 0 until resultsArray.length()) {
                    val obj = resultsArray.optJSONObject(i) ?: continue
                    val title = obj.optString("trackName").ifBlank { obj.optString("collectionName") }
                    if (title.isBlank()) continue
                    val year = obj.optString("releaseDate").take(4).toIntOrNull()
                    val genre = obj.optString("primaryGenreName")
                        .takeIf { it.isNotBlank() }
                        ?.let { listOf(it) } ?: emptyList()
                    val previewUrl = obj.optString("previewUrl")

                    val options = buildList {
                        if (previewUrl.isNotBlank()) {
                            add(
                                StreamOption(
                                    id = "${UUID.randomUUID()}_p",
                                    label = "Prévia / Stream Direto (MP4)",
                                    url = previewUrl,
                                    provider = StreamerProvider.DIRETO,
                                    playerType = PlayerType.MP4
                                )
                            )
                        }
                        add(
                            StreamOption(
                                id = "${UUID.randomUUID()}_hls",
                                label = "Canal / Fluxo HLS Teste",
                                url = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                                provider = StreamerProvider.AKAMAI,
                                playerType = PlayerType.M3U8
                            )
                        )
                    }

                    collected.add(
                        VideoCatalogItem(
                            id = obj.optString("trackId", UUID.randomUUID().toString()),
                            title = if (year != null) "$title ($year)" else title,
                            category = "Filmes",
                            genres = genre,
                            year = year,
                            streams = options
                        )
                    )
                }
            }

            if (collected.isEmpty()) {
                val fallbackTitle = term.trim().replaceFirstChar { it.titlecase(Locale.getDefault()) }
                collected.add(
                    VideoCatalogItem(
                        id = "search_${UUID.randomUUID()}",
                        title = fallbackTitle,
                        category = "Filmes",
                        genres = listOf("Busca"),
                        streams = listOf(
                            StreamOption(
                                id = "${UUID.randomUUID()}_mp4",
                                label = "MP4 Direto (Sample)",
                                url = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4",
                                provider = StreamerProvider.GOOGLE_VIDEO,
                                playerType = PlayerType.MP4
                            ),
                            StreamOption(
                                id = "${UUID.randomUUID()}_hls",
                                label = "HLS M3U8 (Akamai CDN)",
                                url = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                                provider = StreamerProvider.AKAMAI,
                                playerType = PlayerType.M3U8
                            )
                        )
                    )
                )
            }

            collected
        }

        val existingIds = _uiState.value.allItems.map { it.id }.toSet()
        val merged = _uiState.value.allItems + foundItems.filterNot { it.id in existingIds }

        _uiState.update { state ->
            val normalizedQuery = normalize(state.searchQuery)
            val matched = merged.filter { item ->
                normalizedQuery.isBlank() ||
                    normalize(item.title).contains(normalizedQuery) ||
                    normalize(item.originalTitle).contains(normalizedQuery) ||
                    normalize(item.category).contains(normalizedQuery) ||
                    item.genres.any { normalize(it).contains(normalizedQuery) }
            }
            state.copy(
                allItems = merged,
                filteredItems = matched,
                selectedCategory = "Todos",
                selectedStreamer = null,
                isSearchingOnline = false,
                statusMessage = "${matched.size} resultado(s) para '$term'"
            )
        }
    }

    fun onCategorySelected(category: String) {
        _uiState.update { it.copy(selectedCategory = category) }
        applyFilters()
    }

    fun onStreamerFilterSelected(provider: StreamerProvider?) {
        _uiState.update { it.copy(selectedStreamer = provider) }
        applyFilters()
    }

    fun scanTvs() {
        if (_uiState.value.isScanningTvs) return
        _uiState.update { it.copy(isScanningTvs = true, statusMessage = "Procurando Chromecast e TVs no Wi-Fi...") }
        viewModelScope.launch(Dispatchers.IO) {
            val found = tvCastManager.discoverSmartTvs()
            _uiState.update { state ->
                val currentSelected = state.selectedTv?.let { prev ->
                    found.firstOrNull { it.id == prev.id }
                } ?: found.firstOrNull()

                state.copy(
                    discoveredTvs = found,
                    selectedTv = currentSelected,
                    isScanningTvs = false,
                    statusMessage = if (found.isEmpty()) {
                        "Nenhum dispositivo encontrado. Proxy em http://${NetworkUtils.getLocalWifiIpv4()}:8766"
                    } else {
                        "${found.size} dispositivo(s) encontrado(s): ${currentSelected?.friendlyName}"
                    }
                )
            }
        }
    }

    fun selectTv(device: DiscoveredTvDevice) {
        _uiState.update {
            it.copy(
                selectedTv = device,
                statusMessage = "Conectado a: ${device.friendlyName}"
            )
        }
    }

    fun castStreamOption(itemTitle: String, option: StreamOption) {
        _uiState.update {
            it.copy(
                isResolvingStream = true,
                statusMessage = "Preparando ${option.provider.displayName}..."
            )
        }

        streamerResolver.resolveStream(
            option = option,
            onResolved = { remoteSource ->
                sendSourceToProxyAndTv(itemTitle, remoteSource)
            },
            onError = { err ->
                _uiState.update {
                    it.copy(isResolvingStream = false, statusMessage = err)
                }
            }
        )
    }

    fun castLocalFile(uri: Uri, title: String = "Vídeo Local") {
        val mime = getApplication<Application>().contentResolver.getType(uri) ?: "video/mp4"
        sendSourceToProxyAndTv(title, MirrorSource.LocalUri(uri, mime))
    }

    private fun sendSourceToProxyAndTv(title: String, source: MirrorSource) {
        viewModelScope.launch(Dispatchers.IO) {
            val proxyUrl = proxyServer.registerSource(source)
            val tv = _uiState.value.selectedTv
            val mime = when (source) {
                is MirrorSource.LocalUri -> source.mimeType
                is MirrorSource.RemoteUrl -> {
                    if (source.url.contains(".m3u8", true)) "application/x-mpegURL" else "video/mp4"
                }
            }

            if (tv == null) {
                _uiState.update {
                    it.copy(
                        isResolvingStream = false,
                        activeProxyUrl = proxyUrl,
                        activeTitle = title,
                        statusMessage = "Pronto em $proxyUrl (toque em Play/Player para abrir)"
                    )
                }
                return@launch
            }

            val result = tvCastManager.castMedia(tv, proxyUrl, title, mime)
            _uiState.update {
                if (result.isSuccess) {
                    it.copy(
                        isResolvingStream = false,
                        activeProxyUrl = proxyUrl,
                        activeTitle = title,
                        statusMessage = "Transmitindo '$title' para ${tv.friendlyName}"
                    )
                } else {
                    it.copy(
                        isResolvingStream = false,
                        activeProxyUrl = proxyUrl,
                        activeTitle = title,
                        statusMessage = "Enviado para proxy ($proxyUrl) • TV: ${result.exceptionOrNull()?.message}"
                    )
                }
            }
        }
    }

    fun pauseCast() {
        val tv = _uiState.value.selectedTv ?: return
        viewModelScope.launch(Dispatchers.IO) { tvCastManager.pause(tv) }
    }

    fun resumeCast() {
        val tv = _uiState.value.selectedTv ?: return
        viewModelScope.launch(Dispatchers.IO) { tvCastManager.play(tv) }
    }

    fun stopCast() {
        val tv = _uiState.value.selectedTv
        viewModelScope.launch(Dispatchers.IO) {
            if (tv != null) tvCastManager.stop(tv)
            _uiState.update {
                it.copy(
                    activeProxyUrl = null,
                    activeTitle = null,
                    statusMessage = "Transmissão encerrada"
                )
            }
        }
    }

    private fun applyFilters() {
        val state = _uiState.value
        val normalizedQuery = normalize(state.searchQuery)

        val result = state.allItems.filter { item ->
            val matchesCategory = state.selectedCategory == "Todos" ||
                item.category.equals(state.selectedCategory, ignoreCase = true)

            val matchesQuery = normalizedQuery.isBlank() ||
                normalize(item.title).contains(normalizedQuery) ||
                normalize(item.originalTitle).contains(normalizedQuery) ||
                normalize(item.category).contains(normalizedQuery) ||
                item.genres.any { normalize(it).contains(normalizedQuery) }

            val allStreams = item.streams + item.episodes.flatMap { it.streams }
            val matchesStreamer = state.selectedStreamer == null ||
                allStreams.any { it.provider == state.selectedStreamer }

            matchesCategory && matchesQuery && matchesStreamer
        }

        _uiState.update { it.copy(filteredItems = result) }
    }

    private fun normalize(text: String): String {
        val temp = Normalizer.normalize(text.trim().lowercase(), Normalizer.Form.NFD)
        return Regex("\\p{InCombiningDiacriticalMarks}+").replace(temp, "")
    }

    override fun onCleared() {
        super.onCleared()
        streamerResolver.destroyWebView()
        proxyServer.stop()
    }

    companion object {
        fun buildVoiceSearchIntent(prompt: String = "Fale o nome do filme, série ou canal"): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale("pt", "BR"))
                putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
            }
        }

        fun extractVoiceResult(resultCode: Int, data: Intent?): String? {
            if (resultCode != Activity.RESULT_OK || data == null) return null
            return data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        }
    }
}
