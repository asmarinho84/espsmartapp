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

    private val smartPlayApiBase = "https://smpro.sbs/api/"
    private val smartPlayConfigHosts = listOf(
        "https://config.smartplayoficial.link/",
        "https://imagur.top/",
        "https://photogen.icu/",
        "https://randomshot.cfd/",
        "https://freehousepicture.top/",
        "https://freeimagehouse.sbs/",
        "https://imgtunnel.icu/",
        "https://picworker.sbs/",
        "https://rivoxellg.click/",
        "https://drovelylb.top/",
        "https://snapcache.help/"
    )

    init {
        proxyServer.start()
        setCatalog(SampleCatalogData.defaultItems())
        scanTvs()
        fetchSmartPlayInitialCatalog()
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
                val body = httpGetText(cleanUrl)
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

    private fun fetchSmartPlayInitialCatalog() {
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = querySmartPlayEndpoints("")
            if (loaded.isNotEmpty()) {
                val existingIds = _uiState.value.allItems.map { it.id }.toSet()
                val merged = loaded.filterNot { it.id in existingIds } + _uiState.value.allItems
                setCatalog(merged)
                _uiState.update {
                    it.copy(statusMessage = "${loaded.size} itens carregados da fonte SmartPlay")
                }
            }
        }
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android)")
        }
        return try {
            conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun querySmartPlayEndpoints(query: String): List<VideoCatalogItem> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val candidateUrls = buildList {
            if (query.isBlank()) {
                add("${smartPlayApiBase}posts")
                add("${smartPlayApiBase}movies")
                add("${smartPlayApiBase}series")
                add("${smartPlayApiBase}channels")
                add("${smartPlayApiBase}list")
            } else {
                add("${smartPlayApiBase}search?q=$encoded")
                add("${smartPlayApiBase}posts?search=$encoded")
                add("${smartPlayApiBase}movies?search=$encoded")
                add("${smartPlayApiBase}series?search=$encoded")
            }
            for (host in smartPlayConfigHosts) {
                val base = host.trimEnd('/')
                if (query.isBlank()) {
                    add("$base/api/posts")
                    add("$base/api/list")
                } else {
                    add("$base/api/search?q=$encoded")
                }
            }
        }

        val collected = mutableListOf<VideoCatalogItem>()
        for (endpoint in candidateUrls) {
            runCatching {
                val body = httpGetText(endpoint)
                if (body.isNotBlank()) {
                    val parsed = parseJsonCatalog(body)
                    if (parsed.isNotEmpty()) {
                        collected.addAll(parsed)
                    }
                }
            }
            if (collected.size >= 25) break
        }
        return collected.distinctBy { "${it.title.lowercase()}_${it.category.lowercase()}" }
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
        val trimmed = content.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return emptyList()

        val array = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> {
                val root = JSONObject(trimmed)
                root.optJSONArray("items")
                    ?: root.optJSONArray("posts")
                    ?: root.optJSONArray("data")
                    ?: root.optJSONArray("results")
                    ?: root.optJSONArray("movies")
                    ?: root.optJSONArray("series")
                    ?: root.optJSONArray("channels")
                    ?: JSONArray()
            }
        }

        val result = mutableListOf<VideoCatalogItem>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val title = obj.optString("title")
                .ifBlank { obj.optString("name") }
                .ifBlank { obj.optString("trackName") }
            if (title.isBlank()) continue

            val category = obj.optString("category")
                .ifBlank { obj.optString("type") }
                .ifBlank { obj.optString("primaryGenreName") }
                .ifBlank { "Filmes" }

            val streams = mutableListOf<StreamOption>()
            val streamsArray = obj.optJSONArray("streams") ?: obj.optJSONArray("sources") ?: JSONArray()
            for (j in 0 until streamsArray.length()) {
                val sObj = streamsArray.optJSONObject(j)
                val sUrl = sObj?.optString("url")
                    ?.ifBlank { sObj.optString("link") }
                    ?: streamsArray.optString(j)
                if (sUrl.isNotBlank() && sUrl.startsWith("http")) {
                    val provider = StreamerProvider.fromUrl(sUrl)
                    streams.add(
                        StreamOption(
                            id = sObj?.optString("id", UUID.randomUUID().toString()) ?: UUID.randomUUID().toString(),
                            label = sObj?.optString("label")?.takeIf { it.isNotBlank() } ?: provider.displayName,
                            url = sUrl,
                            provider = provider
                        )
                    )
                }
            }

            for (key in listOf("url", "stream_url", "streamUrl", "video_url", "videoUrl", "m3u8", "mp4", "link")) {
                val candidate = obj.optString(key)
                if (candidate.isNotBlank() && candidate.startsWith("http") && streams.none { it.url == candidate }) {
                    val provider = StreamerProvider.fromUrl(candidate)
                    streams.add(
                        StreamOption(
                            id = UUID.randomUUID().toString(),
                            label = provider.displayName,
                            url = candidate,
                            provider = provider
                        )
                    )
                }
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
                delay(350)
                val current = _uiState.value.searchQuery.trim()
                if (current.equals(trimmed, ignoreCase = true) && _uiState.value.filteredItems.isEmpty()) {
                    searchSmartPlayOnline(trimmed)
                }
            }
        }
    }

    private suspend fun searchSmartPlayOnline(term: String) {
        _uiState.update {
            it.copy(
                isSearchingOnline = true,
                statusMessage = "Consultando fonte SmartPlay para '$term'..."
            )
        }

        val foundItems = withContext(Dispatchers.IO) {
            querySmartPlayEndpoints(term)
        }

        if (foundItems.isNotEmpty()) {
            val existingIds = _uiState.value.allItems.map { it.id }.toSet()
            val merged = _uiState.value.allItems + foundItems.filterNot { it.id in existingIds }
            setCatalog(merged)
            _uiState.update {
                it.copy(
                    isSearchingOnline = false,
                    statusMessage = "${foundItems.size} item(ns) retornado(s) pela fonte SmartPlay"
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    isSearchingOnline = false,
                    statusMessage = "Nenhum item retornado pela API SmartPlay para '$term'"
                )
            }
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
