package com.espsmartapp

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    EspSmartScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EspSmartScreen(vm: VideoSearchViewModel = viewModel()) {
    val state by vm.uiState.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var showTvDialog by remember { mutableStateOf(false) }
    var showAddLinkDialog by remember { mutableStateOf(false) }
    var showImportListDialog by remember { mutableStateOf(false) }
    var selectedItemForStreams by remember { mutableStateOf<VideoCatalogItem?>(null) }

    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = VideoSearchViewModel.extractVoiceResult(result.resultCode, result.data)
        if (!spoken.isNullOrBlank()) {
            vm.onSearchQueryChanged(spoken)
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            vm.castLocalFile(uri, "Vídeo do Telemóvel")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("EspSmartApp", fontWeight = FontWeight.Bold)
                        Text(
                            text = state.selectedTv?.friendlyName ?: "Nenhuma TV conectada",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { filePickerLauncher.launch("video/*") }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "Vídeo Local")
                    }
                    IconButton(onClick = { showImportListDialog = true }) {
                        Icon(Icons.Default.PlaylistAdd, contentDescription = "Importar Lista")
                    }
                    IconButton(onClick = { showAddLinkDialog = true }) {
                        Icon(Icons.Default.AddLink, contentDescription = "Adicionar Link")
                    }
                    IconButton(onClick = {
                        vm.scanTvs()
                        showTvDialog = true
                    }) {
                        BadgedBox(
                            badge = {
                                if (state.discoveredTvs.isNotEmpty()) {
                                    Badge { Text("${state.discoveredTvs.size}") }
                                }
                            }
                        ) {
                            Icon(Icons.Default.Tv, contentDescription = "Selecionar TV")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp)
        ) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = vm::onSearchQueryChanged,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("Buscar filme, série, canal ou gênero...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    Row {
                        if (state.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { vm.onSearchQueryChanged("") }) {
                                Icon(Icons.Default.Clear, contentDescription = "Limpar")
                            }
                        }
                        IconButton(onClick = {
                            runCatching {
                                voiceLauncher.launch(VideoSearchViewModel.buildVoiceSearchIntent())
                            }
                        }) {
                            Icon(Icons.Default.Mic, contentDescription = "Busca por Voz")
                        }
                    }
                }
            )

            Spacer(Modifier.height(8.dp))

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.categories) { category ->
                    FilterChip(
                        selected = state.selectedCategory == category,
                        onClick = { vm.onCategorySelected(category) },
                        label = { Text(category) }
                    )
                }
            }

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = state.selectedStreamer == null,
                        onClick = { vm.onStreamerFilterSelected(null) },
                        label = { Text("Todos Streamers") }
                    )
                }
                items(StreamerProvider.entries) { provider ->
                    FilterChip(
                        selected = state.selectedStreamer == provider,
                        onClick = {
                            vm.onStreamerFilterSelected(
                                if (state.selectedStreamer == provider) null else provider
                            )
                        },
                        label = { Text(provider.displayName) }
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (state.activeProxyUrl != null) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(onClick = vm::resumeCast) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                            }
                            FilledTonalButton(onClick = vm::pauseCast) {
                                Icon(Icons.Default.Pause, contentDescription = null)
                            }
                            FilledTonalButton(onClick = vm::stopCast) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                            }
                            OutlinedButton(onClick = {
                                state.activeProxyUrl?.let { url ->
                                    clipboard.setText(AnnotatedString(url))
                                    runCatching {
                                        val intent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(Uri.parse(url), "video/*")
                                        }
                                        context.startActivity(intent)
                                    }
                                }
                            }) {
                                Text("Abrir / Copiar")
                            }
                        }
                    }
                }
            }

            if (state.isResolvingStream || state.isImportingList) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }

            Spacer(Modifier.height(8.dp))

            if (state.filteredItems.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Nenhum resultado encontrado para o filtro atual.")
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    items(state.filteredItems, key = { it.id }) { item ->
                        Card(
                            onClick = { selectedItemForStreams = item },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    AssistChip(
                                        onClick = { selectedItemForStreams = item },
                                        label = { Text(item.category) }
                                    )
                                }

                                val providers = (item.streams + item.episodes.flatMap { it.streams })
                                    .map { it.provider.displayName }
                                    .distinct()
                                    .joinToString(" • ")

                                if (providers.isNotEmpty()) {
                                    Text(
                                        text = "Fontes: $providers",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    selectedItemForStreams?.let { item ->
        AlertDialog(
            onDismissRequest = { selectedItemForStreams = null },
            title = { Text(item.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item.streams.forEach { option ->
                        Button(
                            onClick = {
                                selectedItemForStreams = null
                                vm.castStreamOption(item.title, option)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("${option.label} (${option.provider.displayName})")
                        }
                    }
                    item.episodes.forEach { ep ->
                        Text(
                            text = "T${ep.season}:E${ep.number} - ${ep.title}",
                            fontWeight = FontWeight.Bold
                        )
                        ep.streams.forEach { option ->
                            OutlinedButton(
                                onClick = {
                                    selectedItemForStreams = null
                                    vm.castStreamOption("${item.title} - ${ep.title}", option)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${option.label} (${option.provider.displayName})")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedItemForStreams = null }) {
                    Text("Fechar")
                }
            }
        )
    }

    if (showTvDialog) {
        AlertDialog(
            onDismissRequest = { showTvDialog = false },
            title = { Text("Smart TVs na Rede Wi-Fi") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.isScanningTvs) {
                        CircularProgressIndicator()
                        Text("Buscando dispositivos DLNA / Smart TV...")
                    } else if (state.discoveredTvs.isEmpty()) {
                        Text("Nenhuma TV encontrada. Verifique se o telemóvel e a TV estão no mesmo Wi-Fi.")
                    } else {
                        state.discoveredTvs.forEach { tv ->
                            OutlinedButton(
                                onClick = {
                                    vm.selectTv(tv)
                                    showTvDialog = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${tv.friendlyName} (${tv.ipAddress})")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.scanTvs() }) {
                    Text("Atualizar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTvDialog = false }) {
                    Text("Fechar")
                }
            }
        )
    }

    if (showImportListDialog) {
        var listUrl by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showImportListDialog = false },
            title = { Text("Importar Lista M3U ou JSON") },
            text = {
                OutlinedTextField(
                    value = listUrl,
                    onValueChange = { listUrl = it },
                    label = { Text("URL da lista (.m3u / .json)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    vm.importListFromUrl(listUrl)
                    showImportListDialog = false
                }) {
                    Text("Importar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportListDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    if (showAddLinkDialog) {
        var customTitle by remember { mutableStateOf("") }
        var customCategory by remember { mutableStateOf("Filmes") }
        var customUrl by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showAddLinkDialog = false },
            title = { Text("Adicionar Vídeo ou Streamer") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = customTitle,
                        onValueChange = { customTitle = it },
                        label = { Text("Título") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = customCategory,
                        onValueChange = { customCategory = it },
                        label = { Text("Categoria (Filmes, Séries, TV ao Vivo)") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = customUrl,
                        onValueChange = { customUrl = it },
                        label = { Text("URL (.m3u8, .mp4 ou Embed)") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    vm.addCustomCatalogItem(customTitle, customCategory, customUrl)
                    showAddLinkDialog = false
                }) {
                    Text("Salvar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddLinkDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }
}
