package com.espsmartapp

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

    fun addCustomCatalogItem(title: String, category: String, url: String) {
        if (title.isBlank() || url.isBlank()) return
        val newItem = VideoCatalogItem(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            category = category.ifBlank { "Personalizado" },
            streams = listOf(
                StreamOption(
                    id = UUID.randomUUID().toString(),
                    label = StreamerProvider.fromUrl(url).displayName,
                    url = url.trim()
                )
            )
        )
        setCatalog(listOf(newItem) + _uiState.value.allItems)
        _uiState.update { it.copy(statusMessage = "Item adicionado: ${newItem.title}") }
    }

    fun onSearchQueryChanged(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        applyFilters()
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
        _uiState.update { it.copy(isScanningTvs = true, statusMessage = "Procurando Smart TVs no Wi-Fi...") }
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
                        "Nenhuma Smart TV DLNA encontrada. Proxy pronto em http://${NetworkUtils.getLocalWifiIpv4()}:8766"
                    } else {
                        "${found.size} TV(s) encontrada(s). Conectado a: ${currentSelected?.friendlyName}"
                    }
                )
            }
        }
    }

    fun selectTv(device: DiscoveredTvDevice) {
        _uiState.update {
            it.copy(
                selectedTv = device,
                statusMessage = "TV selecionada: ${device.friendlyName}"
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
                        statusMessage = "Sem TV selecionada. Link do proxy gerado: $proxyUrl"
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
                        statusMessage = "Espelhando '$title' em ${tv.friendlyName}"
                    )
                } else {
                    it.copy(
                        isResolvingStream = false,
                        activeProxyUrl = proxyUrl,
                        activeTitle = title,
                        statusMessage = "Falha ao enviar para TV: ${result.exceptionOrNull()?.message}"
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
