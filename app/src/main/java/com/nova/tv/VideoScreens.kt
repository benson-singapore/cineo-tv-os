package com.nova.tv

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.graphics.BitmapFactory
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem as PlayerMediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import java.net.URL

private val ScreenInk = Color(0xFF090D13)
private val ScreenMuted = Color(0xFFB6C0CD)
private val AccentGold = Color(0xFFE9B44C)

internal val LocalTmdbMetadataRepository = staticCompositionLocalOf<TmdbMetadataRepository?> { null }

@Composable
private fun cachedTmdbMetadata(video: RemoteVideo): TmdbTvMetadata? {
    val repository = LocalTmdbMetadataRepository.current ?: return null
    val revision by repository.cacheRevision.collectAsState()
    val configuration by repository.configurationRevision.collectAsState()
    var metadata by remember(repository, video, configuration) { mutableStateOf<TmdbTvMetadata?>(null) }
    LaunchedEffect(repository, video, revision, configuration) {
        metadata = repository.cachedDetails(video)
    }
    return metadata
}

private fun TmdbTvMetadata?.displayVideo(video: RemoteVideo): RemoteVideo = video.copy(
    year = this?.year?.takeIf(String::isNotBlank) ?: video.year,
    description = this?.overview?.takeIf(String::isNotBlank) ?: video.description,
    posterUrl = this?.posterUrl?.takeIf(String::isNotBlank) ?: video.posterUrl,
    rating = this?.rating?.takeIf { it.isFinite() && it > 0.0 }
        ?.let { String.format(java.util.Locale.ROOT, "%.1f", it) } ?: video.rating
)

@OptIn(ExperimentalFoundationApi::class)
private val MinimalFocusBringIntoViewSpec = object : BringIntoViewSpec {}

@Composable
fun VideoSearchScreen(
    repository: MacCmsRepository,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester,
    onSelect: (RemoteVideo, FocusRequester) -> Unit,
    onOpenSources: () -> Unit,
    shortDramaFirst: Boolean = false
) {
    val defaultSource = remember(repository) { repository.defaultSource() }
    val huangguoRevision by HuangguoCloud.revision.collectAsState()
    val shortDrama = remember(repository, huangguoRevision) { repository.shortDramaSource() }
    var searchShortDrama by remember { mutableStateOf(shortDramaFirst || defaultSource == null) }
    val source = if (searchShortDrama && shortDrama != null) shortDrama else defaultSource
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var searchedValue by remember { mutableStateOf("") }
    var loadingMore by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var inputFocused by remember { mutableStateOf(false) }
    PhoneSearchInputSession(inputFocused, query) { query = it }
    var result by remember { mutableStateOf<SearchResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    fun search() {
        val value = query.trim()
        if (value.isEmpty()) { error = "输入片名或关键词开始搜索"; return }
        if (source == null) { error = "请先添加并启用一个视频源"; return }
        if (loading || loadingMore) return
        nextCursor = null
        searchedValue = value
        loading = true
        error = null
        result = null
        keyboard?.hide()
        scope.launch {
            try {
                result = if (source.id == HUANGGUO_SOURCE_ID) {
                    val (videos, cursor) = repository.searchShortDrama(value)
                    nextCursor = cursor
                    SearchResult(videos, emptyList())
                } else SearchResult(repository.searchSource(source, value), emptyList())
                if (result?.videos.isNullOrEmpty() && result?.errors.isNullOrEmpty()) error = "没有找到相关影片"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "搜索失败，请检查网络和视频源"
            } finally { loading = false }
        }
    }

    fun loadMore() {
        val cursor = nextCursor ?: return
        if (loadingMore) return
        loadingMore = true
        scope.launch {
            try {
                val (videos, next) = repository.searchShortDrama(searchedValue, cursor)
                result = SearchResult((result?.videos.orEmpty() + videos).distinctBy { it.id }, emptyList())
                nextCursor = next
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                result = result?.copy(errors = listOf(failure.message ?: "加载下一页失败"))
            } finally { loadingMore = false }
        }
    }

    LaunchedEffect(Unit) { runCatching { entryFocusRequester.requestFocus() } }

    Column(Modifier.fillMaxSize().padding(start = 108.dp, end = 38.dp, top = 28.dp, bottom = 24.dp)) {
        Text("搜索影片", color = Color.White, fontSize = 31.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(7.dp))
        Text("在当前站点中查找电影、剧集和纪录片", color = ScreenMuted, fontSize = 13.sp)
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InputBox(
                label = "片名 / 关键词",
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f).onFocusChanged { inputFocused = it.hasFocus }.focusProperties { left = menuFocusRequester },
                inputFocusRequester = entryFocusRequester,
                onSubmit = { search() }
            )
            TvActionButton("搜索", primary = true, onClick = { search() })
            if (source == null) TvActionButton("配置视频源", onClick = onOpenSources)
        }
        Spacer(Modifier.height(16.dp))
        val sourceLabel = if (source == null) "尚未启用视频源" else "搜索范围：${source.name}（当前站点）"
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (shortDrama != null && defaultSource != null) {
                fun switchScope(toShortDrama: Boolean) {
                    if (loading || loadingMore || searchShortDrama == toShortDrama) return
                    searchShortDrama = toShortDrama; result = null; error = null; nextCursor = null
                }
                TvActionButton("当前站点", selected = !searchShortDrama,
                    modifier = Modifier.focusProperties { left = menuFocusRequester }) { switchScope(false) }
                TvActionButton(HUANGGUO_NAME, selected = searchShortDrama) { switchScope(true) }
            }
            Text(sourceLabel, color = AccentGold, fontSize = 12.sp)
            if (nextCursor != null) TvActionButton(if (loadingMore) "加载中…" else "加载更多") { loadMore() }
        }
        Spacer(Modifier.height(16.dp))
        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("···", color = AccentGold, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(14.dp))
                    Text("正在查询视频站点…", color = ScreenMuted, fontSize = 14.sp)
                }
            }
            error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(error.orEmpty(), color = ScreenMuted, fontSize = 16.sp)
            }
            result != null -> {
                val items = result!!.videos
                Text("找到 ${items.size} 个结果", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                if (result!!.errors.isNotEmpty()) {
                    Spacer(Modifier.height(5.dp))
                    Text("当前站点暂不可用：${result!!.errors.joinToString("；")}", color = Color(0xFFD5A069), fontSize = 11.sp, maxLines = 2)
                }
                Spacer(Modifier.height(12.dp))
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val gridColumns = ((maxWidth + 14.dp) / (175.dp + 14.dp)).toInt().coerceAtLeast(1)
                    LazyVerticalGrid(
                        modifier = Modifier.fillMaxSize(),
                        columns = GridCells.Adaptive(175.dp),
                        contentPadding = PaddingValues(bottom = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        itemsIndexed(items, key = { _, video -> video.id }) { index, video ->
                            val videoFocusRequester = remember(video.id) { FocusRequester() }
                            VideoResultCard(
                                video = video,
                                onClick = { onSelect(video, videoFocusRequester) },
                                modifier = Modifier.focusRequester(videoFocusRequester)
                                    .focusProperties {
                                        if (index % gridColumns == 0) left = menuFocusRequester
                                    }
                            )
                        }
                    }
                }
            }
            else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (source == null) "先配置资源站，再开始查找内容" else "输入片名，搜索当前站点", color = ScreenMuted, fontSize = 16.sp)
                    if (source == null) {
                        Spacer(Modifier.height(16.dp))
                        TvActionButton("打开视频源配置", primary = true, onClick = onOpenSources)
                    }
                }
            }
        }
    }
}

@Composable
fun VideoCatalogScreen(
    repository: MacCmsRepository,
    section: String,
    listActive: Boolean,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester,
    onSelect: (RemoteVideo, FocusRequester) -> Unit,
    onOpenConfig: () -> Unit,
    onSearchShortDrama: () -> Unit = {}
) {
    val context = LocalContext.current
    val displayDatabase = remember(context) { CineoDatabase(context.applicationContext) }
    val shortDrama = remember(section) { if (section == "短剧") repository.shortDramaSource() else null }
    val source = remember(section) { shortDrama ?: repository.defaultSource() }
    var categories by remember(section, source?.id) { mutableStateOf(emptyList<VideoCategory>()) }
    var categoriesLoaded by remember(section, source?.id) { mutableStateOf(false) }
    var selectedCategoryId by remember(section) { mutableStateOf<String?>(null) }
    var videos by remember(section, source?.id) { mutableStateOf(emptyList<RemoteVideo>()) }
    var page by remember(section, source?.id) { mutableIntStateOf(1) }
    var hasMore by remember(section, source?.id) { mutableStateOf(false) }
    var loading by remember(section, source?.id) { mutableStateOf(source != null) }
    var loadingMore by remember { mutableStateOf(false) }
    var paginationError by remember { mutableStateOf<String?>(null) }
    var error by remember(section, source?.id) { mutableStateOf<String?>(null) }
    var reloadKey by remember(section, source?.id) { mutableIntStateOf(0) }
    var showPreviewConfig by remember { mutableStateOf(false) }
    var columns by remember {
        mutableIntStateOf(displayDatabase.readAppSetting(CATALOG_COLUMNS_KEY)?.toIntOrNull()?.coerceIn(2, 6) ?: 4)
    }
    var posterRatioKey by remember { mutableStateOf(displayDatabase.readAppSetting(CATALOG_POSTER_RATIO_KEY) ?: "3:4") }
    val posterRatios = listOf("3:4", "4:3", "16:9", "9:16", "1:1")
    val posterRatio = when (posterRatioKey) {
        "4:3" -> 4f / 3f
        "16:9" -> 16f / 9f
        "9:16" -> 9f / 16f
        "1:1" -> 1f
        else -> 3f / 4f
    }
    // A fresh grid starts at the top without waiting for a layout while the
    // loading branch keeps LazyVerticalGrid out of the composition.
    val gridState = key(section, source?.id, selectedCategoryId, reloadKey) {
        rememberLazyGridState()
    }
    val topVideoFocus = remember(section, source?.id, selectedCategoryId) { FocusRequester() }
    var lastFocusedVideoId by remember(section, source?.id, selectedCategoryId) { mutableStateOf<String?>(null) }
    val listScope = rememberCoroutineScope()
    BackHandler(enabled = listActive && !showPreviewConfig && videos.isNotEmpty() &&
        (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0)) {
        listScope.launch {
            gridState.scrollToItem(0)
            withFrameNanos { }
            runCatching { topVideoFocus.requestFocus() }
        }
    }
    val title = when (section) {
        "首页" -> "精选内容"
        "剧集" -> "剧集"
        "纪录片" -> "纪录片"
        "动漫" -> "动漫"
        "短剧" -> "短剧"
        else -> "电影"
    }

    LaunchedEffect(section, source?.id, selectedCategoryId, reloadKey) {
        val activeSource = source ?: return@LaunchedEffect
        loading = true
        loadingMore = false
        paginationError = null
        error = null
        videos = emptyList()
        page = 1
        hasMore = false
        try {
            if (section != "首页" && !categoriesLoaded) {
                val available = try {
                    repository.categories(activeSource.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                // The short-drama service's genres are all short dramas: keep them as they are.
                categories = if (shortDrama != null) available else catalogCategories(section, available)
                categoriesLoaded = true
                val preferred = if (shortDrama != null) null else preferredCatalogCategory(section, categories)
                if (selectedCategoryId == null && preferred != null) {
                    selectedCategoryId = preferred.id
                    return@LaunchedEffect
                }
            }
            val firstPage = repository.browse(activeSource.id, selectedCategoryId, page = 1)
            videos = firstPage.videos
            page = firstPage.page
            hasMore = firstPage.hasMore
            if (firstPage.videos.isEmpty()) error = "这个视频源暂时没有返回内容"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取视频站点内容"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(gridState, section, source?.id, selectedCategoryId, columns) {
        if (source == null) return@LaunchedEffect
        snapshotFlow {
            val layout = gridState.layoutInfo
            val lastVisibleIndex = layout.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
            lastVisibleIndex to layout.totalItemsCount
        }.distinctUntilChanged().collect { nearEnd ->
            val (lastVisibleIndex, totalItemsCount) = nearEnd
            val isNearEnd = totalItemsCount > 0 && lastVisibleIndex >= totalItemsCount - columns
            if (!isNearEnd) {
                paginationError = null
            } else if (hasMore && !loading && !loadingMore && paginationError == null) {
                loadingMore = true
                val nextPage = page + 1
                try {
                    val next = repository.browse(source.id, selectedCategoryId, page = nextPage)
                    videos = (videos + next.videos).distinctBy { it.id }
                    page = next.page
                    hasMore = next.hasMore && next.videos.isNotEmpty()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    paginationError = failure.message ?: "加载下一页失败，滚动离开后可重试"
                } finally {
                    loadingMore = false
                }
            }
        }
    }

    fun saveDisplayPreference(key: String, value: String) {
        displayDatabase.writeAppSettings(mapOf(key to value))
    }

    Column(Modifier.fillMaxSize().padding(start = 108.dp, end = 38.dp, top = 26.dp, bottom = 22.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(
                Modifier.weight(1f).padding(end = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Text(title, color = Color.White, fontSize = 31.sp, fontWeight = FontWeight.Bold)
                Text(
                    when {
                        source == null -> "还没有启用的视频源"
                        shortDrama != null -> "当前来源：${source.name}"
                        source.isDefault -> "当前默认站点：${source.name}"
                        else -> "当前站点：${source.name}"
                    },
                    color = ScreenMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (shortDrama != null) TvActionButton("搜索短剧", onClick = onSearchShortDrama)
                TvActionButton("预览配置", onClick = { showPreviewConfig = true })
            }
        }
        if (section != "首页" && categories.isNotEmpty()) {
            Spacer(Modifier.height(17.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { TvActionButton("全部", selected = selectedCategoryId == null, modifier = Modifier.focusProperties { left = menuFocusRequester }) { selectedCategoryId = null } }
                items(categories, key = { it.id }) { category ->
                    TvActionButton(category.name, selected = selectedCategoryId == category.id) {
                        selectedCategoryId = category.id
                    }
                }
            }
        }
        Spacer(Modifier.height(15.dp))
        when {
            source == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("导入默认站点或添加视频源后，这里会显示站点内容", color = ScreenMuted, fontSize = 15.sp)
                    Spacer(Modifier.height(16.dp))
                    TvActionButton("前往配置", primary = true, onClick = onOpenConfig)
                }
            }
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("···", color = AccentGold, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                    Text("正在从 ${source.name} 拉取$title…", color = ScreenMuted, fontSize = 14.sp)
                }
            }
            error != null && videos.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error.orEmpty(), color = ScreenMuted, fontSize = 15.sp)
                    Spacer(Modifier.height(14.dp))
                    TvActionButton("重新加载", primary = true) { reloadKey++ }
                }
            }
            videos.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无内容", color = ScreenMuted, fontSize = 15.sp)
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("${videos.size} 部 · 来自 ${source.name}", color = AccentGold, fontSize = 11.sp)
                    if (loadingMore) Text("⟳ 正在加载下一页…", color = Color.White, fontSize = 12.sp)
                }
                Spacer(Modifier.height(10.dp))
                LazyVerticalGrid(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = gridState,
                    columns = GridCells.Fixed(columns),
                    contentPadding = PaddingValues(bottom = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    itemsIndexed(videos, key = { _, video -> video.id }) { index, video ->
                        val videoFocusRequester = remember(video.id) { FocusRequester() }
                        val lastIsVisible = gridState.layoutInfo.visibleItemsInfo.any { it.key == lastFocusedVideoId }
                        val isEntry = if (lastIsVisible) video.id == lastFocusedVideoId else index == gridState.firstVisibleItemIndex
                        VideoResultCard(
                            video = video,
                            onClick = { onSelect(video, videoFocusRequester) },
                            posterAspectRatio = posterRatio,
                            modifier = Modifier
                                .then(if (isEntry) Modifier.focusRequester(entryFocusRequester) else Modifier)
                                .then(if (index == 0) Modifier.focusRequester(topVideoFocus) else Modifier)
                                .focusRequester(videoFocusRequester)
                                .onFocusChanged { if (it.isFocused) lastFocusedVideoId = video.id }
                                .focusProperties {
                                    if (index % columns == 0) left = menuFocusRequester
                                }
                        )
                    }
                    if (loadingMore || paginationError != null) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    if (loadingMore) "正在加载下一页…" else paginationError.orEmpty(),
                                    color = ScreenMuted,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPreviewConfig) {
        val columnFocus = remember { (2..6).associateWith { FocusRequester() } }
        val ratioFocus = remember { posterRatios.associateWith { FocusRequester() } }
        val doneFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            columnFocus.getValue(columns).requestFocus()
        }
        Dialog(
            onDismissRequest = { showPreviewConfig = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.width(620.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF18212D)).padding(26.dp)
            ) {
                Text("预览配置", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(7.dp))
                Text("更改当前列表每行列数和封面比例", color = ScreenMuted, fontSize = 12.sp)
                Spacer(Modifier.height(24.dp))
                Text("每行展示", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (2..6).forEach { count ->
                        TvActionButton(
                            "${count} 列",
                            selected = columns == count,
                            modifier = Modifier.focusRequester(columnFocus.getValue(count)).focusProperties {
                                down = ratioFocus.getValue(posterRatioKey)
                            },
                            onClick = {
                                columns = count
                                saveDisplayPreference(CATALOG_COLUMNS_KEY, count.toString())
                            }
                        )
                    }
                }
                Spacer(Modifier.height(22.dp))
                Text("封面比例", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    posterRatios.forEach { ratio ->
                        TvActionButton(
                            ratio,
                            selected = posterRatioKey == ratio,
                            modifier = Modifier.focusRequester(ratioFocus.getValue(ratio)).focusProperties {
                                up = columnFocus.getValue(columns)
                                down = doneFocus
                            },
                            onClick = {
                                posterRatioKey = ratio
                                saveDisplayPreference(CATALOG_POSTER_RATIO_KEY, ratio)
                            }
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TvActionButton(
                        "完成", primary = true,
                        modifier = Modifier.focusRequester(doneFocus).focusProperties {
                            up = ratioFocus.getValue(posterRatioKey)
                        },
                        onClick = { showPreviewConfig = false }
                    )
                }
            }
        }
    }
}

private const val CATALOG_COLUMNS_KEY = "catalog.columns"
private const val CATALOG_POSTER_RATIO_KEY = "catalog.poster_ratio"

private fun catalogCategories(section: String, categories: List<VideoCategory>): List<VideoCategory> {
    val byId = categories.associateBy { it.id }
    val parentIds = categories.mapNotNull { it.parentId }.toSet()
    fun pathNames(category: VideoCategory): List<String> {
        val names = mutableListOf(category.name)
        var parentId = category.parentId
        val seen = mutableSetOf(category.id)
        while (parentId != null && seen.add(parentId)) {
            val parent = byId[parentId] ?: break
            names += parent.name
            parentId = parent.parentId
        }
        return names
    }
    fun matchesPath(names: List<String>): Boolean = names.any { name -> when (section) {
        "电影" -> name.contains("电影") || name.contains("影片") ||
            (name.endsWith("片") && !name.contains("动漫") && !name.contains("纪录") && !name.contains("综艺"))
        "剧集" -> listOf("电视剧", "剧集", "连续剧", "短剧", "台剧", "韩剧", "美剧", "日剧", "series", "tv")
            .any { name.contains(it, ignoreCase = true) } &&
            !name.contains("片") && !name.contains("动漫") && !name.contains("动画") && !name.contains("综艺")
        "纪录片" -> name.contains("纪录") || name.contains("纪实")
        "动漫" -> listOf("动漫", "动画", "番剧", "anime").any { name.contains(it, ignoreCase = true) }
        "短剧" -> name.contains("短剧")
        else -> false
    } }
    return categories.filter { it.id !in parentIds && matchesPath(pathNames(it)) }
}

private fun preferredCatalogCategory(section: String, categories: List<VideoCategory>): VideoCategory? {
    val names = when (section) {
        "电影" -> listOf("电影片", "电影")
        "剧集" -> listOf("连续剧", "电视剧", "剧集")
        "纪录片" -> listOf("纪录片", "纪录")
        "动漫" -> listOf("动漫", "动漫片", "动画", "番剧")
        "短剧" -> listOf("短剧")
        else -> emptyList()
    }
    return names.firstNotNullOfOrNull { target ->
        categories.firstOrNull { it.name.equals(target, ignoreCase = true) }
    } ?: categories.firstOrNull()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VideoHomeScreen(
    repository: MacCmsRepository,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester,
    preserveHeroPositionOnMenuEntry: MutableState<Boolean>,
    onContentFocused: (FocusRequester) -> Unit = {},
    dataRevision: Int,
    onOpenDetail: (RemoteVideo, FocusRequester) -> Unit,
    onResume: (WatchRecord) -> Unit,
    onOpenList: (String) -> Unit,
    onOpenSection: (String) -> Unit,
    onOpenConfig: () -> Unit
) {
    val huangguoRevision by HuangguoCloud.revision.collectAsState()
    val source = remember { repository.defaultSource() }
    var rows by remember(source?.id) { mutableStateOf<Map<String, List<RemoteVideo>>>(emptyMap()) }
    var loading by remember(source?.id) { mutableStateOf(source != null) }
    var error by remember(source?.id) { mutableStateOf<String?>(null) }
    var refreshKey by remember(source?.id) { mutableIntStateOf(0) }
    var watchRecords by remember { mutableStateOf(repository.watchHistory()) }
    var favorites by remember { mutableStateOf(repository.favorites()) }
    val sections = listOf("电影", "剧集", "动漫", "短剧")

    LaunchedEffect(dataRevision) {
        watchRecords = repository.watchHistory()
        favorites = repository.favorites()
    }

    LaunchedEffect(source?.id, refreshKey, huangguoRevision) {
        val activeSource = source ?: return@LaunchedEffect
        loading = true
        error = null
        try {
            val categories = repository.categories(activeSource.id)
            val shortDrama = repository.shortDramaSource()
            val selected = sections.filterNot { shortDrama != null && it == "短剧" }.mapNotNull { section ->
                preferredCatalogCategory(section, catalogCategories(section, categories))?.let { section to it.id }
            }
            val loaded = coroutineScope {
                selected.map { (section, categoryId) -> async {
                    section to runCatching { repository.browse(activeSource.id, categoryId, 1).videos }
                        .getOrElse { emptyList() }
                } }.awaitAll()
            }
            val shortDramaRow = shortDrama?.let {
                "短剧" to runCatching { repository.browse(it.id, null, 1).videos }.getOrElse { emptyList() }
            }
            rows = (loaded + listOfNotNull(shortDramaRow)).toMap()
            if (rows.values.all { it.isEmpty() }) error = "默认视频源暂时没有返回内容"
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取首页内容"
        } finally { loading = false }
    }

    val continueRecords = watchRecords.filter { it.positionMs > 0 && !it.isComplete }
    val latest = watchRecords.firstOrNull()
    val featured = latest?.video ?: sections.firstNotNullOfOrNull { rows[it]?.firstOrNull() }

    if (source == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("配置默认视频源后，首页会自动展示站点内容", color = ScreenMuted, fontSize = 15.sp)
                Spacer(Modifier.height(16.dp))
                TvActionButton("前往配置", primary = true, modifier = Modifier.focusRequester(entryFocusRequester), onClick = onOpenConfig)
            }
        }
        return
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val platformBringIntoViewSpec = LocalBringIntoViewSpec.current
    val homeBringIntoViewSpec = remember(platformBringIntoViewSpec, preserveHeroPositionOnMenuEntry) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                if (preserveHeroPositionOnMenuEntry.value) {
                    MinimalFocusBringIntoViewSpec.calculateScrollDistance(offset, size, containerSize)
                } else {
                    platformBringIntoViewSpec.calculateScrollDistance(offset, size, containerSize)
                }
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides homeBringIntoViewSpec) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    (event.key == Key.DirectionUp || event.key == Key.DirectionDown)
                ) {
                    preserveHeroPositionOnMenuEntry.value = false
                }
                false
            },
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                if (featured != null) {
                    RemoteHomeHero(
                        video = featured,
                        entryFocusRequester = entryFocusRequester,
                        menuFocusRequester = menuFocusRequester,
                        eyebrow = if (latest != null) "最近观看" else "",
                        primaryLabel = homeHeroPrimaryLabel(latest),
                        onHeroActionFocus = {
                            val needsScrollToTop = listState.firstVisibleItemIndex != 0 ||
                                listState.firstVisibleItemScrollOffset != 0
                            if (!preserveHeroPositionOnMenuEntry.value || needsScrollToTop) {
                                preserveHeroPositionOnMenuEntry.value = true
                            }
                            if (needsScrollToTop) {
                                scope.launch { listState.scrollToItem(0) }
                            }
                        },
                        onHeroActionUp = {
                            val needsScrollToTop = listState.firstVisibleItemIndex != 0 ||
                                listState.firstVisibleItemScrollOffset != 0
                            if (needsScrollToTop) {
                                preserveHeroPositionOnMenuEntry.value = true
                                scope.launch { listState.scrollToItem(0) }
                                true
                            } else false
                        },
                        onPrimary = { if (latest != null) onResume(latest) else onOpenDetail(featured, entryFocusRequester) },
                        onSecondary = { video, requester -> onOpenDetail(video, requester) }
                    )
                } else if (loading) {
                    Box(
                        Modifier.fillMaxWidth().height(400.dp).focusRequester(entryFocusRequester).focusable(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("正在从 ${source.name} 获取首页内容…", color = ScreenMuted, fontSize = 15.sp)
                    }
                } else if (error != null) {
                    Column(
                        Modifier.fillMaxWidth().height(400.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(error.orEmpty(), color = ScreenMuted, fontSize = 14.sp)
                        Spacer(Modifier.height(12.dp))
                        TvActionButton("重新加载", modifier = Modifier.focusRequester(entryFocusRequester)) { refreshKey++ }
                    }
                }
            }
            if (continueRecords.isNotEmpty()) item {
                Box(Modifier.fillMaxWidth().padding(start = 108.dp, end = 36.dp)) {
                    HomeContentRail(
                        title = "继续观看",
                        videos = continueRecords.map { it.video },
                        progressById = continueRecords.associate { it.video.id to it.progress },
                        onMore = { onOpenList("继续观看") },
                        onSelect = { video, _ -> continueRecords.firstOrNull { it.video.id == video.id }?.let(onResume) },
                        menuFocusRequester = menuFocusRequester,
                        onContentFocused = onContentFocused,
                        bringIntoViewSpec = platformBringIntoViewSpec
                    )
                }
            }
            if (favorites.isNotEmpty()) item {
                Box(Modifier.fillMaxWidth().padding(start = 108.dp, end = 36.dp)) {
                    HomeContentRail(
                        title = "我的收藏",
                        videos = favorites,
                        onMore = { onOpenList("我的收藏") },
                        onSelect = onOpenDetail,
                        menuFocusRequester = menuFocusRequester,
                        onContentFocused = onContentFocused,
                        bringIntoViewSpec = platformBringIntoViewSpec
                    )
                }
            }
            sections.forEach { section ->
                val videos = rows[section].orEmpty()
                if (videos.isNotEmpty()) item {
                    Box(Modifier.fillMaxWidth().padding(start = 108.dp, end = 36.dp)) {
                        HomeContentRail(
                            title = section,
                            videos = videos,
                            onMore = { onOpenSection(section) },
                            onSelect = onOpenDetail,
                            menuFocusRequester = menuFocusRequester,
                            onContentFocused = onContentFocused,
                            bringIntoViewSpec = platformBringIntoViewSpec
                        )
                    }
                }
            }
            if (loading) item {
                Text("正在加载分类内容…", Modifier.padding(start = 108.dp, top = 10.dp), color = ScreenMuted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun RemoteHomeHero(
    video: RemoteVideo,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester,
    eyebrow: String,
    primaryLabel: String,
    onHeroActionFocus: () -> Unit,
    onHeroActionUp: () -> Boolean,
    onPrimary: () -> Unit,
    onSecondary: (RemoteVideo, FocusRequester) -> Unit
) {
    val metadata = cachedTmdbMetadata(video)
    val tmdbRepository = LocalTmdbMetadataRepository.current
    val displayVideo = metadata.displayVideo(video)
    val artworkUrl = metadata?.backdropUrl?.takeIf(String::isNotBlank) ?: displayVideo.posterUrl
    val configuration = tmdbRepository?.configurationRevision?.collectAsState()?.value
    var artwork by remember(artworkUrl, configuration) { mutableStateOf<ImageBitmap?>(null) }
    val secondaryFocusRequester = remember(video.id) { FocusRequester() }
    LaunchedEffect(artworkUrl, configuration) {
        artwork = loadArtwork(artworkUrl, tmdbRepository) ?: loadArtwork(video.posterUrl)
    }
    Box(Modifier.fillMaxWidth().height(420.dp).clipToBounds()) {
        val loadedArtwork = artwork
        if (loadedArtwork != null) {
            Image(
                loadedArtwork,
                contentDescription = video.title,
                modifier = Modifier.fillMaxSize(),
                alignment = Alignment.TopCenter,
                contentScale = ContentScale.Crop
            )
        } else {
            Box(
                Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF334354), Color(0xFF151B27)))),
                contentAlignment = Alignment.Center
            ) {
                Text(video.title.take(1), color = Color.White.copy(alpha = .55f), fontSize = 54.sp, fontWeight = FontWeight.Bold)
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(colorStops = arrayOf(
            0f to ScreenInk.copy(alpha = .96f),
            .34f to ScreenInk.copy(alpha = .82f),
            .56f to ScreenInk.copy(alpha = .44f),
            .76f to Color.Transparent,
            1f to Color.Transparent
        ))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(colorStops = arrayOf(
            0f to ScreenInk.copy(alpha = .22f),
            .52f to Color.Transparent,
            .73f to ScreenInk.copy(alpha = .30f),
            .90f to ScreenInk.copy(alpha = .82f),
            1f to ScreenInk
        ))))
        Column(
            Modifier.align(Alignment.CenterStart)
                .padding(start = 140.dp, end = 40.dp)
                .widthIn(max = 590.dp)
        ) {
            if (eyebrow.isNotBlank()) {
                Text(eyebrow, color = AccentGold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
            }
            Text(video.title, color = Color.White, fontSize = 33.sp, fontWeight = FontWeight.Bold, maxLines = 2)
            Spacer(Modifier.height(9.dp))
            Text(listOf(displayVideo.year, video.category, displayVideo.rating.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0.0 }?.let { "★ $it" }.orEmpty(), metadata?.genres?.joinToString(" / ").orEmpty(), video.sourceName).filter(String::isNotBlank).joinToString("　·　"), color = Color.White.copy(alpha = .86f), fontSize = 12.sp)
            Spacer(Modifier.height(9.dp))
            Text(displayVideo.description.ifBlank { "从喜欢的故事开始观看。" }, color = ScreenMuted, fontSize = 12.sp, lineHeight = 19.sp, maxLines = 2)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvActionButton(
                    primaryLabel,
                    primary = true,
                    modifier = Modifier.focusRequester(entryFocusRequester)
                        .onFocusChanged { if (it.isFocused) onHeroActionFocus() }
                        .onKeyEvent { event ->
                            event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp && onHeroActionUp()
                        }
                        .focusProperties { left = menuFocusRequester },
                    onClick = onPrimary
                )
                TvActionButton(
                    "影片详情",
                    modifier = Modifier.focusRequester(secondaryFocusRequester)
                        .onFocusChanged { if (it.isFocused) onHeroActionFocus() }
                        .onKeyEvent { event ->
                            event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp && onHeroActionUp()
                        },
                    onClick = { onSecondary(video, secondaryFocusRequester) }
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeContentRail(
    title: String,
    videos: List<RemoteVideo>,
    onMore: () -> Unit,
    onSelect: (RemoteVideo, FocusRequester) -> Unit,
    menuFocusRequester: FocusRequester,
    bringIntoViewSpec: BringIntoViewSpec,
    onContentFocused: (FocusRequester) -> Unit = {},
    progressById: Map<String, Float> = emptyMap()
) {
    val moreFocusRequester = remember(title) { FocusRequester() }
    var lastFocusedVideoRequester by remember(title) { mutableStateOf<FocusRequester?>(null) }

    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TvActionButton(
                "查看更多  ›",
                modifier = Modifier.focusRequester(moreFocusRequester)
                    .onFocusChanged { if (it.isFocused) onContentFocused(moreFocusRequester) }
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                            runCatching { lastFocusedVideoRequester?.requestFocus() == true }.getOrDefault(false)
                        } else false
                    },
                onClick = onMore
            )
        }
        Spacer(Modifier.height(10.dp))
        CompositionLocalProvider(LocalBringIntoViewSpec provides bringIntoViewSpec) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(end = 12.dp)) {
                itemsIndexed(videos, key = { _, video -> video.id }) { index, video ->
                    val videoFocusRequester = remember(video.id) { FocusRequester() }
                    VideoResultCard(
                        video = video,
                        onClick = { onSelect(video, videoFocusRequester) },
                        progress = progressById[video.id],
                        onFocused = {
                            lastFocusedVideoRequester = videoFocusRequester
                            onContentFocused(videoFocusRequester)
                        },
                        modifier = Modifier.width(176.dp)
                            .focusRequester(videoFocusRequester)
                            .focusProperties {
                                if (index == 0) left = menuFocusRequester
                            }
                            .focusProperties { up = moreFocusRequester }
                            .onKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
                                    moreFocusRequester.requestFocus()
                                    true
                                } else false
                            }
                    )
                }
            }
        }
    }
}

@Composable
internal fun LocalVideoListScreen(
    repository: MacCmsRepository,
    section: String,
    dataRevision: Int,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester,
    onOpenDetail: (RemoteVideo, FocusRequester) -> Unit,
    onResume: (WatchRecord) -> Unit,
    onDeleteRecord: suspend (WatchRecord) -> MacCmsRepository.WatchDeletion,
) {
    var records by remember { mutableStateOf(repository.watchHistory()) }
    var favorites by remember { mutableStateOf(repository.favorites()) }
    LaunchedEffect(dataRevision) {
        records = repository.watchHistory()
        favorites = repository.favorites()
    }
    val isContinue = section == "继续观看"
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    var deletion by remember(section) { mutableStateOf<WatchRecord?>(null) }
    var deleting by remember(section) { mutableStateOf(false) }
    var message by remember(section) { mutableStateOf<String?>(null) }
    var restoreIndex by remember(section) { mutableStateOf<Int?>(null) }
    val cancelFocus = remember { FocusRequester() }
    val continued = records.filter { it.positionMs > 0 && !it.isComplete }
    val videos = if (isContinue) continued.map { it.video } else favorites
    val recordsById = continued.associateBy { it.video.id }
    LaunchedEffect(restoreIndex, videos) {
        val target = restoreIndex ?: return@LaunchedEffect
        if (videos.isEmpty()) {
            runCatching { menuFocusRequester.requestFocus() }
            restoreIndex = null
        } else {
            grid.scrollToItem(target.coerceAtMost(videos.lastIndex))
        }
    }
    deletion?.let { record ->
        fun dismiss() {
            restoreIndex = videos.indexOfFirst { it.id == record.video.id }.coerceAtLeast(0)
            deletion = null
        }
        Dialog(onDismissRequest = { if (!deleting) dismiss() }) {
            Column(Modifier.widthIn(max = 460.dp).clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF18222E)).padding(26.dp)) {
                Text("删除播放记录？", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                Text("《${record.video.title}》的观看进度将被清除。已绑定的设备在同步后更新。", color = ScreenMuted, fontSize = 14.sp)
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvActionButton("取消", modifier = Modifier.focusRequester(cancelFocus)) { if (!deleting) dismiss() }
                    TvActionButton(if (deleting) "正在删除…" else "确认删除", modifier = Modifier.testTag("watch-delete-confirm")) {
                        if (deleting) return@TvActionButton
                        deleting = true
                        scope.launch {
                            val result = try { onDeleteRecord(record) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { null }
                            finally { deleting = false }
                            message = when (result) {
                                MacCmsRepository.WatchDeletion.QUEUED -> "已删除播放记录，等待 Hub 同步。"
                                MacCmsRepository.WatchDeletion.LOCAL_ONLY -> "已删除此电视的播放记录。"
                                MacCmsRepository.WatchDeletion.UNVERIFIED -> "无法确认这条记录的同步身份，记录已保留。"
                                MacCmsRepository.WatchDeletion.CHANGED -> "这条记录已更新，请重试。"
                                null -> "删除失败，请重试。"
                            }
                            dismiss()
                            records = repository.watchHistory()
                        }
                    }
                }
            }
            LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
        }
    }
    Column(Modifier.fillMaxSize().padding(start = 108.dp, end = 38.dp, top = 28.dp, bottom = 22.dp)) {
        Text(section, color = Color.White, fontSize = 31.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("${videos.size} 部影片", color = ScreenMuted, fontSize = 12.sp)
        message?.let { Text(it, color = ScreenMuted, fontSize = 12.sp) }
        Spacer(Modifier.height(16.dp))
        if (videos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (isContinue) "还没有继续观看的影片" else "还没有收藏影片", color = ScreenMuted, fontSize = 15.sp)
            }
        } else {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val gridColumns = ((maxWidth + 14.dp) / (175.dp + 14.dp)).toInt().coerceAtLeast(1)
                LazyVerticalGrid(
                    state = grid,
                    modifier = Modifier.fillMaxSize(),
                    columns = GridCells.Adaptive(175.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    itemsIndexed(videos, key = { _, video -> video.id }) { index, video ->
                        val fallbackFocusRequester = remember(video.id) { FocusRequester() }
                        val videoFocusRequester = if (index == 0) entryFocusRequester else fallbackFocusRequester
                        val record = recordsById[video.id].takeIf { isContinue }
                        val deleteFocus = remember(video.id) { FocusRequester() }
                        LaunchedEffect(restoreIndex, videos.size) {
                            if (restoreIndex?.coerceAtMost(videos.lastIndex) == index) {
                                withFrameNanos { }
                                runCatching { videoFocusRequester.requestFocus() }
                                restoreIndex = null
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            VideoResultCard(
                                video = video,
                                onClick = {
                                    val record = recordsById[video.id]
                                    if (isContinue && record != null) onResume(record) else onOpenDetail(video, videoFocusRequester)
                                },
                                progress = recordsById[video.id]?.progress,
                                modifier = Modifier.focusRequester(videoFocusRequester)
                                    .focusProperties {
                                        if (index % gridColumns == 0) left = menuFocusRequester
                                        if (record != null) down = deleteFocus
                                    }
                            )
                            if (record != null) {
                                TvActionButton("删除记录", modifier = Modifier.fillMaxWidth()
                                    .testTag("watch-delete-${video.id}").focusRequester(deleteFocus)
                                    .focusProperties {
                                        up = videoFocusRequester
                                        if (index % gridColumns == 0) left = menuFocusRequester
                                    }
                                ) {
                                    message = null
                                    deletion = record
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbitAccessGate(settings: OrbitLocalSettings, focus: FocusRequester, menuFocusRequester: FocusRequester, onUnlocked: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    val verifyFocus = remember { FocusRequester() }
    Box(Modifier.fillMaxSize().padding(start = 108.dp, end = 40.dp, top = 24.dp, bottom = 24.dp)
        .verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF141C27)).border(1.dp, Color.White.copy(alpha = .08f), RoundedCornerShape(18.dp))
            .padding(horizontal = 28.dp, vertical = 26.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(AccentGold.copy(alpha = .13f)), contentAlignment = Alignment.Center) {
                    Image(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(23.dp), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(AccentGold))
                }
                Column {
                    Text("Orbit", color = AccentGold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (settings.enabled) "访问验证" else "Orbit 已停用", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(if (settings.enabled) "请输入访问密码以继续。" else "请在设置中启用 Orbit。", color = ScreenMuted, fontSize = 13.sp)
            if (settings.enabled) {
                Spacer(Modifier.height(20.dp))
                InputBox("访问密码", password, { password = it.take(128); error = false },
                    modifier = Modifier.testTag("orbit-gate-password").focusProperties { left = menuFocusRequester; down = verifyFocus },
                    inputFocusRequester = focus, obscureText = true)
                if (error) {
                    Spacer(Modifier.height(8.dp))
                    Text("密码不正确，请重试。", modifier = Modifier.testTag("orbit-gate-error"), color = Color(0xFFFFA69A), fontSize = 12.sp)
                }
                Spacer(Modifier.height(18.dp))
                TvActionButton("验证并进入", primary = true, modifier = Modifier.testTag("orbit-gate-verify")
                    .focusRequester(verifyFocus).focusProperties { up = focus; left = menuFocusRequester }, onClick = {
                    if (settings.unlock(password)) { password = ""; onUnlocked() } else error = true
                })
            }
        }
    }
    LaunchedEffect(Unit) { if (settings.enabled) runCatching { focus.requestFocus() } }
}

@Composable
internal fun OrbitSettingsPage(repository: OrbitPluginRepository, entryFocusRequester: FocusRequester, menuFocusRequester: FocusRequester, onOrbitDisabled: (String?) -> Unit) {
    val settings = repository.localSettings
    var globalEnabled by remember { mutableStateOf(settings.enabled) }
    var timeout by remember { mutableIntStateOf(settings.timeoutMinutes) }
    var oldPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var passwordMessage by remember { mutableStateOf<String?>(null) }
    var passwordBusy by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showPluginDialog by remember { mutableStateOf(false) }
    var hasPassword by remember { mutableStateOf(settings.hasPassword) }
    val timeoutFocus = remember { List(5) { FocusRequester() } }
    val passwordButtonFocus = remember { FocusRequester() }
    val oldFocus = remember { FocusRequester() }
    val newFocus = remember { FocusRequester() }
    val confirmationFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    val manageFocus = remember { FocusRequester() }
    val refreshFocus = remember { FocusRequester() }
    val pluginCloseFocus = remember { FocusRequester() }
    var plugins by remember { mutableStateOf(settings.plugins()) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pluginIds = plugins.distinctBy { it.id }.map { it.id }
    val pluginFocus = remember(pluginIds) { pluginIds.map { FocusRequester() } }
    fun closePasswordDialog() {
        if (passwordBusy) return
        showPasswordDialog = false
        oldPassword = ""; newPassword = ""; confirmation = ""; passwordMessage = null
        scope.launch { withFrameNanos { }; runCatching { passwordButtonFocus.requestFocus() } }
    }
    fun closePluginDialog() {
        showPluginDialog = false
        scope.launch { withFrameNanos { }; runCatching { manageFocus.requestFocus() } }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Orbit 插件", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text("管理本机的 Orbit 访问与插件。使用插件需要连接 Hub。", color = ScreenMuted, fontSize = 13.sp)
        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth().widthIn(max = 680.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Orbit 访问", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(if (globalEnabled) "已启用" else "已停用", color = if (globalEnabled) AccentGold else ScreenMuted, fontSize = 12.sp)
            }
            TvActionButton(if (globalEnabled) "停用 Orbit" else "启用 Orbit", modifier = Modifier.testTag("orbit-global").focusRequester(entryFocusRequester).focusProperties { left = menuFocusRequester; down = timeoutFocus[0] }, onClick = {
                settings.enabled = !globalEnabled; globalEnabled = settings.enabled
                if (!globalEnabled) onOrbitDisabled(null)
            })
        }
        Spacer(Modifier.height(18.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = .09f)))
        Spacer(Modifier.height(18.dp))
        Text("访问密码", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(5.dp))
        Text(if (hasPassword) "离开 Orbit 后开始计时，时长内返回无需验证。" else "设置密码后，进入 Orbit 时需要验证。", color = ScreenMuted, fontSize = 12.sp)
        Spacer(Modifier.height(14.dp))
        Text("免验证时长", color = Color.White.copy(alpha = .84f), fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 5, 10, 30, 60).forEachIndexed { index, minutes ->
                TvActionButton("${minutes}分钟", selected = timeout == minutes, modifier = Modifier.testTag("orbit-timeout-$minutes").focusRequester(timeoutFocus[index]).focusProperties {
                    up = entryFocusRequester; down = passwordButtonFocus
                    left = if (index == 0) menuFocusRequester else timeoutFocus[index - 1]
                    if (index < timeoutFocus.lastIndex) right = timeoutFocus[index + 1]
                }, onClick = { settings.timeoutMinutes = minutes; timeout = minutes })
            }
        }
        Spacer(Modifier.height(16.dp))
        TvActionButton(if (hasPassword) "修改密码" else "设置密码", modifier = Modifier.testTag("orbit-password-button")
            .focusRequester(passwordButtonFocus).focusProperties { up = timeoutFocus[0]; down = manageFocus; left = menuFocusRequester }, onClick = {
            passwordMessage = null; showPasswordDialog = true
        })
        Spacer(Modifier.height(22.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = .09f)))
        Spacer(Modifier.height(18.dp))
        Text("插件管理", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(5.dp))
        Text("查看并管理本机插件。", color = ScreenMuted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        TvActionButton("管理插件", modifier = Modifier.testTag("orbit-manage-plugins").focusRequester(manageFocus)
            .focusProperties { up = passwordButtonFocus; left = menuFocusRequester }, onClick = {
                plugins = settings.plugins(); error = null; showPluginDialog = true
            })
    }
    if (showPluginDialog) {
        Dialog(onDismissRequest = { closePluginDialog() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(Modifier.fillMaxWidth(.9f).widthIn(max = 620.dp).heightIn(max = 580.dp)
                .clip(RoundedCornerShape(14.dp)).background(Color(0xFF151D28))
                .verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("插件管理", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                Text("启用或停用本机插件；配置也会在云同步时更新。", color = ScreenMuted, fontSize = 12.sp)
                TvActionButton(if (loading) "正在拉取…" else "拉取插件列表", modifier = Modifier.testTag("orbit-refresh")
                    .focusRequester(refreshFocus).focusProperties { down = pluginFocus.firstOrNull() ?: pluginCloseFocus }, onClick = {
                    if (!loading) scope.launch {
                        loading = true; error = null
                        try { plugins = withContext(Dispatchers.IO) { repository.refreshPlugins() } }
                        catch (failure: Exception) { error = failure.message ?: "拉取插件列表失败" }
                        finally { loading = false }
                    }
                })
                error?.let { Text(it, color = Color(0xFFFFA69A), fontSize = 14.sp) }
                if (plugins.isEmpty()) {
                    Text("暂无插件", color = Color.White.copy(alpha = .85f), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("请先绑定 Hub 并拉取插件列表。", color = ScreenMuted, fontSize = 12.sp)
                }
                plugins.distinctBy { it.id }.forEachIndexed { index, plugin ->
                    val enabled = remember(plugin.id, revision) { settings.isEnabled(plugin.id) }
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(plugin.name, color = Color.White, fontSize = 17.sp)
                            Text(if (enabled) "已启用" else "已停用", color = ScreenMuted, fontSize = 13.sp)
                        }
                        TvActionButton(if (enabled) "停用" else "启用", modifier = Modifier.testTag("orbit-plugin-$index").focusRequester(pluginFocus[index]).focusProperties {
                            up = if (index == 0) refreshFocus else pluginFocus[index - 1]
                            down = if (index == pluginFocus.lastIndex) pluginCloseFocus else pluginFocus[index + 1]
                        }, onClick = {
                            scope.launch {
                                val saved = withContext(Dispatchers.IO) { settings.setEnabled(plugin.id, !enabled) }
                                error = if (saved) null else "插件设置保存失败，请检查存储或设备绑定后重试"
                                if (saved && enabled) onOrbitDisabled(plugin.id)
                                revision++
                            }
                        })
                    }
                }
                TvActionButton("关闭", modifier = Modifier.testTag("orbit-plugin-close").focusRequester(pluginCloseFocus)
                    .focusProperties { up = pluginFocus.lastOrNull() ?: refreshFocus }, onClick = { closePluginDialog() })
            }
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { refreshFocus.requestFocus() } }
        }
    }

    if (showPasswordDialog) {
        Dialog(onDismissRequest = { closePasswordDialog() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(Modifier.fillMaxWidth(.9f).widthIn(max = 560.dp).heightIn(max = 580.dp)
                .clip(RoundedCornerShape(14.dp)).background(Color(0xFF151D28))
                .verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (hasPassword) "修改密码" else "设置密码", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                Text(if (hasPassword) "请输入当前密码；新密码留空可清除密码。" else "设置后，进入 Orbit 时需要验证。", color = ScreenMuted, fontSize = 12.sp)
                if (hasPassword) InputBox("当前密码", oldPassword, { oldPassword = it.take(128) },
                    modifier = Modifier.testTag("orbit-old-password").focusRequester(oldFocus).focusProperties { down = newFocus }, obscureText = true)
                InputBox(if (hasPassword) "新密码（留空可清除）" else "新密码", newPassword, { newPassword = it.take(128) },
                    modifier = Modifier.testTag("orbit-new-password").focusRequester(newFocus).focusProperties { if (hasPassword) up = oldFocus; down = confirmationFocus }, obscureText = true)
                InputBox("再次输入新密码", confirmation, { confirmation = it.take(128) },
                    modifier = Modifier.testTag("orbit-confirm-password").focusRequester(confirmationFocus).focusProperties { up = newFocus; down = saveFocus }, obscureText = true)
                passwordMessage?.let { Text(it, color = Color(0xFFFFA69A), fontSize = 13.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvActionButton("取消", modifier = Modifier.testTag("orbit-password-cancel").focusRequester(cancelFocus).focusProperties { up = confirmationFocus; right = saveFocus }, onClick = { closePasswordDialog() })
                    TvActionButton(if (passwordBusy) "正在保存…" else "保存密码", primary = true,
                        modifier = Modifier.testTag("orbit-save-password").focusRequester(saveFocus).focusProperties { up = confirmationFocus; left = cancelFocus }, onClick = {
                        if (!passwordBusy) {
                            when {
                                !hasPassword && newPassword.isEmpty() -> passwordMessage = "请输入新密码"
                                newPassword != confirmation -> passwordMessage = "两次输入的新密码不一致"
                                else -> {
                                    passwordBusy = true
                                    val current = oldPassword
                                    val next = newPassword
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            if (settings.hasPassword && !settings.verify(current)) "当前密码不正确"
                                            else if (!settings.setPassword(next)) "密码保存失败，请检查存储后重试"
                                            else null
                                        }
                                        passwordBusy = false
                                        if (result == null) { hasPassword = settings.hasPassword; closePasswordDialog() }
                                        else passwordMessage = result
                                    }
                                }
                            }
                        }
                    })
                }
            }
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { (if (hasPassword) oldFocus else newFocus).requestFocus() } }
        }
    }
}

@Composable
internal fun SettingsScreen(
    update: ReleaseUpdate?,
    updateChecking: Boolean,
    updateCheckFailed: Boolean,
    repository: MacCmsRepository,
    tmdbSettings: TmdbSettingsStore,
    tmdbRepository: TmdbMetadataRepository,
    hubSyncEngine: HubSyncEngine,
    orbitRepository: OrbitPluginRepository,
    onOrbitDisabled: (String?) -> Unit,
    menuSettings: NavigationMenuSettings,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester,
    onMenuSettingsChange: (NavigationMenuSettings) -> Unit
) {
    val context = LocalContext.current
    val packageInfo = remember(context) {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
    }
    val versionName = packageInfo?.versionName?.takeIf { it.isNotBlank() } ?: "未知"
    val versionCode = packageInfo?.longVersionCode?.toString() ?: "未知"
    var selectedSetting by remember { mutableStateOf("视频源") }
    var sources by remember { mutableStateOf(repository.sources()) }
    var editing by remember { mutableStateOf<VideoSource?>(null) }
    var addDialog by remember { mutableStateOf(false) }
    var importDialog by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var pendingTest by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val detailEntryFocusRequester = remember { FocusRequester() }
    val selectedSettingFocusRequester = remember { FocusRequester() }

    LaunchedEffect(entryFocusRequester) {
        entryFocusRequester.requestFocus()
    }

    fun loadBundledSources() {
        val count = repository.importDefaultSources()
        sources = repository.sources()
        message = "已导入 $count 个内置站点，默认站点为如意资源。站点地址来自 Flutter 版默认配置。"
    }

    Row(
        Modifier.fillMaxSize().padding(start = 108.dp, end = 40.dp, top = 26.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Column(Modifier.width(225.dp).fillMaxHeight().focusProperties { left = menuFocusRequester }) {
            Text("配置", color = Color.White, fontSize = 31.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text("设置分类", color = ScreenMuted, fontSize = 13.sp)
            Spacer(Modifier.height(26.dp))
            SettingsMenuItem(
                "视频源",
                selected = selectedSetting == "视频源",
                modifier = Modifier
                    .then(if (selectedSetting == "视频源") Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) {
                selectedSetting = "视频源"
            }
            Spacer(Modifier.height(8.dp))
            SettingsMenuItem(
                "TMDB 数据",
                selected = selectedSetting == "TMDB 数据",
                modifier = Modifier
                    .then(if (selectedSetting == "TMDB 数据") Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) {
                selectedSetting = "TMDB 数据"
            }
            Spacer(Modifier.height(8.dp))
            SettingsMenuItem(
                "云端同步",
                selected = selectedSetting == "云端同步",
                modifier = Modifier
                    .then(if (selectedSetting == "云端同步") Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) {
                selectedSetting = "云端同步"
            }
            Spacer(Modifier.height(8.dp))
            SettingsMenuItem(
                HUANGGUO_NAME,
                selected = selectedSetting == HUANGGUO_NAME,
                modifier = Modifier
                    .then(if (selectedSetting == HUANGGUO_NAME) Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) { selectedSetting = HUANGGUO_NAME }
            Spacer(Modifier.height(8.dp))
            SettingsMenuItem(
                "Orbit 插件",
                selected = selectedSetting == "Orbit 插件",
                modifier = Modifier
                    .then(if (selectedSetting == "Orbit 插件") Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) { selectedSetting = "Orbit 插件" }
            Spacer(Modifier.height(8.dp))
            SettingsMenuItem(
                "菜单配置",
                selected = selectedSetting == "菜单配置",
                modifier = Modifier
                    .then(if (selectedSetting == "菜单配置") Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) {
                selectedSetting = "菜单配置"
            }
            Spacer(Modifier.height(8.dp))
            SettingsMenuItem(
                "版本更新",
                selected = selectedSetting == "版本更新",
                showDot = update != null,
                modifier = Modifier
                    .then(if (selectedSetting == "版本更新") Modifier.focusRequester(entryFocusRequester).focusRequester(selectedSettingFocusRequester) else Modifier)
                    .focusProperties { right = detailEntryFocusRequester }
            ) {
                selectedSetting = "版本更新"
            }
        }

        Column(
            Modifier.weight(1f).fillMaxHeight()
                .focusProperties { left = selectedSettingFocusRequester }
        ) {
            if (selectedSetting == HUANGGUO_NAME) {
                HuangguoSettingsPage(repository, detailEntryFocusRequester, selectedSettingFocusRequester)
            } else if (selectedSetting == "Orbit 插件") {
                OrbitSettingsPage(orbitRepository, detailEntryFocusRequester, selectedSettingFocusRequester, onOrbitDisabled)
            } else if (selectedSetting == "菜单配置") {
                MenuConfigurationPage(
                    settings = menuSettings,
                    entryFocusRequester = detailEntryFocusRequester,
                    onSettingsChange = onMenuSettingsChange
                )
            } else if (selectedSetting == "版本更新") {
                AppVersionPage(versionName, versionCode, detailEntryFocusRequester, update, updateChecking, updateCheckFailed)
            } else if (selectedSetting == "云端同步") {
                HubSyncPage(hubSyncEngine, detailEntryFocusRequester, selectedSettingFocusRequester)
            } else if (selectedSetting == "TMDB 数据") {
                TmdbSettingsPage(tmdbSettings, tmdbRepository, detailEntryFocusRequester, hubSyncEngine.credentials.isBound)
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("视频源", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Text("管理视频站点与数据接口", color = ScreenMuted, fontSize = 13.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvActionButton(
                            "导入默认站点",
                            modifier = Modifier.focusRequester(detailEntryFocusRequester),
                            onClick = { loadBundledSources() }
                        )
                        TvActionButton("导入 JSON", onClick = { importDialog = true })
                        TvActionButton("＋ 添加站点", primary = true, onClick = { editing = null; addDialog = true })
                    }
                }
                Spacer(Modifier.height(20.dp))
                if (message != null) {
                    Text(message.orEmpty(), color = AccentGold, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                }
                if (sources.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("还没有视频源", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(8.dp))
                            Text("导入 Flutter 版内置资源站，或添加 / 导入 MacCMS API", color = ScreenMuted, fontSize = 13.sp)
                            Spacer(Modifier.height(18.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TvActionButton(
                                    "导入默认站点",
                                    primary = true,
                                    onClick = { loadBundledSources() }
                                )
                                TvActionButton("添加站点", primary = true, onClick = { editing = null; addDialog = true })
                                TvActionButton("导入 JSON", onClick = { importDialog = true })
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 24.dp)
                    ) {
                        items(sources, key = { it.id }) { source ->
                            SourceRow(
                                source = source,
                                testing = pendingTest == source.id,
                                onEdit = { editing = source; addDialog = true },
                                onToggle = { enabled -> repository.setEnabled(source, enabled); sources = repository.sources() },
                                onDefault = { repository.setDefault(source); sources = repository.sources(); message = "已将 ${source.name} 设为默认视频源" },
                                onTest = {
                                    pendingTest = source.id
                                    message = null
                                    scope.launch {
                                        val outcome = repository.testSource(source)
                                        pendingTest = null
                                        message = outcome.fold(
                                            { latency ->
                                                repository.saveSource(source.copy(lastLatencyMs = latency, lastError = null))
                                                sources = repository.sources()
                                                "${source.name} 连通性正常 · ${latency} ms"
                                            },
                                            { failure -> "${source.name} 测试失败：${failure.message ?: "请求失败"}" }
                                        )
                                    }
                                },
                                onDelete = { repository.deleteSource(source); sources = repository.sources(); message = "已删除 ${source.name}" }
                            )
                        }
                    }
                }
            }
        }
    }

    if (addDialog) SourceEditorDialog(
        initial = editing,
        onDismiss = { addDialog = false },
        onSave = { name, api, detail ->
            val existing = editing
            val source = VideoSource(
                id = existing?.id ?: "source-${System.currentTimeMillis()}",
                name = name.trim(), api = api.trim(), detailUrl = detail.trim(),
                enabled = existing?.enabled ?: true, isAdult = existing?.isAdult ?: false,
                isDefault = existing?.isDefault ?: sources.none { it.isDefault }
            )
            repository.saveSource(source)
            sources = repository.sources()
            addDialog = false
            message = "已保存 ${source.name}"
        }
    )
    if (importDialog) ImportSourcesDialog(
        onDismiss = { importDialog = false },
        onImport = { raw ->
            val result = repository.importConfig(raw)
            if (result.error != null) message = result.error
            else {
                sources = repository.sources()
                message = "已导入 ${result.imported} 个站点${if (result.skipped > 0) "，跳过 ${result.skipped} 个无效配置" else ""}"
            }
            importDialog = false
        }
    )
}

@Composable
private fun HuangguoSettingsPage(
    repository: MacCmsRepository,
    entryFocusRequester: FocusRequester,
    menuFocusRequester: FocusRequester
) {
    val revision by HuangguoCloud.revision.collectAsState()
    val cloud = remember(revision) { repository.huangguo.cloudConfig() }
    var saved by remember { mutableStateOf(repository.huangguo.manualConfig()) }
    var address by remember { mutableStateOf(saved?.baseUrl.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var addressFocused by remember { mutableStateOf(false) }
    var keyFocused by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    PhoneSearchInputSession(addressFocused, address) { address = it }
    PhoneSearchInputSession(keyFocused, key) { key = it }

    fun save() {
        if (busy) return
        busy = true
        message = "正在测试连接…"
        // A blank key keeps the saved one, but only for the same address.
        val effectiveKey = key.ifBlank {
            saved?.takeIf { it.baseUrl == normalizeHuangguoBaseUrl(address) }?.apiKey.orEmpty()
        }
        scope.launch {
            message = try {
                withContext(Dispatchers.IO) { repository.huangguo.verifyAndSave(address, effectiveKey) }
                saved = repository.huangguo.manualConfig()
                address = saved?.baseUrl.orEmpty()
                key = ""
                if (repository.huangguo.cloudConfig() != null) "已保存本机配置；Hub 配置移除后才会生效"
                else "连接成功，左侧“短剧”已改用红果短剧"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                "保存失败：${failure.message ?: "无法连接"}"
            } finally { busy = false }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(HUANGGUO_NAME, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        if (cloud != null) {
            // Managed by Hub: read-only summary like TMDB, no local inputs.
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF151D28)).padding(22.dp)
            ) {
                Text("红果短剧由云端管理", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text("已启用（来自 Hub）：“短剧”使用红果短剧。请在 Cineo Hub 管理页修改地址和密钥。", color = AccentGold, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Text("Hub 地址：${cloud.baseUrl}", color = ScreenMuted, fontSize = 12.sp)
                Text("密钥已由 Hub 下发，本机以 Keystore 加密保存，不回显。", color = ScreenMuted, fontSize = 12.sp)
            }
            message?.let { Text(it, color = AccentGold, fontSize = 12.sp) }
        } else {
            Text(when {
                saved != null -> "已启用：“短剧”使用红果短剧"
                else -> "未配置：“短剧”使用默认视频源"
            }, color = ScreenMuted, fontSize = 13.sp)
            InputBox("接口地址", address, { address = it },
                Modifier.fillMaxWidth().onFocusChanged { addressFocused = it.hasFocus }.focusProperties { left = menuFocusRequester },
                inputFocusRequester = entryFocusRequester, keyboardType = KeyboardType.Uri)
            InputBox(if (saved == null) "密钥" else "密钥（已保存，留空则不修改）", key, { key = it },
                Modifier.fillMaxWidth().onFocusChanged { keyFocused = it.hasFocus }.focusProperties { left = menuFocusRequester },
                obscureText = true)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvActionButton("测试并保存", primary = true, onClick = { save() })
                if (saved != null) TvActionButton("停用并清除", onClick = {
                    if (!busy) {
                        repository.huangguo.clear()
                        saved = null; address = ""; key = ""
                        message = "已停用，“短剧”恢复使用默认视频源"
                    }
                })
            }
            message?.let { Text(it, color = AccentGold, fontSize = 12.sp) }
            Text("本机填写的密钥只加密保存在本电视。已绑定云端同步时，可用手机辅助输入（内容会经过你的同步服务器）。", color = ScreenMuted, fontSize = 11.sp)
        }
    }
}

@Composable
internal fun AppVersionPage(
    versionName: String,
    versionCode: String,
    entryFocusRequester: FocusRequester,
    update: ReleaseUpdate?,
    checking: Boolean,
    failed: Boolean,
    openUrl: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    var openFailed by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var downloadFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Column(Modifier.fillMaxSize().padding(end = 8.dp)) {
        Text("版本更新", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(7.dp))
        Text("查看当前应用版本与更新信息", color = ScreenMuted, fontSize = 13.sp)
        Spacer(Modifier.height(22.dp))
        Column(
            Modifier.fillMaxWidth()
                .testTag("current-version-card")
                .focusRequester(entryFocusRequester)
                .onFocusChanged { focused = it.isFocused }
                .clip(shape)
                .background(Color(0xFF151D28))
                .border( if (focused) 2.dp else 0.dp, if (focused) Color.White else Color.Transparent, shape)
                .focusable()
                .padding(22.dp)
        ) {
            Text("当前版本", color = ScreenMuted, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            Text("v$versionName", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text("构建号 $versionCode", color = ScreenMuted, fontSize = 14.sp)
        }
        Spacer(Modifier.height(18.dp))
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Color(0xFF151D28)).padding(22.dp)
        ) {
            Text("应用更新", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            Text(when { checking -> "正在检查更新…"; failed -> "检查更新失败，请检查网络后重新打开应用"; update != null -> "发现新版本 ${update.version}"; else -> "当前已是最新版本" }, color = AccentGold, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            if (update != null) {
                Text("浏览器将下载正式 APK，下载后打开文件完成安装", color = ScreenMuted, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Text("下载正式 APK", modifier = Modifier.onFocusChanged { downloadFocused = it.isFocused }
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (downloadFocused) Color.White else Color(0xFF26313D))
                    .clickable {
                    openFailed = runCatching { if (openUrl != null) openUrl(update.url) else context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.url))) }.isFailure
                }.padding(horizontal = 16.dp, vertical = 10.dp), color = if (downloadFocused) Color(0xFF172026) else AccentGold, fontSize = 14.sp)
                if (openFailed) Text("无法打开 APK 下载链接，请稍后重试", color = ScreenMuted, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun TmdbSettingsPage(
    settings: TmdbSettingsStore,
    repository: TmdbMetadataRepository,
    entryFocusRequester: FocusRequester,
    cloudManaged: Boolean
) {
    var token by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var configured by remember { mutableStateOf(settings.isConfigured()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var cacheRetentionDays by remember(settings) { mutableIntStateOf(settings.cacheRetentionDays) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().padding(end = 8.dp)) {
        Text("TMDB 数据服务", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(7.dp))
        Text(
            "配置 TMDB API Read Access Token，为剧集详情补充横版封面、评分、简介、主创和分集图片。",
            color = ScreenMuted,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(22.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF151D28)).padding(22.dp)
        ) {
            if (cloudManaged) {
            Text("TMDB 数据由云端管理", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text("绑定期间 TMDB Key 与共享偏好为只读；请在 Cineo Hub 管理页修改。", color = AccentGold, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            Text(if (configured && settings.usesLocalToken()) "云端凭证不可用，当前使用本机保存的 TMDB Token。" else if (configured) "已收到云端 TMDB Key（本机以 Keystore 加密保存，不回显）。" else "云端未配置 TMDB Key，或设置尚未同步成功。", color = ScreenMuted, fontSize = 12.sp)
            Text("TMDB 语言：${settings.cloudSetting("hub.tmdb_language") ?: "zh-CN"} · 包含成人内容：${settings.cloudSetting("hub.include_adult") ?: "false"}", color = ScreenMuted, fontSize = 12.sp)
        } else {
        Text("访问凭证", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            if (!configured && settings.hasUnscopedLegacyToken()) Text("旧版凭证来源无法区分本地与云端，已保留但暂不使用；请重新输入本地 Token。", color = Color(0xFFFFD99A), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                if (configured) "已配置 · Token 使用 Android Keystore 加密保存，不会回显。输入新 Token 可替换现有配置。"
                else "尚未配置。保存前会先连接 TMDB 验证 Token。",
                color = if (configured) AccentGold else ScreenMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InputBox(
                    label = "TMDB API Read Access Token",
                    value = token,
                    onValueChange = { token = it; error = null; message = null },
                    modifier = Modifier.weight(1f),
                    inputFocusRequester = entryFocusRequester,
                    keyboardType = KeyboardType.Password,
                    obscureText = !showToken
                )
                TvActionButton(if (showToken) "隐藏" else "显示", onClick = { showToken = !showToken })
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvActionButton(if (busy) "验证中…" else "验证并保存", primary = true, onClick = {
                    if (busy) return@TvActionButton
                    if (token.isBlank()) {
                        error = "请输入 TMDB API Read Access Token"
                    } else {
                        busy = true
                        message = null
                        error = null
                        scope.launch {
                            try {
                                repository.validateToken(token)
                                withContext(Dispatchers.IO) { settings.saveToken(token) }
                                repository.clearCache()
                                configured = true
                                token = ""
                                message = "TMDB Token 验证成功，配置已保存。"
                            } catch (failure: Exception) {
                                error = failure.message ?: "Token 验证失败，请检查网络和凭证。"
                            } finally {
                                busy = false
                            }
                        }
                    }
                })
                if (configured) TvActionButton("清除配置", destructive = true, onClick = {
                    if (busy) return@TvActionButton
                    try {
                        settings.clearToken()
                        repository.clearCache()
                        configured = false
                        token = ""
                        error = null
                        message = "TMDB 配置已清除，详情页将使用资源站信息。"
                    } catch (_: Exception) { error = "无法清除本地 TMDB 凭证，请重试。" }
                })
            }
            if (busy) {
                Spacer(Modifier.height(14.dp))
                Text("正在验证 TMDB 连接…", color = ScreenMuted, fontSize = 12.sp)
            }
            message?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = AccentGold, fontSize = 12.sp)
            }
            error?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = Color(0xFFFF9C8C), fontSize = 12.sp)
            }
        }
            Spacer(Modifier.height(22.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = .08f)))
            Spacer(Modifier.height(18.dp))
            Text("影片资料和图片缓存", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(7.dp))
            Text(
                "打开详情会刷新缓存访问时间。临时浏览的影片按所选时长保留；播放记录中的影片持续保留。",
                color = ScreenMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
            Spacer(Modifier.height(13.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                listOf(1, 3, 7, 14, 30).forEach { days ->
                    TvActionButton(
                        if (days == 1) "1 天" else "$days 天",
                        selected = cacheRetentionDays == days,
                        onClick = {
                            settings.saveCacheRetentionDays(days)
                            cacheRetentionDays = days
                            scope.launch(Dispatchers.IO) { repository.pruneExpiredCache() }
                            message = "TMDB 缓存保留时长已设为 $days 天。"
                        }
                    )
                }
            }
        }
    }
}

internal fun visibleSyncDetail(status: SyncStatus): String? = when (status.label) {
    "推送部分完成", "推送受阻" -> "部分更改暂未同步，请检查数据后重试。"
    else -> status.detail
}

@Composable
private fun HubSyncPage(
    engine: HubSyncEngine,
    entryFocusRequester: FocusRequester,
    leftFocusRequester: FocusRequester
) {
    val scope = rememberCoroutineScope()
    val credentials = engine.credentials
    var bound by remember { mutableStateOf(engine.bindingReady()) }
    var hubAddress by remember { mutableStateOf(credentials.hubUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_HUB_URL) }
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<SyncStatus?>(null) }
    var pushStatus by remember { mutableStateOf<SyncStatus?>(null) }
    var pullStatus by remember { mutableStateOf<SyncStatus?>(null) }
    var pushProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var intervalSeconds by remember { mutableIntStateOf(engine.progressIntervalSeconds()) }
    var lastSync by remember { mutableLongStateOf(credentials.lastSyncAt) }
    var showRemoveDialog by remember { mutableStateOf(false) }
    var removeNotice by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().padding(end = 8.dp).verticalScroll(rememberScrollState())) {
        Text("云端同步", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(7.dp))
        Text("收藏、观看历史、分集进度与站点会在后台安全同步；Hub 暂不可用时仍可继续本地使用。", color = ScreenMuted, fontSize = 13.sp)
        Spacer(Modifier.height(22.dp))

        if (!bound) {
            if (credentials.isBound) {
                Text("设备需要重新关联。请在 Hub 的设备管理中找到此设备，选择“重新关联”生成 PIN。", color = Color(0xFFFFD99A), fontSize = 12.sp)
                credentials.deviceId?.let { Text("设备 ID：$it", color = ScreenMuted, fontSize = 12.sp) }
                Spacer(Modifier.height(10.dp))
            }
            Text("连接 Cineo Hub", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(12.dp))
            InputBox(
                label = "Hub 地址",
                value = hubAddress,
                onValueChange = { hubAddress = it; credentials.saveHubAddress(it) },
                singleLine = true,
                keyboardType = KeyboardType.Uri
            )
            Spacer(Modifier.height(12.dp))
            Text("输入 Hub 管理页生成的一次性 8 位 PIN", color = ScreenMuted, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            InputBox(
                label = "8 位 PIN",
                value = pin,
                onValueChange = { pin = it.filter(Char::isDigit).take(8) },
                inputFocusRequester = entryFocusRequester,
                keyboardType = KeyboardType.Number,
                obscureText = true
            )
            Spacer(Modifier.height(12.dp))
            TvActionButton(
                if (busy) "正在绑定…" else "绑定并同步",
                primary = true,
                // Keep the active control focusable while the request runs. Removing
                // the focused node makes Compose fall back to the first nav item.
                enabled = pin.length == 8 && hubAddress.startsWith("http"),
                onClick = {
                    if (busy) return@TvActionButton
                    busy = true
                    removeNotice = null
                    scope.launch {
                        try {
                            status = engine.bind(hubAddress, pin)
                            bound = engine.bindingReady()
                            lastSync = credentials.lastSyncAt
                            pin = ""
                        } catch (failure: HubApiException) {
                            val api = failure.failure as? HubFailure.Api
                            status = SyncStatus("绑定失败", api?.let(::hubErrorMessage) ?: "设备绑定失败，请检查 Hub 地址并重试")
                        } catch (failure: Exception) {
                            status = SyncStatus("绑定失败", if (failure.message?.contains("PIN") == true) failure.message else "无法连接 Hub，请检查地址和网络")
                        } finally {
                            busy = false
                        }
                    }
                }
            )
        } else {
            Text("设备已绑定", color = AccentGold, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text("Hub：${credentials.hubUrl.orEmpty()}", color = ScreenMuted, fontSize = 13.sp)
            Text("设备 ID：${credentials.deviceId.orEmpty()}", color = ScreenMuted, fontSize = 12.sp)
            Text("最近同步：${if (lastSync > 0L) HubSyncEngine.formatLocalTime(lastSync) else "尚未同步"}", color = ScreenMuted, fontSize = 12.sp)
            credentials.lastFailure?.let { Text("上次状态：$it", color = Color(0xFFFFAA98), fontSize = 12.sp) }
            Spacer(Modifier.height(14.dp))
            Text("进度推送间隔（仅保存在本机）", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(7.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(5, 10, 15, 30, 60).forEach { seconds ->
                    TvActionButton("${seconds}秒", selected = intervalSeconds == seconds, onClick = {
                        engine.setProgressIntervalSeconds(seconds)
                        intervalSeconds = seconds
                    })
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("推送全部时按更新时间处理同步冲突。", color = ScreenMuted, fontSize = 12.sp)
            pushProgress?.takeIf { it.second > 0 }?.let {
                Text("已处理 ${it.first}/${it.second}", color = AccentGold, fontSize = 12.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvActionButton(if (busy) "推送中…" else "推送全部", primary = true,
                    modifier = Modifier.focusRequester(entryFocusRequester)
                        .focusProperties { left = leftFocusRequester }, onClick = {
                        if (busy) return@TvActionButton
                        busy = true
                        pushProgress = 0 to 0
                        scope.launch {
                            pushStatus = engine.pushAll(onProgress = { done, total -> pushProgress = done to total })
                            busy = false
                        }
                    })
                TvActionButton(if (busy) "处理中…" else "立即拉取",
                    modifier = Modifier.focusProperties { left = entryFocusRequester }, onClick = {
                    if (busy) return@TvActionButton
                    busy = true
                    scope.launch {
                        pullStatus = engine.pullAndApply(SyncTrigger.MANUAL_PULL)
                        lastSync = credentials.lastSyncAt
                        busy = false
                    }
                })
                TvActionButton(if (busy) "处理中…" else "推送并拉取", onClick = {
                    if (busy) return@TvActionButton
                    busy = true
                    scope.launch {
                        status = engine.syncNow()
                        lastSync = credentials.lastSyncAt
                        busy = false
                    }
                })
                TvActionButton("解除绑定", destructive = true, onClick = {
                    if (!busy) showRemoveDialog = true
                })
            }
            listOfNotNull(pushStatus, pullStatus, status).forEach { actionStatus ->
                Text("${actionStatus.label} · ${HubSyncEngine.formatLocalTime(actionStatus.at)}${visibleSyncDetail(actionStatus)?.let { "：$it" }.orEmpty()}", color = if (actionStatus.label.contains("失败")) Color(0xFFFFAA98) else AccentGold, fontSize = 12.sp)
            }
        }

        status?.let {
            Spacer(Modifier.height(14.dp))
            Text(it.label, color = if (it.label in setOf("已同步", "已绑定")) AccentGold else Color(0xFFFFAA98), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            visibleSyncDetail(it)?.let { detail -> Text(detail, color = ScreenMuted, fontSize = 12.sp) }
        }
        removeNotice?.let { Text(it, color = AccentGold, fontSize = 12.sp) }
        Spacer(Modifier.height(12.dp))
        Text("PIN 仅用于一次绑定，设备凭证由 Android Keystore 加密保护。", color = ScreenMuted, fontSize = 11.sp)
    }

    if (showRemoveDialog) {
        Dialog(onDismissRequest = { showRemoveDialog = false }) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF151D28)).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("从本机移除 Hub 绑定？", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("当前 API 契约没有 TV 自助撤销端点。此操作只清除本机凭证并保留本地历史、收藏与进度；请在 Hub 管理页另行撤销此设备。", color = ScreenMuted, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvActionButton("取消", onClick = { showRemoveDialog = false })
                    TvActionButton("从本机移除", destructive = true, onClick = {
                        showRemoveDialog = false
                        busy = true
                        scope.launch {
                            try {
                                engine.removeLocalBinding()
                                bound = false
                                lastSync = 0L
                                removeNotice = "已移除本机绑定；请在 Hub 管理页撤销服务端设备。"
                            } finally { busy = false }
                        }
                    })
                }
            }
        }
    }

}

private fun hubErrorMessage(failure: HubFailure.Api): String = when (failure.code) {
    40001 -> "PIN 无效、已过期或已使用，请生成新的 PIN。"
    40100, 40101 -> "Hub 未接受此设备凭证，请重新检查 PIN。"
    40300 -> "此操作没有权限。"
    42900 -> "请求过于频繁，请稍后再试。"
    42901 -> "已被暂时锁定，请 ${retryMinutes(failure.retryAfterSeconds ?: 60)} 分钟后重试。"
    50000 -> "Hub 暂时发生错误，请稍后重试。"
    else -> "Hub 请求失败（${failure.code}）。"
}

@Composable
private fun MenuConfigurationPage(
    settings: NavigationMenuSettings,
    entryFocusRequester: FocusRequester,
    onSettingsChange: (NavigationMenuSettings) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text("菜单配置", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text("控制左侧主菜单的显示状态和排列顺序", color = ScreenMuted, fontSize = 13.sp)
            }
            TvActionButton("恢复默认", modifier = Modifier.focusRequester(entryFocusRequester), onClick = {
                onSettingsChange(NavigationMenuPreferences.defaults())
            })
        }
        Spacer(Modifier.height(22.dp))
        Text("主菜单项目", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            items(settings.order, key = { it }) { label ->
                val index = settings.order.indexOf(label)
                MenuConfigurationRow(
                    label = label,
                    visible = label in settings.visibleItems,
                    fixed = label == NavigationMenuPreferences.HOME_ITEM,
                    canMoveUp = index > 0,
                    canMoveDown = index < settings.order.lastIndex,
                    onToggle = {
                        val visibleItems = if (label in settings.visibleItems) {
                            settings.visibleItems - label
                        } else {
                            settings.visibleItems + label
                        }
                        onSettingsChange(settings.copy(visibleItems = visibleItems))
                    },
                    onMove = { direction ->
                        val targetIndex = index + direction
                        if (targetIndex in settings.order.indices) {
                            val reordered = settings.order.toMutableList()
                            val movedItem = reordered.removeAt(index)
                            reordered.add(targetIndex, movedItem)
                            onSettingsChange(settings.copy(order = reordered))
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun MenuConfigurationRow(
    label: String,
    visible: Boolean,
    fixed: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onToggle: () -> Unit,
    onMove: (Int) -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0xFF151D28))
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(3.dp))
            Text(
                if (fixed) "主页始终显示" else if (visible) "显示在左侧菜单" else "已从左侧菜单隐藏",
                color = ScreenMuted,
                fontSize = 10.sp
            )
        }
        if (fixed) {
            SettingsControlButton("固定显示", enabled = false, onClick = {})
        } else {
            SettingsControlButton(if (visible) "隐藏" else "显示", selected = !visible, onClick = onToggle)
        }
        SettingsControlButton("↑ 上移", enabled = canMoveUp, onClick = { onMove(-1) })
        SettingsControlButton("↓ 下移", enabled = canMoveDown, onClick = { onMove(1) })
    }
}

@Composable
private fun SettingsControlButton(
    label: String,
    enabled: Boolean = true,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(
                when {
                    focused -> Color(0xFFE7EBE7)
                    !enabled -> Color(0xFF1C242E)
                    selected -> Color(0xFF594A30)
                    else -> Color(0xFF27313D)
                }
            )
            .border(
                if (focused) 2.dp else if (enabled) 1.dp else 0.dp,
                if (focused) Color.White else Color.White.copy(alpha = .10f),
                shape
            )
            .then(if (enabled) Modifier.clickable(onClick = onClick).focusable() else Modifier)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = when {
                focused -> Color(0xFF172026)
                !enabled -> ScreenMuted.copy(alpha = .55f)
                else -> Color.White
            },
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
internal fun SettingsMenuItem(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    showDot: Boolean = false,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier.fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(
                when {
                    focused -> Color(0xFFE7EBE7)
                    selected -> Color(0xFF26313D)
                    else -> Color.Transparent
                }
            )
            .border(
                if (focused) 2.dp else if (selected) 1.dp else 0.dp,
                if (focused) Color.White else Color.White.copy(alpha = .12f),
                shape
            )
            .clickable(onClick = onClick)
            .focusable()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            color = if (focused) Color(0xFF172026) else if (selected) AccentGold else Color.White,
            fontSize = 14.sp,
            fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Medium
        )
        if (showDot) { Spacer(Modifier.width(8.dp)); Box(Modifier.testTag("update-dot").size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color(0xFFFF4545))) }
    }
}

@Composable
private fun SourceRow(
    source: VideoSource,
    testing: Boolean,
    onEdit: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDefault: () -> Unit,
    onTest: () -> Unit,
    onDelete: () -> Unit
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF151D28)).padding(horizontal = 18.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text(source.name, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    if (source.isDefault) Text("默认", color = AccentGold, fontSize = 11.sp)
                    if (!source.enabled) Text("已停用", color = ScreenMuted, fontSize = 11.sp)
                }
                Spacer(Modifier.height(5.dp))
                Text(source.api, color = ScreenMuted, fontSize = 11.sp, maxLines = 1)
            }
            TvActionButton(if (source.enabled) "已启用" else "已停用", selected = source.enabled) { onToggle(!source.enabled) }
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvActionButton(if (source.isDefault) "默认站点" else "设为默认", selected = source.isDefault, onClick = onDefault)
            TvActionButton(if (testing) "测试中…" else "测试连通", onClick = onTest)
            TvActionButton("编辑", onClick = onEdit)
            TvActionButton("删除", destructive = true, onClick = onDelete)
            if (source.lastLatencyMs != null) Text("上次 ${source.lastLatencyMs} ms", Modifier.align(Alignment.CenterVertically).padding(start = 6.dp), color = ScreenMuted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun SourceEditorDialog(initial: VideoSource?, onDismiss: () -> Unit, onSave: (String, String, String) -> Unit) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var api by remember(initial?.id) { mutableStateOf(initial?.api.orEmpty()) }
    var detail by remember(initial?.id) { mutableStateOf(initial?.detailUrl.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(720.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF18212D)).padding(28.dp)) {
            Text(if (initial == null) "添加视频源" else "编辑视频源", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("支持 MacCMS / 苹果 CMS 兼容的 JSON API 地址", color = ScreenMuted, fontSize = 12.sp)
            Spacer(Modifier.height(18.dp))
            InputBox("站点名称", name, { name = it })
            Spacer(Modifier.height(12.dp))
            InputBox("API 地址", api, { api = it }, keyboardType = KeyboardType.Uri)
            Spacer(Modifier.height(12.dp))
            InputBox("站点主页（可选）", detail, { detail = it }, keyboardType = KeyboardType.Uri)
            if (error != null) {
                Spacer(Modifier.height(10.dp))
                Text(error.orEmpty(), color = Color(0xFFFF9C8C), fontSize = 12.sp)
            }
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TvActionButton("取消", onClick = onDismiss)
                Spacer(Modifier.width(10.dp))
                TvActionButton("保存", primary = true) {
                    val uri = runCatching { android.net.Uri.parse(api.trim()) }.getOrNull()
                    if (name.isBlank()) error = "请输入站点名称"
                    else if (uri?.host.isNullOrBlank() || (uri?.scheme?.lowercase() !in listOf("http", "https"))) error = "请输入有效的 HTTP(S) API 地址"
                    else onSave(name, api, detail)
                }
            }
        }
    }
}

@Composable
private fun ImportSourcesDialog(onDismiss: () -> Unit, onImport: (String) -> Unit) {
    var raw by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(780.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF18212D)).padding(28.dp)) {
            Text("导入 MacCMS 配置", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("粘贴包含 api_site 的 JSON。站点会保存在本机，不会自动访问，测试或搜索时才会请求。", color = ScreenMuted, fontSize = 12.sp)
            Spacer(Modifier.height(16.dp))
            InputBox("JSON 配置", raw, { raw = it }, singleLine = false, minLines = 8, keyboardType = KeyboardType.Text)
            if (error != null) {
                Spacer(Modifier.height(10.dp))
                Text(error.orEmpty(), color = Color(0xFFFF9C8C), fontSize = 12.sp)
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TvActionButton("取消", onClick = onDismiss)
                Spacer(Modifier.width(10.dp))
                TvActionButton("导入配置", primary = true) {
                    if (raw.isBlank()) error = "请粘贴 JSON 配置" else onImport(raw)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RemoteVideoDetailScreen(
    repository: MacCmsRepository,
    tmdbRepository: TmdbMetadataRepository,
    hubSyncEngine: HubSyncEngine,
    entryFocusRequester: FocusRequester,
    initial: RemoteVideo,
    onPlay: (RemoteVideo, PlaybackLine, PlaybackEpisode, FocusRequester) -> Unit
) {
    var detail by remember(initial.id) { mutableStateOf<RemoteVideoDetail?>(null) }
    var loading by remember(initial.id) { mutableStateOf(true) }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }
    val tmdbConfiguration by tmdbRepository.configurationRevision.collectAsState()
    var tmdbDetails by remember(initial.id, tmdbConfiguration) { mutableStateOf<TmdbTvMetadata?>(null) }
    var tmdbLoading by remember(initial.id, tmdbConfiguration) { mutableStateOf(false) }
    var tmdbError by remember(initial.id, tmdbConfiguration) { mutableStateOf<String?>(null) }
    var lineIndex by remember(initial.id) { mutableIntStateOf(0) }
    // True once the viewer picks a season or line; the play button then follows that choice.
    var seasonChosen by remember(initial.id) { mutableStateOf(false) }
    var favorite by remember(initial.id) { mutableStateOf(repository.isFavorite(initial.id)) }
    var showAllEpisodes by remember(initial.id) { mutableStateOf(false) }
    var episodesDescending by remember(initial.id) { mutableStateOf(false) }
    val firstAllEpisodeFocusRequester = remember(initial.id) { FocusRequester() }
    val selectedLineFocusRequester = remember(initial.id) { FocusRequester() }
    val viewAllEpisodesFocusRequester = remember(initial.id) { FocusRequester() }
    val firstPreviewEpisodeFocusRequester = remember(initial.id) { FocusRequester() }
    val detailListState = rememberLazyListState()
    val preserveDetailTopOnEntry = remember { mutableStateOf(true) }
    val platformBringIntoViewSpec = LocalBringIntoViewSpec.current
    val detailBringIntoViewSpec = remember(platformBringIntoViewSpec, preserveDetailTopOnEntry) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                if (preserveDetailTopOnEntry.value) {
                    MinimalFocusBringIntoViewSpec.calculateScrollDistance(offset, size, containerSize)
                } else {
                    platformBringIntoViewSpec.calculateScrollDistance(offset, size, containerSize)
                }
        }
    }
    var showSources by remember(initial.id) { mutableStateOf(false) }
    val detailScope = rememberCoroutineScope()

    fun returnToDetailTop() {
        preserveDetailTopOnEntry.value = true
        detailScope.launch {
            if (preserveDetailTopOnEntry.value) detailListState.scrollToItem(0)
        }
    }

    fun heroActionFocusModifier(): Modifier = Modifier
        .onFocusChanged { if (it.isFocused) returnToDetailTop() }
        .onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown &&
                detail?.lines?.firstOrNull() != null
            ) {
                preserveDetailTopOnEntry.value = false
                detailScope.launch {
                    detailListState.scrollToItem(1)
                    withFrameNanos { }
                    runCatching { selectedLineFocusRequester.requestFocus() }
                }
                true
            } else false
        }
    LaunchedEffect(initial.id) {
        preserveDetailTopOnEntry.value = true
        detailListState.scrollToItem(0)
        runCatching { entryFocusRequester.requestFocus() }
        try {
            detail = repository.detail(initial)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "影片详情加载失败"
        } finally {
            loading = false
        }
    }
    LaunchedEffect(initial.id, tmdbRepository, tmdbConfiguration) {
        tmdbLoading = true
        tmdbError = null
        try {
            tmdbDetails = tmdbRepository.cachedDetails(initial)
            tmdbDetails = tmdbRepository.loadDetails(initial)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            tmdbDetails = null
            tmdbError = "TMDB 信息加载失败，暂时显示资源站信息。"
        } finally {
            tmdbLoading = false
        }
    }
    LaunchedEffect(tmdbDetails, tmdbRepository, tmdbConfiguration) {
        // Keep stills and portraits available even when their lazy rows were never opened.
        tmdbDetails?.artworkUrls()?.chunked(4)?.forEach { batch ->
            coroutineScope {
                batch.forEach { url -> launch { tmdbArtworkBytes(url, tmdbRepository) } }
            }
        }
    }
    val video = detail?.video ?: initial
    val lines = detail?.lines.orEmpty()
    val selectedLine = lines.getOrNull(lineIndex.coerceIn(0, (lines.size - 1).coerceAtLeast(0)))
    var seasonLoading by remember(initial.id) { mutableStateOf(false) }
    // A 红果 season chosen before its episodes arrive loads them in the background; the page stays usable.
    LaunchedEffect(initial.id, selectedLine?.name, selectedLine?.seriesId) {
        val line = selectedLine ?: return@LaunchedEffect
        if (line.episodes.isNotEmpty() || line.seriesId == null) return@LaunchedEffect
        val current = detail ?: return@LaunchedEffect
        seasonLoading = true
        try {
            val filled = repository.fillLine(current.video, line)
            detail = detail?.let { loaded ->
                loaded.copy(lines = loaded.lines.map { if (it.name == line.name && it.seriesId == line.seriesId) filled else it })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "这一季的剧集加载失败"
        } finally {
            seasonLoading = false
        }
    }
    val displayTitle = tmdbDetails?.title?.takeIf(String::isNotBlank) ?: video.title
    val requestedSeason = Regex("(?i)(?:第\\s*(\\d+)\\s*季|S(\\d{1,2})(?:\\b|$))")
        .find(video.title)?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }
    val tmdbSeason = if (requestedSeason != null) tmdbDetails?.seasons?.firstOrNull { it.number == requestedSeason }
        else tmdbDetails?.seasons?.firstOrNull()
    val description = tmdbSeason?.let { it.overview }?.takeIf(String::isNotBlank)
        ?: tmdbDetails?.overview?.takeIf(String::isNotBlank)
        ?: video.description
    val displayYear = tmdbDetails?.year?.takeIf(String::isNotBlank) ?: video.year
    val displayRating = tmdbDetails?.rating?.takeIf { it > 0.0 }?.let { String.format("%.1f", it) }
        ?: video.rating
    val watchRecord = repository.watchRecord(video)
    // A 红果 season keeps its own record; the chosen season resumes from that one.
    val seasonRecord = selectedLine?.takeIf { it.seriesId != null }
        ?.let { line -> repository.watchRecord(huangguoSeasonVideo(video, line)) }
    val resumeTarget = watchRecord?.let { record ->
        if (record.episode.url.isBlank()) {
            resolveSyncedEpisode(record, RemoteVideoDetail(video, lines))
        } else {
            lines.firstNotNullOfOrNull { line ->
                matchingHistoryEpisode(record, line.episodes)?.let { episode -> line to episode }
            }
        }
    }
    val episodeRowState = rememberLazyListState()
    // Position of the last watched episode in the chosen line, or null when this line has no matching record.
    val watchedEpisodeIndex: Int? = (seasonRecord ?: watchRecord)?.let { record ->
        selectedLine?.episodes?.let { episodes ->
            matchingHistoryEpisode(record, episodes)?.let { remembered -> episodes.indexOf(remembered) }
        }
    }?.takeIf { it >= 0 }
    val rememberedEpisodeIndex = watchedEpisodeIndex ?: 0
    val watchedEpisodeUrl: String? = watchedEpisodeIndex?.let { selectedLine?.episodes?.getOrNull(it)?.url }
    var episodeEntryIndex by remember(initial.id) { mutableIntStateOf(0) }
    LaunchedEffect(initial.id, selectedLine, rememberedEpisodeIndex) {
        episodeEntryIndex = rememberedEpisodeIndex
        episodeRowState.scrollToItem(rememberedEpisodeIndex)
    }
    val episodePoster = tmdbDetails?.posterUrl?.takeIf(String::isNotBlank) ?: video.posterUrl
    val heroArtworkUrl = tmdbDetails?.backdropUrl?.takeIf(String::isNotBlank) ?: video.posterUrl
    var heroArtwork by remember(heroArtworkUrl, tmdbConfiguration) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(heroArtworkUrl, video.posterUrl, tmdbConfiguration) {
        heroArtwork = loadArtwork(heroArtworkUrl, tmdbRepository) ?: loadArtwork(video.posterUrl)
    }

    if (showSources) {
        PlaybackSourcesDialog(repository, initial, video, onDismiss = { showSources = false }) { resolved ->
            detail = resolved
            lineIndex = 0
            seasonChosen = false
            error = null
            showSources = false
        }
    }

    CompositionLocalProvider(LocalBringIntoViewSpec provides detailBringIntoViewSpec) {
        LazyColumn(
            state = detailListState,
            modifier = Modifier.fillMaxSize().background(ScreenInk).onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    (event.key == Key.DirectionUp || event.key == Key.DirectionDown)
                ) {
                    preserveDetailTopOnEntry.value = false
                }
                false
            },
            contentPadding = PaddingValues(bottom = 34.dp)
        ) {
        item {
            Box(Modifier.fillMaxWidth().height(420.dp).clipToBounds()) {
                val artwork = heroArtwork
                if (artwork != null) {
                    val portraitArtwork = artwork.height > artwork.width
                    Image(
                        artwork,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        alignment = if (portraitArtwork) androidx.compose.ui.BiasAlignment(0f, -.5f) else Alignment.Center,
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF334354), ScreenInk))))
                }
                Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(colorStops = arrayOf(
                    0f to ScreenInk.copy(alpha = .88f),
                    .34f to ScreenInk.copy(alpha = .82f),
                    .56f to ScreenInk.copy(alpha = .44f),
                    .76f to Color.Transparent,
                    1f to Color.Transparent
                ))))
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(colorStops = arrayOf(
                    0f to ScreenInk.copy(alpha = .22f),
                    .52f to Color.Transparent,
                    .73f to ScreenInk.copy(alpha = .30f),
                    .90f to ScreenInk.copy(alpha = .82f),
                    1f to ScreenInk
                ))))
                Row(
                    Modifier.align(Alignment.CenterStart).padding(start = 108.dp, end = 40.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RemoteArtwork(
                        episodePoster, displayTitle,
                        Modifier.width(132.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)),
                        fallbackUrl = video.posterUrl
                    )
                    Column(Modifier.widthIn(max = 660.dp).weight(1f, fill = false)) {
                        Text(displayTitle, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                        if (tmdbDetails?.originalTitle?.isNotBlank() == true && tmdbDetails?.originalTitle != displayTitle) {
                            Spacer(Modifier.height(5.dp))
                            Text(tmdbDetails!!.originalTitle, color = ScreenMuted, fontSize = 13.sp, maxLines = 1)
                        }
                        Spacer(Modifier.height(10.dp))
                        val metadata = buildList {
                            if (displayYear.isNotBlank()) add(displayYear)
                            if (tmdbDetails?.genres.isNullOrEmpty() && video.category.isNotBlank()) add(video.category)
                            if (validCoverRating(displayRating)) add("★ $displayRating")
                            tmdbDetails?.runtimeMinutes?.takeIf { it > 0 }?.let { add(if (tmdbDetails?.isMovie == true) "$it 分钟" else "$it 分钟/集") }
                            if (tmdbDetails?.genres?.isNotEmpty() == true) add(tmdbDetails!!.genres.joinToString(" / "))
                        }.joinToString("　·　")
                        Text(metadata, color = AccentGold, fontSize = 13.sp, maxLines = 2)
                        Spacer(Modifier.height(8.dp))
                        Text("播放来源：${video.sourceName}", color = ScreenMuted, fontSize = 12.sp, maxLines = 1)
                        Spacer(Modifier.height(18.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            val firstEpisode = selectedLine?.episodes?.firstOrNull()
                            val continueTarget = resumeTarget ?: watchRecord?.takeIf { it.episode.url.isNotBlank() }?.let { record ->
                                PlaybackLine(
                                    record.lineName, listOf(record.episode),
                                    seriesId = record.video.remoteId.takeIf { record.video.sourceId == HUANGGUO_SOURCE_ID },
                                ) to record.episode
                            }
                            // A chosen season plays inside itself: its own history, else its first episode.
                            // Without a choice, the history from any season still resumes as before.
                            val chosenResume = if (seasonChosen && selectedLine != null) {
                                seasonRecord?.let { matchingHistoryEpisode(it, selectedLine.episodes) }
                            } else null
                            val playTarget: Pair<PlaybackLine, PlaybackEpisode>? = when {
                                seasonChosen && selectedLine != null -> (chosenResume ?: firstEpisode)?.let { selectedLine to it }
                                watchRecord != null && continueTarget != null -> continueTarget
                                else -> firstEpisode?.let { selectedLine to it }
                            }
                            TvActionButton(
                                if (playTarget != null && (if (seasonChosen) chosenResume != null else watchRecord != null)) "▶  继续播放" else "▶  播放",
                                primary = true,
                                modifier = heroActionFocusModifier().focusRequester(entryFocusRequester)
                            ) {
                                playTarget?.let { (line, episode) -> onPlay(video, line, episode, entryFocusRequester) }
                            }
                            TvActionButton(
                                if (favorite) "✓ 已收藏" else "＋ 加入收藏",
                                selected = favorite,
                                modifier = heroActionFocusModifier()
                            ) {
                                favorite = !favorite
                                repository.setFavorite(video, favorite)
                                hubSyncEngine.scheduleFavoritePush(repository.favoriteSyncKey(video).orEmpty())
                            }
                        }
                        if (tmdbLoading) {
                            Spacer(Modifier.height(8.dp))
                            Text("正在补充 TMDB 信息…", color = ScreenMuted, fontSize = 11.sp)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(start = 108.dp, end = 40.dp)) {
                Spacer(Modifier.height(26.dp))
                Text("简介", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text(description.ifBlank { "该站点没有提供影片简介。" }, color = ScreenMuted, fontSize = 14.sp, lineHeight = 22.sp, maxLines = 5)
                Spacer(Modifier.height(18.dp))
                tmdbError?.let { Text(it, color = ScreenMuted, fontSize = 12.sp) }
                if (loading) Text("正在加载详情和播放线路…", color = ScreenMuted, fontSize = 13.sp)
                if (error != null) Text("详情加载失败：${error.orEmpty()}", color = Color(0xFFFF9C8C), fontSize = 12.sp)
                if (lines.isEmpty() && !loading && error == null) Text("站点未提供可播放的选集", color = ScreenMuted, fontSize = 13.sp)
            }
        }
        // Reserve the season and episode area while details load, so the page can scroll now
        // instead of waiting for every season request to finish.
        if (loading && lines.isEmpty() && error == null) {
            item {
                Column(Modifier.fillMaxWidth().height(320.dp).padding(start = 108.dp, end = 40.dp)) {
                    Text("播放来源", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text("正在加载季和剧集…", color = ScreenMuted, fontSize = 13.sp)
                }
            }
        }
        if (lines.isNotEmpty()) {
            item {
                Column(Modifier.fillMaxWidth().padding(start = 108.dp, end = 40.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("播放来源", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(16.dp))
                        TvActionButton("${video.sourceName}  ⇄  切换资源站") { showSources = true }
                    }
                    Spacer(Modifier.height(12.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        // 红果短剧 lists one line per season, so the line switch doubles as the season switch.
                        itemsIndexed(lines.take(if (video.sourceId == HUANGGUO_SOURCE_ID) lines.size else 1)) { index, line ->
                            TvActionButton(
                                line.name,
                                selected = lineIndex == index,
                                modifier = Modifier
                                    .then(if (lineIndex == index) Modifier.focusRequester(selectedLineFocusRequester) else Modifier)
                                    .focusProperties {
                                        if (selectedLine?.episodes?.isNotEmpty() == true) {
                                            down = viewAllEpisodesFocusRequester
                                        }
                                    }
                            ) { lineIndex = index; seasonChosen = true }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("剧集", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(14.dp))
                        val episodeCount = selectedLine?.episodes?.size ?: 0
                        val watchedLabel = watchedEpisodeIndex?.let { index ->
                            selectedLine?.episodes?.getOrNull(index)?.let { episode ->
                                "已看到第 ${episodeNumber(episode.title) ?: (index + 1)} 集 · 共 $episodeCount 集"
                            }
                        }
                        Text(
                            when {
                                seasonLoading -> "加载中…"
                                watchedLabel != null -> watchedLabel
                                else -> "$episodeCount 集"
                            },
                            color = if (watchedLabel != null) AccentGold else ScreenMuted,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.weight(1f))
                        if ((selectedLine?.episodes?.size ?: 0) > 0) {
                            TvActionButton(
                                "查看全部  ›",
                                modifier = Modifier
                                    .focusRequester(viewAllEpisodesFocusRequester)
                                    .focusProperties {
                                        up = selectedLineFocusRequester
                                        down = firstPreviewEpisodeFocusRequester
                                    }
                            ) { showAllEpisodes = true }
                        }
                        if (tmdbLoading) {
                            Spacer(Modifier.width(12.dp))
                            Text("正在加载分集图片…", color = ScreenMuted, fontSize = 11.sp)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
            selectedLine?.let { line ->
                item {
                    Box(Modifier.fillMaxWidth().padding(start = 108.dp, end = 40.dp)) {
                        LazyRow(state = episodeRowState, horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 4.dp)) {
                            itemsIndexed(line.episodes, key = { _, episode -> episode.url }) { index, episode ->
                                val episodeFocusRequester = remember(episode.url) { FocusRequester() }
                                val sourceEpisodeNumber = episodeNumber(episode.title) ?: index + 1
                                val tmdbEpisode = tmdbSeason?.episodes?.firstOrNull { it.number == sourceEpisodeNumber }
                                EpisodeArtworkCard(
                                    episode = episode,
                                    number = sourceEpisodeNumber,
                                    title = tmdbEpisode?.name?.takeIf(String::isNotBlank) ?: episode.title,
                                    imageUrl = tmdbEpisode?.stillUrl?.takeIf(String::isNotBlank)
                                        ?: tmdbSeason?.posterUrl?.takeIf(String::isNotBlank)
                                        ?: tmdbDetails?.posterUrl?.takeIf(String::isNotBlank)
                                        ?: video.posterUrl,
                                    watched = episode.url == watchedEpisodeUrl,
                                    modifier = Modifier.width(224.dp)
                                        .onFocusChanged { if (it.isFocused) episodeEntryIndex = index }
                                        .focusRequester(episodeFocusRequester).then(
                                        if (index == episodeEntryIndex) {
                                            Modifier.focusRequester(firstPreviewEpisodeFocusRequester)
                                                .focusProperties { up = viewAllEpisodesFocusRequester }
                                        } else Modifier
                                    ),
                                    onClick = { onPlay(video, line, episode, episodeFocusRequester) }
                                )
                            }
                        }
                    }
                }
            }
        }
        tmdbDetails?.let { metadata ->
            if (metadata.directors.isNotEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(start = 108.dp, end = 40.dp)) {
                        Spacer(Modifier.height(28.dp)); TmdbPeopleSection("导演", metadata.directors)
                    }
                }
            }
            if (metadata.cast.isNotEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(start = 108.dp, end = 40.dp)) {
                        Spacer(Modifier.height(28.dp)); TmdbPeopleSection("演员", metadata.cast)
                    }
                }
            }
        }
    }
    }

    if (showAllEpisodes) {
        val line = selectedLine
        if (line != null) {
            val orderedEpisodes = if (episodesDescending) line.episodes.asReversed() else line.episodes
            LaunchedEffect(showAllEpisodes, orderedEpisodes.size) {
                if (showAllEpisodes && orderedEpisodes.isNotEmpty()) {
                    runCatching { firstAllEpisodeFocusRequester.requestFocus() }
                }
            }
            Dialog(
                onDismissRequest = { showAllEpisodes = false },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Column(Modifier.fillMaxSize().background(ScreenInk).padding(horizontal = 34.dp, vertical = 24.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TvActionButton("‹ 返回") { showAllEpisodes = false }
                        Spacer(Modifier.width(18.dp))
                        Column(Modifier.weight(1f)) {
                            Text("${tmdbSeason?.name?.takeIf(String::isNotBlank) ?: "第 ${tmdbSeason?.number ?: requestedSeason ?: 1} 季"} · 全部剧集", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(3.dp))
                            Text("${line.episodes.size} 集　·　${line.name}", color = ScreenMuted, fontSize = 12.sp)
                        }
                        TvActionButton(if (episodesDescending) "↑ 倒序" else "↓ 正序", selected = episodesDescending) {
                            episodesDescending = !episodesDescending
                        }
                    }
                    Spacer(Modifier.height(22.dp))
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(224.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        contentPadding = PaddingValues(bottom = 26.dp)
                    ) {
                        itemsIndexed(orderedEpisodes, key = { _, episode -> episode.url }) { index, episode ->
                            val sourceEpisodeNumber = episodeNumber(episode.title) ?: (if (episodesDescending) line.episodes.size - index else index + 1)
                            val tmdbEpisode = tmdbSeason?.episodes?.firstOrNull { it.number == sourceEpisodeNumber }
                            EpisodeArtworkCard(
                                episode = episode,
                                number = sourceEpisodeNumber,
                                title = tmdbEpisode?.name?.takeIf(String::isNotBlank) ?: episode.title,
                                imageUrl = tmdbEpisode?.stillUrl?.takeIf(String::isNotBlank)
                                    ?: tmdbSeason?.posterUrl?.takeIf(String::isNotBlank)
                                    ?: tmdbDetails?.posterUrl?.takeIf(String::isNotBlank)
                                    ?: video.posterUrl,
                                watched = episode.url == watchedEpisodeUrl,
                                modifier = Modifier.fillMaxWidth().focusRequester(remember(episode.url) { FocusRequester() }).then(
                                    if (index == 0) Modifier.focusRequester(firstAllEpisodeFocusRequester) else Modifier
                                ),
                                onClick = { showAllEpisodes = false; onPlay(video, line, episode, viewAllEpisodesFocusRequester) }
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun episodeNumber(title: String): Int? {
    val match = Regex("(?i)(?:第\\s*0*(\\d+)\\s*集|(?:EP?|E)\\s*0*(\\d+)|S\\d+E\\s*0*(\\d+))").find(title)
    return match?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }
}

@Composable
private fun EpisodeArtworkCard(
    episode: PlaybackEpisode,
    number: Int,
    title: String,
    imageUrl: String,
    watched: Boolean = false,
    modifier: Modifier = Modifier.width(224.dp),
    onClick: () -> Unit
) {
    var focused by remember(episode.url) { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier.onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(if (focused) Color(0xFF263547) else Color(0xFF151D28))
            .border(
                width = when {
                    focused -> 3.dp
                    watched -> 2.dp
                    else -> 1.dp
                },
                color = when {
                    focused || watched -> AccentGold
                    else -> Color.White.copy(alpha = .08f)
                },
                shape = shape
            )
            .clickable(onClick = onClick).focusable()
            .padding(4.dp)
    ) {
        Box(Modifier.fillMaxWidth().height(126.dp).clip(RoundedCornerShape(6.dp))) {
            RemoteArtwork(imageUrl, title.ifBlank { episode.title }, Modifier.fillMaxSize())
            Text(
                "第 $number 集",
                Modifier.align(Alignment.BottomStart).padding(7.dp)
                    .clip(RoundedCornerShape(4.dp)).background(Color(0xCC090D13))
                    .padding(horizontal = 7.dp, vertical = 4.dp),
                color = Color.White,
                fontSize = 10.sp
            )
            if (watched && !focused) {
                Text(
                    "已看到",
                    Modifier.align(Alignment.TopEnd).padding(7.dp)
                        .clip(RoundedCornerShape(4.dp)).background(AccentGold)
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                    color = Color(0xFF172026),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            if (focused) {
                Text(
                    "正在选择",
                    Modifier.align(Alignment.TopEnd).padding(7.dp)
                        .clip(RoundedCornerShape(4.dp)).background(AccentGold)
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                    color = Color(0xFF172026),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            title.ifBlank { episode.title },
            Modifier.padding(horizontal = 5.dp),
            color = if (focused) AccentGold else Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun TmdbPeopleSection(title: String, people: List<TmdbPerson>) {
    Column {
        Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            itemsIndexed(people) { _, person ->
                Column(Modifier.width(116.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    RemoteArtwork(
                        person.profileUrl,
                        person.name,
                        Modifier.size(84.dp).clip(RoundedCornerShape(42.dp))
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(person.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    if (person.role.isNotBlank()) {
                        Spacer(Modifier.height(3.dp))
                        Text(person.role, color = ScreenMuted, fontSize = 10.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvVideoPlayerScreen(
    repository: MacCmsRepository,
    video: RemoteVideo,
    episode: PlaybackEpisode,
    videoTitle: String,
    lineName: String,
    episodes: List<PlaybackEpisode>,
    orbitSelection: OrbitWatchSelection?,
    orbitNextResolver: (suspend (OrbitWatchSelection) -> PreparedPlaybackNext?)?,
    orbitSession: OrbitPlaybackSession?,
    orbitPlaybackLifecycle: Lifecycle?,
    orbitPlaybackAllowed: () -> Boolean,
    onAutoNext: (PreparedPlaybackNext) -> Unit,
    startPositionMs: Long = 0L,
    onPlaybackError: () -> Unit = {},
    onSelectEpisode: (PlaybackEpisode) -> Unit,
    onSelectSeasonEpisode: (PlaybackLine, PlaybackEpisode) -> Unit = { _, _ -> },
    onExit: () -> Unit,
    onSwitchSource: (RemoteVideo, PlaybackLine, PlaybackEpisode, Long) -> Unit,
    onProgress: (Long, Long) -> Unit,
    onPause: () -> Unit
) {
    var playbackError by remember(episode.url) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val activity = context as? Activity
    DisposableEffect(episode.url) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    LaunchedEffect(video.id, episode.url, startPositionMs) {
        onProgress(startPositionMs, 0L)
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        PlayerSurface(
            repository = repository,
            video = video,
            videoTitle = videoTitle,
            lineName = lineName,
            onSwitchSource = onSwitchSource,
            url = episode.url,
            episode = episode,
            episodes = episodes,
            orbitSelection = orbitSelection,
            orbitNextResolver = orbitNextResolver,
            orbitSession = orbitSession,
            orbitPlaybackLifecycle = orbitPlaybackLifecycle,
            orbitPlaybackAllowed = orbitPlaybackAllowed,
            onAutoNext = onAutoNext,
            startPositionMs = startPositionMs,
            onSelectEpisode = onSelectEpisode,
            onSelectSeasonEpisode = onSelectSeasonEpisode,
            onExit = onExit,
            onError = { playbackError = it; onPlaybackError() },
            onProgress = onProgress,
            onPause = onPause
        )
        if (playbackError != null) {
            Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(14.dp)).background(Color(0xE0202935)).padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("无法播放此视频", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(playbackError.orEmpty(), color = ScreenMuted, fontSize = 12.sp, maxLines = 3)
                Spacer(Modifier.height(14.dp))
                Text("按返回键选择其他线路或视频", color = AccentGold, fontSize = 12.sp)
            }
        }
    }
}

@UnstableApi
@Composable
private fun PlayerSurface(
    repository: MacCmsRepository,
    video: RemoteVideo,
    videoTitle: String,
    lineName: String,
    onSwitchSource: (RemoteVideo, PlaybackLine, PlaybackEpisode, Long) -> Unit,
    url: String,
    episode: PlaybackEpisode,
    episodes: List<PlaybackEpisode>,
    orbitSelection: OrbitWatchSelection?,
    orbitNextResolver: (suspend (OrbitWatchSelection) -> PreparedPlaybackNext?)?,
    orbitSession: OrbitPlaybackSession?,
    orbitPlaybackLifecycle: Lifecycle?,
    orbitPlaybackAllowed: () -> Boolean,
    onAutoNext: (PreparedPlaybackNext) -> Unit,
    startPositionMs: Long,
    onSelectEpisode: (PlaybackEpisode) -> Unit,
    onSelectSeasonEpisode: (PlaybackLine, PlaybackEpisode) -> Unit,
    onExit: () -> Unit,
    onError: (String) -> Unit,
    onProgress: (Long, Long) -> Unit,
    onPause: () -> Unit
) {
    val context = LocalContext.current
    val playbackId = orbitPlaybackIdentity(orbitSelection, url)
    val player = remember {
        // 红果短剧 media can take far longer than the 8s HTTP default to start, especially at high resolution.
        val http = DefaultHttpDataSource.Factory().apply {
            if (url.startsWith("huangguo:")) setConnectTimeoutMs(30_000).setReadTimeoutMs(60_000)
        }
        ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(DataSource.Factory {
            HuangguoDataSource(DefaultDataSource.Factory(context, http).createDataSource(), repository.huangguo)
        }))
        .build().apply {
        preloadConfiguration = ExoPlayer.PreloadConfiguration(5_000_000L)
    } }
    var queuedNext by remember(player) { mutableStateOf<PreparedPlaybackNext?>(null) }
    var preloadGeneration by remember(player) { mutableIntStateOf(0) }
    var lastKnownDuration by remember(player) { mutableLongStateOf(0L) }
    val autoNextCallback by rememberUpdatedState(onAutoNext)
    val currentOrbitSelection by rememberUpdatedState(orbitSelection)
    val currentOrbitResolver by rememberUpdatedState(orbitNextResolver)
    val errorCallback by rememberUpdatedState(onError)
    val progressCallback by rememberUpdatedState(onProgress)
    val pauseCallback by rememberUpdatedState(onPause)
    val playbackStarted = remember(player) { mutableStateOf(false) }
    val canUseOrbitPlayback by rememberUpdatedState(orbitPlaybackAllowed)
    var resumeOnForeground by remember(player) { mutableStateOf(false) }

    fun startPlayback() {
        if (orbitPlaybackLifecycle == null ||
            (orbitPlaybackLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && canUseOrbitPlayback())
        ) {
            resumeOnForeground = false
            player.play()
        } else {
            resumeOnForeground = true
        }
    }

    DisposableEffect(player, orbitPlaybackLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    resumeOnForeground = resumeOnForeground || player.playWhenReady
                    if (playbackStarted.value && player.duration > 0) {
                        progressCallback(player.currentPosition.coerceAtLeast(0L), player.duration)
                    }
                    player.pause()
                }
                Lifecycle.Event.ON_START -> if (resumeOnForeground) startPlayback()
                else -> Unit
            }
        }
        orbitPlaybackLifecycle?.addObserver(observer)
        onDispose { orbitPlaybackLifecycle?.removeObserver(observer) }
    }
    val selectEpisodeCallback by rememberUpdatedState(onSelectEpisode)
    val selectSeasonEpisodeCallback by rememberUpdatedState(onSelectSeasonEpisode)
    var showEpisodePanel by remember { mutableStateOf(false) }
    var showSeasonPicker by remember { mutableStateOf(false) }
    var showSourceSearch by remember { mutableStateOf(false) }
    var playerView by remember { mutableStateOf<EpisodeAwarePlayerView?>(null) }
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<MainActivity>().firstOrNull()
    }
    val playbackKeysEnabled by rememberUpdatedState(!showEpisodePanel && !showSeasonPicker && !showSourceSearch)
    DisposableEffect(activity) {
        // The Activity still gets remote events when a hidden Media3 control loses focus.
        val handler: (AndroidKeyEvent) -> Boolean = { event ->
            playerView?.handlePlaybackKey(event, playbackKeysEnabled) == true
        }
        activity?.playbackKeyHandler = handler
        onDispose {
            activity?.let { host ->
                if (host.playbackKeyHandler === handler) host.playbackKeyHandler = null
            }
        }
    }
    var playbackSpeed by remember(player) { mutableFloatStateOf(1f) }
    // 红果 resolutions for this episode, loaded per episode; the viewer can switch them in the panel.
    val isHuangguoUrl = url.startsWith("huangguo:")
    var huangguoQualityStatus by remember(url) { mutableStateOf<HuangguoQualityStatus>(HuangguoQualityStatus.Loading) }
    // Bumped by the retry button; each bump loads the episode's resolutions again.
    var huangguoQualityAttempt by remember(url) { mutableIntStateOf(0) }
    // The attempt whose result should take focus (set by a retry, -1 when none). Tied to one attempt, so it never
    // carries over to a later load; the episode switch resets it with the rest of this state.
    var huangguoFocusHandoffAttempt by remember(url) { mutableIntStateOf(-1) }
    // Set when the viewer moves focus with the remote while a retry is pending: the handoff is then cancelled.
    var huangguoViewerMovedFocus by remember(url) { mutableStateOf(false) }
    // The focus callback is attached to a control that outlives recompositions. It reads the latest values here, and
    // it is ignored once that control has left the composition (removed at Ready, or the episode changed).
    val latestHuangguoQualityStatus by rememberUpdatedState(huangguoQualityStatus)
    val latestHuangguoQualityAttempt by rememberUpdatedState(huangguoQualityAttempt)
    val latestHuangguoFocusHandoffAttempt by rememberUpdatedState(huangguoFocusHandoffAttempt)
    val huangguoQualityControlMounted = remember(url) { BooleanArray(1) }
    // The pick belongs to this series only; the next episode of the same series keeps it.
    val huangguoSeriesId = remember(url) { huangguoEpisodeIds(url)?.first }
    var huangguoChoice by remember(url) { mutableStateOf(huangguoSeriesId?.let(HuangguoPlaybackQuality::preferred)) }
    LaunchedEffect(url, huangguoQualityAttempt) {
        if (!isHuangguoUrl) return@LaunchedEffect
        huangguoQualityStatus = withContext(Dispatchers.IO) {
            loadHuangguoQualityStatus { repository.huangguo.qualities(url) }
        }
    }
    val huangguoQualities = (huangguoQualityStatus as? HuangguoQualityStatus.Ready)?.qualities.orEmpty()
    val activeQuality = if (huangguoQualities.isEmpty()) null else chooseHuangguoQuality(huangguoQualities, huangguoChoice).name
    // The row takes focus when it has a button to show: the loading/retry control, or a choice between several resolutions.
    val qualityRowActive = isHuangguoUrl &&
        (qualityActionLabel(huangguoQualityStatus) != null || huangguoQualities.size > 1)
    val selectedQualityFocusRequester = remember { FocusRequester() }
    val availableEpisodes = episodes.ifEmpty { listOf(episode) }
    val hasSeasonPicker = video.sourceId == HUANGGUO_SOURCE_ID
    var seasonLines by remember(video.sourceId, video.id) { mutableStateOf(emptyList<PlaybackLine>()) }
    var seasonPickerLoading by remember(video.sourceId, video.id) { mutableStateOf(false) }
    var seasonPickerError by remember(video.sourceId, video.id) { mutableStateOf<String?>(null) }
    var seasonEpisodeLoadingId by remember(video.sourceId, video.id) { mutableStateOf<String?>(null) }
    var seasonEpisodeError by remember(video.sourceId, video.id) { mutableStateOf<String?>(null) }
    var selectedSeasonId by remember(video.sourceId, video.id, lineName, episode.url) {
        mutableStateOf(huangguoEpisodeIds(episode.url)?.first)
    }
    val currentSeasonId = huangguoEpisodeIds(episode.url)?.first
        ?: seasonLines.firstOrNull { it.name == lineName }?.seriesId
    val selectedSeasonLine = seasonLines.firstOrNull { it.seriesId == selectedSeasonId }
        ?: seasonLines.firstOrNull { it.seriesId == currentSeasonId }
        ?: seasonLines.firstOrNull { it.name == lineName }
    val browsingCurrentSeason = selectedSeasonLine == null || selectedSeasonLine.seriesId == currentSeasonId ||
        selectedSeasonLine.name == lineName
    val displayedEpisodes = if (hasSeasonPicker && selectedSeasonLine != null) {
        selectedSeasonLine.episodes.ifEmpty { if (browsingCurrentSeason) availableEpisodes else emptyList() }
    } else availableEpisodes
    val displayedCurrentEpisodeIndex = displayedEpisodes.indexOfFirst { it.url == episode.url }
    val orbitEpisodes = orbitSession?.discovery?.episodes.orEmpty()
    val currentOrbitIndex = orbitEpisodes.indexOfFirst { it.id == orbitSelection?.episode?.id }
    val currentEpisodeIndex = if (orbitSelection != null) currentOrbitIndex.coerceAtLeast(0)
        else availableEpisodes.indexOfFirst { it.url == episode.url }.coerceAtLeast(0)
    val playerScope = rememberCoroutineScope()
    var orbitActionLoading by remember { mutableStateOf(false) }
    var orbitActionError by remember { mutableStateOf<String?>(null) }
    val episodeListState = rememberLazyListState((currentEpisodeIndex - 3).coerceAtLeast(0))
    val currentEpisodeFocusRequester = remember { FocusRequester() }
    val seasonSelectFocusRequester = remember { FocusRequester() }
    val seasonOptionFocusRequester = remember { FocusRequester() }
    val seasonModalCloseFocusRequester = remember { FocusRequester() }
    val selectedSpeedFocusRequester = remember { FocusRequester() }
    val closePanelFocusRequester = remember { FocusRequester() }
    val openPanelCallback = rememberUpdatedState<() -> Unit>({
        selectedSeasonId = currentSeasonId
        showEpisodePanel = true
    })
    val canGoPrevious = if (orbitSelection != null) currentOrbitIndex > 0 else currentEpisodeIndex > 0
    val canGoNext = if (orbitSelection != null) currentOrbitIndex >= 0 &&
        (currentOrbitIndex + 1 < orbitEpisodes.size || orbitSession?.discovery?.canLoadMore == true)
        else currentEpisodeIndex + 1 < availableEpisodes.size
    fun changeEpisode(forward: Boolean) {
        if (orbitActionLoading) return
        if (orbitSelection == null) {
            val target = availableEpisodes.getOrNull(currentEpisodeIndex + if (forward) 1 else -1) ?: return
            if (player.duration > 0) progressCallback(player.currentPosition.coerceAtLeast(0L), player.duration)
            selectEpisodeCallback(target)
            return
        }
        val session = orbitSession ?: return
        orbitActionLoading = true; orbitActionError = null
        playerScope.launch {
            try {
                val target = if (forward) session.discovery.next(orbitSelection.episode.id)
                    else session.discovery.episodes.getOrNull(currentOrbitIndex - 1)
                if (target == null) { orbitActionError = if (forward) "已经是最后一集" else "已经是第一集"; return@launch }
                val result = session.resolve(orbitSelection, target)
                if (currentOrbitSelection == orbitSelection && player.currentMediaItem?.mediaId == playbackId) {
                    if (player.duration > 0) progressCallback(player.currentPosition.coerceAtLeast(0L), player.duration)
                    preloadGeneration++; queuedNext = null; lastKnownDuration = 0L
                    player.setMediaItem(playbackMediaItem(result.episode.url, orbitPlaybackIdentity(result.orbitSelection, result.episode.url)))
                    player.prepare(); startPlayback()
                    autoNextCallback(result)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { orbitActionError = "无法加载选集，请重试" }
            finally { orbitActionLoading = false }
        }
    }

    fun closeSeasonPicker() {
        showSeasonPicker = false
        playerScope.launch {
            withFrameNanos { }
            runCatching { seasonSelectFocusRequester.requestFocus() }
        }
    }

    fun openSeasonPicker() {
        if (selectedSeasonId == null) {
            selectedSeasonId = currentSeasonId ?: seasonLines.firstOrNull { it.name == lineName }?.seriesId
        }
        seasonPickerError = null
        showSeasonPicker = true
        if (seasonLines.isEmpty() && !seasonPickerLoading) {
            seasonPickerLoading = true
            playerScope.launch {
                try {
                    val loaded = repository.detail(video).lines.filter { it.seriesId != null }
                    val activeId = huangguoEpisodeIds(episode.url)?.first
                    val options = loaded.map { line ->
                        if (line.seriesId == activeId || line.name == lineName) line.copy(episodes = availableEpisodes) else line
                    }
                    seasonLines = options
                    if (selectedSeasonId == null) {
                        selectedSeasonId = options.firstOrNull { it.seriesId == activeId || it.name == lineName }?.seriesId
                    }
                    if (options.isEmpty()) seasonPickerError = "没有可切换的季"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    seasonPickerError = "无法加载季列表，请重试"
                } finally {
                    seasonPickerLoading = false
                }
            }
        }
    }

    fun chooseSeason(line: PlaybackLine) {
        val seriesId = line.seriesId ?: return
        selectedSeasonId = seriesId
        seasonEpisodeError = null
        closeSeasonPicker()
        if (line.episodes.isEmpty() && seasonEpisodeLoadingId != seriesId) {
            seasonEpisodeLoadingId = seriesId
            playerScope.launch {
                try {
                    val filled = repository.fillLine(video, line)
                    seasonLines = seasonLines.map { if (it.seriesId == seriesId) filled else it }
                    if (filled.episodes.isEmpty()) seasonEpisodeError = "这一季暂无可用剧集"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    seasonEpisodeError = "无法加载这一季的剧集，请重试"
                } finally {
                    if (seasonEpisodeLoadingId == seriesId) seasonEpisodeLoadingId = null
                }
            }
        }
    }
    val previousCallback = rememberUpdatedState<() -> Unit>({ changeEpisode(false) })
    val nextCallback = rememberUpdatedState<() -> Unit>({ changeEpisode(true) })

    var controllerVisible by remember { mutableStateOf(false) }
    var backPressedAt by remember(playbackId) { mutableStateOf<Long?>(null) }
    BackHandler {
        if (showSeasonPicker) {
            closeSeasonPicker()
        } else if (showEpisodePanel) {
            showEpisodePanel = false
            playerView?.hideController()
            backPressedAt = null
        } else {
            val now = android.os.SystemClock.elapsedRealtime()
            if (isPlaybackExitConfirmed(backPressedAt, now)) {
                backPressedAt = null
                onExit()
            } else {
                playerView?.hideController()
                backPressedAt = now
            }
        }
    }
    LaunchedEffect(backPressedAt) {
        if (backPressedAt != null) {
            delay(PLAYBACK_BACK_CONFIRM_MS)
            backPressedAt = null
        }
    }

    // After a retry the button that had focus is gone: hand focus to a control that is on screen.
    // Several resolutions: the selected one. A single one: "切换视频来源", which is always shown.
    LaunchedEffect(huangguoQualityStatus, huangguoQualityAttempt) {
        if (huangguoFocusHandoffAttempt != huangguoQualityAttempt || huangguoQualityStatus == HuangguoQualityStatus.Loading) {
            return@LaunchedEffect
        }
        withFrameNanos { }
        // Checked again after the frame: the viewer may have moved focus meanwhile.
        val handOff = shouldHandOffQualityFocus(
            huangguoFocusHandoffAttempt, huangguoQualityAttempt, huangguoQualityStatus, huangguoViewerMovedFocus
        )
        huangguoFocusHandoffAttempt = -1
        if (!handOff) return@LaunchedEffect
        val status = huangguoQualityStatus
        val target = when (status) {
            is HuangguoQualityStatus.Ready ->
                if (status.qualities.size > 1) selectedQualityFocusRequester else closePanelFocusRequester
            // The failed state shows the retry button again; keep focus on it.
            else -> selectedQualityFocusRequester
        }
        runCatching { target.requestFocus() }
    }
    LaunchedEffect(showEpisodePanel, currentEpisodeIndex, selectedSeasonId, displayedEpisodes.size, playerView) {
        if (showSeasonPicker || showSourceSearch) return@LaunchedEffect
        if (showEpisodePanel) {
            playerView?.hideController()
            val targetIndex = displayedCurrentEpisodeIndex.coerceAtLeast(0)
            if (displayedEpisodes.isNotEmpty()) episodeListState.scrollToItem((targetIndex - 3).coerceAtLeast(0))
            withFrameNanos { }
            val focused = runCatching { currentEpisodeFocusRequester.requestFocus() }.getOrDefault(false)
            if (!focused) runCatching { selectedSpeedFocusRequester.requestFocus() }
        } else {
            playerView?.requestFocus()
        }
    }
    LaunchedEffect(showSeasonPicker, seasonPickerLoading, seasonLines.size, seasonPickerError) {
        if (showSeasonPicker && !seasonPickerLoading) {
            withFrameNanos { }
            if (seasonLines.any { it.seriesId == selectedSeasonId }) runCatching { seasonOptionFocusRequester.requestFocus() }
            else runCatching { seasonModalCloseFocusRequester.requestFocus() }
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                val next = queuedNext ?: return
                if (newPosition.mediaItem?.mediaId == orbitPlaybackIdentity(next.orbitSelection, next.episode.url) && lastKnownDuration > 0) {
                    progressCallback(oldPosition.positionMs.coerceAtLeast(0L), lastKnownDuration)
                }
            }
            override fun onMediaItemTransition(mediaItem: PlayerMediaItem?, reason: Int) {
                val next = queuedNext ?: return
                if (mediaItem?.mediaId != orbitPlaybackIdentity(next.orbitSelection, next.episode.url)) return
                queuedNext = null
                lastKnownDuration = 0L
                autoNextCallback(next)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && player.duration > 0) {
                    progressCallback(player.duration, player.duration)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                errorCallback(error.localizedMessage ?: "播放器无法读取此地址")
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) playbackStarted.value = true
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && playbackStarted.value) pauseCallback()
            }
        }
        player.addListener(listener)
        onDispose {
            if (playbackStarted.value && player.duration > 0) {
                progressCallback(player.currentPosition.coerceAtLeast(0L), player.duration)
            }
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player, playbackId, startPositionMs) {
        if (player.currentMediaItem?.mediaId != playbackId) {
            queuedNext = null
            lastKnownDuration = 0L
            player.setMediaItem(playbackMediaItem(url, playbackId), startPositionMs.coerceAtLeast(0L))
            player.prepare()
            startPlayback()
        }
    }
    LaunchedEffect(player, playbackId, episodes) {
        var attemptedBeforeEnd = false
        var attemptedAtEnd = false
        while (true) {
            delay(1_000)
            if (player.currentMediaItem?.mediaId != playbackId) continue
            val duration = player.duration
            if (duration > 0) lastKnownDuration = duration
            val ended = player.playbackState == Player.STATE_ENDED
            val nearEnd = shouldPreloadNext(duration, player.currentPosition)
            if (queuedNext != null || (!nearEnd && !ended)) continue
            if (ended && attemptedAtEnd || !ended && attemptedBeforeEnd) continue
            if (ended) attemptedAtEnd = true else attemptedBeforeEnd = true
            val generation = preloadGeneration
            val next = try {
                val selection = currentOrbitSelection
                if (selection != null) currentOrbitResolver?.invoke(selection)
                else nextPlaybackEpisode(episodes, url)?.let { PreparedPlaybackNext(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unknown: OrbitNextUnknown) {
                if (ended && generation == preloadGeneration) errorCallback(unknown.message ?: "无法确认下一集")
                null
            } catch (_: Exception) {
                if (ended && generation == preloadGeneration) errorCallback("下一集加载失败，请返回选集重试")
                null
            }
            if (next != null && generation == preloadGeneration && orbitPlaybackIdentity(next.orbitSelection, next.episode.url) != playbackId && player.currentMediaItem?.mediaId == playbackId) {
                try {
                    queuedNext = next
                    player.addMediaItem(playbackMediaItem(next.episode.url, orbitPlaybackIdentity(next.orbitSelection, next.episode.url)))
                    if (player.playbackState == Player.STATE_ENDED) {
                        player.seekToNextMediaItem()
                        player.prepare()
                        startPlayback()
                    }
                } catch (_: Exception) {
                    queuedNext = null
                    if (ended) errorCallback("下一集加载失败，请返回选集重试")
                }
            }
        }
    }
    LaunchedEffect(player, playbackId) {
        while (true) {
            delay(5_000)
            val duration = player.duration
            if (duration > 0) {
                val position = player.currentPosition.coerceAtLeast(0L)
                progressCallback(position, duration)
            }
        }
    }
    if (showSourceSearch) {
        PlaybackSourcesDialog(
            repository = repository,
            original = video,
            current = video,
            requiredEpisodeNumber = episodeNumber(episode.title) ?: currentEpisodeIndex + 1,
            onDismiss = { showSourceSearch = false }
        ) { resolved ->
            val line = resolved.lines.first()
            val number = episodeNumber(episode.title) ?: currentEpisodeIndex + 1
            val target = line.episodes.firstOrNull { episodeNumber(it.title) == number }
                ?: line.episodes[number - 1]
            val position = player.currentPosition.coerceAtLeast(0L)
            if (player.duration > 0) progressCallback(position, player.duration)
            showSourceSearch = false
            showEpisodePanel = false
            onSwitchSource(resolved.video, line, target, position)
        }
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { viewContext ->
                EpisodeAwarePlayerView(viewContext).apply {
                    remoteKeysEnabled = { playbackKeysEnabled }
                    useController = true
                    controllerAutoShow = false
                    controllerHideOnTouch = false
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                        controllerVisible = visibility == android.view.View.VISIBLE
                        if (controllerVisible) post { configureEpisodeButtons() }
                    })
                    this.player = player
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    onDownPressed = {
                        if (playbackKeysEnabled) {
                            openPanelCallback.value()
                            true
                        } else false
                    }
                    playerView = this
                }
            },
            update = { view ->
                view.player = player
                view.apply {
                    previousEnabled = canGoPrevious && !orbitActionLoading
                    nextEnabled = canGoNext && !orbitActionLoading
                    onPreviousPressed = { previousCallback.value() }
                    onNextPressed = { nextCallback.value() }
                    configureEpisodeButtons()
                }
                playerView = view
            },
            onRelease = { view ->
                view.player = null
                if (playerView === view) playerView = null
            }
        )
        if (backPressedAt != null) {
            Text(
                "再按一次返回键退出播放",
                Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp)
                    .clip(RoundedCornerShape(8.dp)).background(Color(0xE0202935))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                color = Color.White,
                fontSize = 16.sp
            )
        }
        if (orbitActionError != null && !showEpisodePanel) {
            Text(orbitActionError!!, Modifier.align(Alignment.Center).clip(RoundedCornerShape(8.dp))
                .background(Color(0xE0202935)).padding(14.dp), color = Color.White, fontSize = 14.sp)
        }
        if (controllerVisible) {
            Column(Modifier.align(Alignment.TopStart).padding(28.dp)) {
                Text(videoTitle, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text("$lineName　·　${episode.title}", color = ScreenMuted, fontSize = 12.sp)
            }
        }
        if (showEpisodePanel) {
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 44.dp, vertical = 28.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xF20B1119))
                    .border(1.dp, Color.White.copy(alpha = .16f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 24.dp, vertical = 18.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("选集", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(12.dp))
                    if (hasSeasonPicker) {
                        PlayerPanelButton(
                            label = "${selectedSeasonLine?.name ?: lineName}　▾",
                            modifier = Modifier.focusRequester(seasonSelectFocusRequester)
                                .focusProperties { down = currentEpisodeFocusRequester },
                            onClick = { openSeasonPicker() }
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    val status = if (orbitSelection != null) {
                        val current = if (currentOrbitIndex >= 0) "第 ${currentOrbitIndex + 1} 集" else orbitSelection.episode.title
                        val total = if (orbitSession?.discovery?.hasMore == false) "共 ${orbitEpisodes.size} 集" else "已加载 ${orbitEpisodes.size} 集"
                        "$current  /  $total"
                    } else if (hasSeasonPicker) {
                        val count = displayedEpisodes.size
                        val countLabel = when {
                            seasonEpisodeLoadingId != null && seasonEpisodeLoadingId == selectedSeasonLine?.seriesId -> "剧集加载中…"
                            count == 0 -> seasonEpisodeError ?: "暂无剧集"
                            !browsingCurrentSeason -> "共 $count 集"
                            else -> {
                                val currentNumber = episodeNumber(episode.title) ?: currentEpisodeIndex + 1
                                "第 $currentNumber 集  /  共 $count 集"
                            }
                        }
                        countLabel
                    } else {
                        val currentNumber = episodeNumber(episode.title) ?: currentEpisodeIndex + 1
                        "第 $currentNumber 集  /  共 ${availableEpisodes.size} 集"
                    }
                    Text(status, color = ScreenMuted, fontSize = 12.sp)
                }
                Spacer(Modifier.height(12.dp))
                LazyRow(
                    state = episodeListState,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 2.dp)
                ) {
                    if (orbitSelection != null && orbitSession != null) {
                        itemsIndexed(orbitEpisodes, key = { _, item -> item.id }) { index, item ->
                            PlayerPanelButton(
                                label = "${index + 1}", selected = item.id == orbitSelection.episode.id,
                                modifier = Modifier.width(64.dp)
                                    .then(if (index == currentOrbitIndex) Modifier.focusRequester(currentEpisodeFocusRequester) else Modifier)
                                    .focusProperties { down = selectedSpeedFocusRequester },
                                onClick = {
                                    if (!orbitActionLoading && item.id != orbitSelection.episode.id) {
                                        orbitActionLoading = true; orbitActionError = null
                                        playerScope.launch {
                                            try {
                                                val result = orbitSession.resolve(orbitSelection, item)
                                                if (currentOrbitSelection == orbitSelection && player.currentMediaItem?.mediaId == playbackId) {
                                                    if (player.duration > 0) progressCallback(player.currentPosition.coerceAtLeast(0L), player.duration)
                                                    preloadGeneration++
                                                    queuedNext = null
                                                    lastKnownDuration = 0L
                                                    player.setMediaItem(playbackMediaItem(result.episode.url, orbitPlaybackIdentity(result.orbitSelection, result.episode.url)))
                                                    player.prepare()
                                                    startPlayback()
                                                    autoNextCallback(result)
                                                }
                                            } catch (cancelled: CancellationException) { throw cancelled }
                                            catch (_: Exception) { orbitActionError = "无法加载该集，请重试" }
                                            finally { orbitActionLoading = false }
                                        }
                                    }
                                }
                            )
                        }
                        if (orbitSession.discovery.canLoadMore) item(key = "more-orbit-episodes") {
                            PlayerPanelButton(label = if (orbitActionLoading) "加载中…" else "更多选集",
                                modifier = Modifier.focusProperties { down = selectedSpeedFocusRequester }, onClick = {
                                    if (!orbitActionLoading) {
                                        orbitActionLoading = true; orbitActionError = null
                                        playerScope.launch {
                                            try { orbitSession.discovery.loadMore() }
                                            catch (cancelled: CancellationException) { throw cancelled }
                                            catch (_: Exception) { orbitActionError = "无法加载更多选集，请返回详情页查看" }
                                            finally { orbitActionLoading = false }
                                        }
                                    }
                                })
                        }
                    } else {
                        val line = selectedSeasonLine
                        if (hasSeasonPicker && displayedEpisodes.isEmpty()) {
                            item(key = "season-episodes-empty") {
                                Text(
                                    if (seasonEpisodeLoadingId != null && seasonEpisodeLoadingId == selectedSeasonLine?.seriesId) "正在加载这一季的剧集…"
                                    else seasonEpisodeError ?: "这一季暂无可用剧集",
                                    color = ScreenMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(vertical = 10.dp)
                                )
                            }
                        } else {
                            itemsIndexed(displayedEpisodes, key = { _, item -> item.url }) { index, item ->
                                val number = episodeNumber(item.title) ?: index + 1
                                val focusIndex = if (displayedCurrentEpisodeIndex >= 0) displayedCurrentEpisodeIndex else 0
                                PlayerPanelButton(
                                    label = "$number", selected = item.url == episode.url,
                                    modifier = Modifier.width(64.dp)
                                        .then(if (index == focusIndex) Modifier.focusRequester(currentEpisodeFocusRequester) else Modifier)
                                        .focusProperties {
                                            if (hasSeasonPicker) up = seasonSelectFocusRequester
                                            down = selectedSpeedFocusRequester
                                        },
                                    onClick = {
                                        if (player.duration > 0) progressCallback(player.currentPosition.coerceAtLeast(0L), player.duration)
                                        if (hasSeasonPicker && line != null) selectSeasonEpisodeCallback(line, item)
                                        else selectEpisodeCallback(item)
                                    }
                                )
                            }
                        }
                    }
                }
                orbitActionError?.let { Text(it, color = AccentGold, fontSize = 12.sp) }
                Spacer(Modifier.height(16.dp))
                Text("播放倍数", color = ScreenMuted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f).forEachIndexed { index, speed ->
                        if (index > 0) Spacer(Modifier.width(7.dp))
                        val speedLabel = if (speed == speed.toInt().toFloat()) "${speed.toInt()}×" else "${speed}×"
                        PlayerPanelButton(
                            label = speedLabel,
                            selected = playbackSpeed == speed,
                            modifier = Modifier
                                .then(if (playbackSpeed == speed) Modifier.focusRequester(selectedSpeedFocusRequester) else Modifier)
                                .focusProperties {
                                    up = currentEpisodeFocusRequester
                                    down = if (qualityRowActive) selectedQualityFocusRequester else closePanelFocusRequester
                                },
                            onClick = {
                                playbackSpeed = speed
                                player.setPlaybackSpeed(speed)
                            }
                        )
                    }
                }
                if (isHuangguoUrl) {
                    Spacer(Modifier.height(16.dp))
                    when (val status = huangguoQualityStatus) {
                        HuangguoQualityStatus.Loading -> {
                            Text("清晰度", color = ScreenMuted, fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                            Text("正在加载清晰度…", color = ScreenMuted, fontSize = 12.sp)
                        }
                        is HuangguoQualityStatus.Failed -> {
                            Text("清晰度加载失败：${status.message}", color = AccentGold, fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                        }
                        is HuangguoQualityStatus.Ready -> if (huangguoQualities.size == 1) {
                            // Only one resolution exists for this episode: show it, with no switch to offer.
                            Text("清晰度", color = ScreenMuted, fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                            Text("${huangguoQualities.first().name}（仅此一档）", color = ScreenMuted, fontSize = 12.sp)
                        } else if (huangguoQualities.size > 1) {
                        // 红果 lists every resolution; a lower one loads faster when binge-watching.
                        Text("清晰度", color = ScreenMuted, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            huangguoQualities.forEachIndexed { index, quality ->
                                if (index > 0) Spacer(Modifier.width(7.dp))
                                PlayerPanelButton(
                                    label = quality.name,
                                    selected = activeQuality == quality.name,
                                    modifier = Modifier
                                        .then(if (activeQuality == quality.name) Modifier.focusRequester(selectedQualityFocusRequester) else Modifier)
                                        .focusProperties {
                                            up = selectedSpeedFocusRequester
                                            down = closePanelFocusRequester
                                        },
                                    onClick = {
                                        if (quality.name != activeQuality) {
                                            huangguoChoice = quality.name
                                            huangguoSeriesId?.let { HuangguoPlaybackQuality.choose(it, quality.name) }
                                            // Same episode, new address: keep the position and continue.
                                            player.setMediaItem(playbackMediaItem(url, playbackId), player.currentPosition.coerceAtLeast(0L))
                                            player.prepare()
                                            player.play()
                                        }
                                    }
                                )
                        }
                    }
                        }
                    }
                    // One control stays on screen while loading and on failure, at the same place in the tree, so the
                    // panel keeps focus through a retry and the remote's moves still reach the panel. A click while
                    // loading starts nothing (the retry returns null).
                    qualityActionLabel(huangguoQualityStatus)?.let { label ->
                        DisposableEffect(Unit) {
                            huangguoQualityControlMounted[0] = true
                            onDispose { huangguoQualityControlMounted[0] = false }
                        }
                        PlayerPanelButton(
                            label = label,
                            modifier = Modifier.focusRequester(selectedQualityFocusRequester)
                                .onFocusChanged { state ->
                                    // Only a real focus change counts as the viewer moving on; a direction press with no
                                    // target leaves focus here, and the control leaving the tree at Ready is not a move.
                                    // Reads the latest status and attempt, not the ones from when this lambda was built.
                                    huangguoViewerMovedFocus = viewerMovedQualityFocus(
                                        mounted = huangguoQualityControlMounted[0],
                                        moved = huangguoViewerMovedFocus,
                                        pendingAttempt = latestHuangguoFocusHandoffAttempt,
                                        currentAttempt = latestHuangguoQualityAttempt,
                                        status = latestHuangguoQualityStatus,
                                        controlFocused = state.isFocused
                                    )
                                }
                                .focusProperties {
                                    up = selectedSpeedFocusRequester
                                    down = closePanelFocusRequester
                                },
                            onClick = {
                                retryHuangguoQualityStatus(huangguoQualityStatus)?.let {
                                    huangguoQualityStatus = it
                                    huangguoViewerMovedFocus = false
                                    huangguoQualityAttempt++
                                    huangguoFocusHandoffAttempt = huangguoQualityAttempt
                                }
                            }
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PlayerPanelButton(
                        label = "切换视频来源",
                        modifier = Modifier.focusRequester(closePanelFocusRequester)
                            .focusProperties { up = if (qualityRowActive) selectedQualityFocusRequester else selectedSpeedFocusRequester },
                        onClick = { showSourceSearch = true }
                    )
                    Spacer(Modifier.width(10.dp))
                    PlayerPanelButton(
                        label = "回到详情页",
                        modifier = Modifier
                            .focusProperties { up = if (qualityRowActive) selectedQualityFocusRequester else selectedSpeedFocusRequester },
                        onClick = onExit
                    )
                    Spacer(Modifier.weight(1f))
                    PlayerPanelButton(
                        label = "收起",
                        modifier = Modifier
                            .focusProperties { up = if (qualityRowActive) selectedQualityFocusRequester else selectedSpeedFocusRequester },
                        onClick = { showEpisodePanel = false }
                    )
                }
            }
        }
        if (showSeasonPicker) {
            Dialog(
                onDismissRequest = { closeSeasonPicker() },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = .46f)),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 44.dp, vertical = 24.dp)
                            .clip(RoundedCornerShape(16.dp)).background(Color(0xF20B1119))
                            .border(1.dp, Color.White.copy(alpha = .16f), RoundedCornerShape(16.dp))
                            .padding(horizontal = 24.dp, vertical = 18.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("选择季", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.weight(1f))
                            PlayerPanelButton(
                                label = "关闭",
                                modifier = Modifier.focusRequester(seasonModalCloseFocusRequester),
                                onClick = { closeSeasonPicker() }
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        when {
                            seasonPickerLoading -> Text("正在加载季列表…", color = ScreenMuted, fontSize = 13.sp)
                            seasonLines.isNotEmpty() -> LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                itemsIndexed(seasonLines, key = { _, line -> line.seriesId ?: line.name }) { _, line ->
                                    PlayerPanelButton(
                                        label = line.name,
                                        selected = line.seriesId == selectedSeasonId,
                                        modifier = Modifier.widthIn(min = 104.dp)
                                            .then(if (line.seriesId == selectedSeasonId) Modifier.focusRequester(seasonOptionFocusRequester) else Modifier),
                                        onClick = { chooseSeason(line) }
                                    )
                                }
                            }
                            else -> Text(seasonPickerError ?: "暂无可选择的季", color = ScreenMuted, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

internal const val PLAYBACK_BACK_CONFIRM_MS = 2_000L

internal fun isPlaybackExitConfirmed(previousPressMs: Long?, nowMs: Long): Boolean =
    previousPressMs != null && nowMs >= previousPressMs && nowMs - previousPressMs < PLAYBACK_BACK_CONFIRM_MS

internal fun shouldPreloadNext(durationMs: Long, positionMs: Long): Boolean =
    durationMs > 0 && durationMs - positionMs.coerceAtLeast(0L) <= 60_000L

internal fun nextPlaybackEpisode(episodes: List<PlaybackEpisode>, currentUrl: String): PlaybackEpisode? {
    val index = episodes.indexOfFirst { it.url == currentUrl }
    return if (index >= 0) episodes.getOrNull(index + 1) else null
}

private fun playbackMediaItem(url: String, mediaId: String = url): PlayerMediaItem {
    val builder = PlayerMediaItem.Builder().setMediaId(mediaId).setUri(url)
    if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
    return builder.build()
}

@UnstableApi
internal class EpisodeAwarePlayerView(context: android.content.Context) : PlayerView(context) {
    var previousEnabled = false
    var nextEnabled = false
    var onPreviousPressed: (() -> Unit)? = null
    var onNextPressed: (() -> Unit)? = null
    private val consumedKeys = mutableSetOf<Int>()
    fun configureEpisodeButtons() {
        setShowPreviousButton(true); setShowNextButton(true)
        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_prev)?.apply {
            isEnabled = previousEnabled; alpha = if (previousEnabled) 1f else .35f
            setOnClickListener { onPreviousPressed?.invoke() }
            contentDescription = "上一集"
        }
        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_next)?.apply {
            isEnabled = nextEnabled; alpha = if (nextEnabled) 1f else .35f
            setOnClickListener { onNextPressed?.invoke() }
            contentDescription = "下一集"
        }
    }
    var onDownPressed: (() -> Boolean)? = null
    var remoteKeysEnabled: () -> Boolean = { true }
    private var touchStartY = Float.NaN
    private var seekingKey: Int? = null

    override fun onInterceptTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> touchStartY = event.y
            android.view.MotionEvent.ACTION_MOVE -> {
                val swipeDistance = event.y - touchStartY
                if (!touchStartY.isNaN() && swipeDistance > 64f * resources.displayMetrics.density &&
                    onDownPressed?.invoke() == true
                ) return true
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> touchStartY = Float.NaN
        }
        return super.onInterceptTouchEvent(event)
    }

    internal fun handlePlaybackKey(event: AndroidKeyEvent, enabled: Boolean): Boolean {
        val key = event.keyCode
        if (event.action == AndroidKeyEvent.ACTION_UP) return consumedKeys.remove(key)
        if (event.action != AndroidKeyEvent.ACTION_DOWN) return false
        if (event.repeatCount > 0) return key in consumedKeys
        consumedKeys.remove(key)
        if (!enabled) return false

        val controlsVisible = isControllerFullyVisible
        when (key) {
            AndroidKeyEvent.KEYCODE_DPAD_CENTER, AndroidKeyEvent.KEYCODE_ENTER, AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val focusedView = findFocus()
                if (controlsVisible && focusedView != null && focusedView !== this &&
                    focusedView.isEnabled && focusedView.isClickable &&
                    focusedView.id != androidx.media3.ui.R.id.exo_progress &&
                    focusedView.id != androidx.media3.ui.R.id.exo_play_pause
                ) return false
                val currentPlayer = player ?: return false
                if (!hasFocus()) requestFocus()
                if (currentPlayer.playWhenReady) currentPlayer.pause() else currentPlayer.play()
            }
            AndroidKeyEvent.KEYCODE_DPAD_UP, AndroidKeyEvent.KEYCODE_DPAD_DOWN -> {
                if (controlsVisible && hasFocus() && key == AndroidKeyEvent.KEYCODE_DPAD_UP) return false
                val openedPanel = controlsVisible && key == AndroidKeyEvent.KEYCODE_DPAD_DOWN && onDownPressed?.invoke() == true
                if (!openedPanel) {
                    if (!hasFocus()) requestFocus()
                    showController()
                    post { configureEpisodeButtons() }
                }
            }
            else -> return false
        }
        consumedKeys.add(key)
        return true
    }

    override fun dispatchKeyEvent(event: AndroidKeyEvent): Boolean {
        val enabled = remoteKeysEnabled()
        if (handlePlaybackKey(event, enabled)) return true
        if (!enabled) return false
        if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        ) {
            if (event.action == android.view.KeyEvent.ACTION_UP && seekingKey == event.keyCode) {
                seekingKey = null
                return true
            }
            val progress = findViewById<android.view.View>(androidx.media3.ui.R.id.exo_progress)
            if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                (seekingKey == event.keyCode || !isControllerFullyVisible || progress?.hasFocus() == true)
            ) {
                val currentPlayer = player
                if (currentPlayer != null && currentPlayer.isCurrentMediaItemSeekable) {
                    seekingKey = event.keyCode
                    val offset = if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) 10_000L else -10_000L
                    val target = (currentPlayer.currentPosition + offset).coerceAtLeast(0L)
                    val duration = currentPlayer.duration
                    currentPlayer.seekTo(if (duration >= 0) target.coerceAtMost(duration) else target)
                    showController()
                    progress?.requestFocus()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
private fun PlayerPanelButton(
    label: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier.onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(
                when {
                    focused -> Color(0xFFE7EBE7)
                    selected -> Color(0xFF594A30)
                    else -> Color(0xFF27313D)
                }
            )
            .border(
                if (focused) 2.dp else 1.dp,
                if (focused) Color.White else if (selected) AccentGold else Color.White.copy(alpha = .12f),
                shape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .focusable(enabled = enabled)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = when {
                focused -> Color(0xFF172026)
                !enabled -> ScreenMuted.copy(alpha = .5f)
                selected -> AccentGold
                else -> Color.White
            },
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun VideoResultCard(
    video: RemoteVideo,
    onClick: () -> Unit,
    progress: Float? = null,
    modifier: Modifier = Modifier,
    posterAspectRatio: Float = 0.85f,
    onFocused: () -> Unit = {}
) {
    val displayVideo = cachedTmdbMetadata(video).displayVideo(video)
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Column(modifier.onFocusChanged {
        focused = it.isFocused
        if (it.isFocused) onFocused()
    }
        .clip(shape)
        .background(if (focused) Color(0xFF263547) else Color(0xFF151D28))
        .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Color.White.copy(alpha = .08f), shape)
        .clickable(onClick = onClick)
        .focusable()
        .padding(4.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(posterAspectRatio).clip(RoundedCornerShape(7.dp))) {
            RemoteArtwork(displayVideo.posterUrl, video.title, Modifier.fillMaxSize(), fallbackUrl = video.posterUrl)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD090D13)))))
            if (validCoverRating(displayVideo.rating)) Text("★ ${displayVideo.rating}", Modifier.align(Alignment.TopEnd).padding(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xB9090D13)).padding(horizontal = 7.dp, vertical = 4.dp), color = AccentGold, fontSize = 10.sp)
            if (video.episodeBadge.isNotBlank()) Text(video.episodeBadge, Modifier.align(Alignment.BottomEnd).fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 30.dp).wrapContentWidth(Alignment.End).clip(RoundedCornerShape(4.dp)).background(Color(0xE6090D13)).padding(horizontal = 7.dp, vertical = 4.dp), color = Color.White, fontSize = 10.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(video.sourceName, Modifier.align(Alignment.BottomStart).padding(9.dp), color = Color.White.copy(alpha = .85f), fontSize = 9.sp, maxLines = 1)
            if (progress != null && progress > 0f) {
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(progress.coerceIn(0f, 1f)).height(3.dp).background(AccentGold))
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(video.title, Modifier.padding(horizontal = 5.dp), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(listOf(displayVideo.year, video.category).filter(String::isNotBlank).joinToString(" · "), Modifier.padding(horizontal = 5.dp, vertical = 2.dp), color = ScreenMuted, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
internal fun RemoteArtwork(url: String, title: String, modifier: Modifier = Modifier, fallbackUrl: String = "",
    fallbackTextSize: androidx.compose.ui.unit.TextUnit = 44.sp, contentScale: ContentScale = ContentScale.Crop) {
    val tmdbRepository = LocalTmdbMetadataRepository.current
    val configuration = tmdbRepository?.configurationRevision?.collectAsState()?.value
    var artwork by remember(url, fallbackUrl, configuration) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url, fallbackUrl, tmdbRepository, configuration) {
        artwork = loadArtwork(url, tmdbRepository) ?: loadArtwork(fallbackUrl, tmdbRepository)
    }
    Box(modifier.background(Brush.linearGradient(listOf(Color(0xFF334354), Color(0xFF151B27)))), contentAlignment = Alignment.Center) {
        if (artwork != null) Image(artwork!!, contentDescription = title, modifier = Modifier.fillMaxSize(), contentScale = contentScale)
        else Text(title.trim().take(1), color = Color.White.copy(alpha = .72f), fontSize = fallbackTextSize, fontWeight = FontWeight.Bold)
    }
}

private suspend fun loadArtwork(url: String, tmdbRepository: TmdbMetadataRepository? = null): ImageBitmap? {
    if (url.isBlank()) return null
    return withContext(Dispatchers.IO) {
        runCatching {
            val candidates = listOf(url) + OrbitArtworkDecoder.webpFallbacks(url)
            val bitmap = candidates.firstNotNullOfOrNull { candidate ->
                runCatching candidateResult@{
                    val bytes = if (tmdbRepository != null && candidate.startsWith("https://image.tmdb.org/t/p/")) {
                        tmdbArtworkBytes(candidate, tmdbRepository) ?: return@candidateResult null
                    } else downloadArtwork(candidate)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: if (OrbitArtworkDecoder.canDecrypt(candidate)) {
                            val plain = OrbitArtworkDecoder.decrypt(bytes)
                            BitmapFactory.decodeByteArray(plain, 0, plain.size)
                        } else null
                }.getOrNull()
            } ?: return@runCatching null
            bitmap.asImageBitmap()
        }.getOrNull()
    }
}

private suspend fun tmdbArtworkBytes(url: String, repository: TmdbMetadataRepository): ByteArray? = withContext(Dispatchers.IO) {
    if (!url.startsWith("https://image.tmdb.org/t/p/")) return@withContext null
    val access = repository.artworkAccess() ?: return@withContext null
    repository.readArtwork(url, access)?.let { return@withContext it }
    val bytes = try {
        downloadArtwork(url)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return@withContext null
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
    bytes.takeIf { repository.saveArtwork(url, it, access) }
}

private fun downloadArtwork(url: String): ByteArray {
    val connection = URL(url).openConnection().apply { connectTimeout = 7000; readTimeout = 9000 }
    try {
        return connection.getInputStream().use { stream ->
            val limit = 16 * 1024 * 1024
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count == -1) break
                require(output.size() + count <= limit) { "Artwork exceeds byte limit" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    } finally {
        (connection as? java.net.HttpURLConnection)?.disconnect()
    }
}

@Composable
private fun InputBox(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    inputFocusRequester: FocusRequester? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    obscureText: Boolean = false,
    onSubmit: (() -> Unit)? = null
) {
    var focused by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val fieldRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(editing) { if (editing) { fieldRequester.requestFocus(); keyboard?.show() } }
    // 外层容器承接遥控器焦点，按确认键后才进入编辑并弹出输入法。
    Column(modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF202B38))
        .border(if (focused || editing) 2.dp else 1.dp, if (focused || editing) AccentGold else Color.White.copy(alpha = .12f), RoundedCornerShape(8.dp))
        .then(if (inputFocusRequester != null) Modifier.focusRequester(inputFocusRequester) else Modifier)
        .onFocusChanged { focused = it.isFocused }
        .onKeyEvent { event ->
            // 遥控器确认键（DPAD_CENTER / Enter）进入编辑态；仅在未编辑时拦截。
            if (!editing && event.type == KeyEventType.KeyUp &&
                (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.DirectionCenter)) {
                editing = true
                true
            } else false
        }
        .focusable(!editing)
        .clickable { editing = true }
        .padding(horizontal = 14.dp, vertical = 9.dp)) {
        Text(label, color = if (focused || editing) AccentGold else ScreenMuted, fontSize = 10.sp)
        Spacer(Modifier.height(4.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth()
                .focusRequester(fieldRequester)
                .focusProperties { canFocus = editing }
                .onFocusChanged { if (editing && !it.isFocused) editing = false }
                .then(if (onSubmit != null) Modifier.onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyUp && (event.key == Key.Enter || event.key == Key.NumPadEnter)) { onSubmit(); true } else false
                } else Modifier),
            singleLine = singleLine,
            minLines = minLines,
            visualTransformation = if (obscureText) PasswordVisualTransformation() else VisualTransformation.None,
            textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 15.sp),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = if (onSubmit != null) ImeAction.Search else ImeAction.Next),
            keyboardActions = KeyboardActions(onSearch = { onSubmit?.invoke() }, onDone = { onSubmit?.invoke() }),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) Text("点击输入", color = Color.White.copy(alpha = .38f), fontSize = 14.sp)
                    inner()
                }
            }
        )
    }
}

@Composable
private fun TvActionButton(
    label: String,
    primary: Boolean = false,
    selected: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(9.dp)
    Box(modifier.onFocusChanged { focused = it.isFocused }
        .clip(shape)
        .background(when { focused -> Color(0xFFE7EBE7); primary -> Color(0xFF435362); selected -> Color(0xFF594A30); destructive -> Color(0xFF583733); !enabled -> Color(0xFF1C242E); else -> Color(0xFF27313D) })
        .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Color.White.copy(alpha = .10f), shape)
        .clickable(enabled = enabled, onClick = onClick).focusable(enabled = enabled).padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center) {
        Text(label, color = if (focused) Color(0xFF172026) else if (destructive) Color(0xFFFFC5B9) else if (enabled) Color.White else ScreenMuted.copy(alpha = .55f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun PlaybackSourcesDialog(
    repository: MacCmsRepository,
    original: RemoteVideo,
    current: RemoteVideo,
    requiredEpisodeNumber: Int? = null,
    onDismiss: () -> Unit,
    onSelect: (RemoteVideoDetail) -> Unit
) {
    var matches by remember { mutableStateOf(listOf(current)) }
    var completed by remember { mutableIntStateOf(0) }
    val sources = remember { repository.sources().filter { it.enabled && !it.isAdult } }
    var selecting by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var failedSources by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        firstFocus.requestFocus()
        coroutineScope {
            sources.map { source -> launch {
                try {
                    val found = repository.searchSource(source, original.title)
                    val normalize: (String) -> String = { it.filter { c -> c.isLetterOrDigit() }.lowercase() }
                    matches = (matches + found.filter { normalize(it.title) == normalize(original.title) }).distinctBy { it.id }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failedSources++
                } finally {
                    completed++
                }
            } }.forEach { it.join() }
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(760.dp).heightIn(max = 560.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF18212D)).padding(28.dp)) {
            Text("选择资源站", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("正在搜索同名剧集，选择后使用该站点的第一条线路。", color = ScreenMuted, fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            Text("$completed / ${sources.size}  ·  ${if (completed < sources.size) "正在查询普通源" else "查询完成"}${if (failedSources > 0) " · $failedSources 个站点请求失败" else ""}", color = AccentGold, fontSize = 14.sp)
            if (failure != null) Text(failure.orEmpty(), color = Color(0xFFFF9C8C), fontSize = 14.sp)
            if (selecting) Text("正在加载播放线路…", color = ScreenMuted, fontSize = 14.sp)
            Spacer(Modifier.height(16.dp))
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(matches, key = { _, item -> item.id }) { index, item ->
                    PlaybackSourceCard(
                        video = item,
                        selected = item.id == current.id,
                        modifier = Modifier.fillMaxWidth().then(if (index == 0) Modifier.focusRequester(firstFocus) else Modifier)
                    ) {
                        if (!selecting) scope.launch {
                            selecting = true
                            failure = null
                            try {
                                val resolved = repository.detail(item)
                                if (resolved.lines.firstOrNull()?.episodes.isNullOrEmpty()) failure = "该站点暂无可播放剧集"
                                else if (requiredEpisodeNumber != null && resolved.lines.first().episodes.none {
                                    episodeNumber(it.title) == requiredEpisodeNumber
                                } && !(resolved.lines.first().episodes.all { episodeNumber(it.title) == null } &&
                                    requiredEpisodeNumber in 1..resolved.lines.first().episodes.size)) {
                                    failure = "该来源没有当前播放的第 $requiredEpisodeNumber 集，请选择其他来源"
                                } else onSelect(resolved)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                failure = error.message ?: "加载失败，请重试"
                            } finally {
                                selecting = false
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            TvActionButton("关闭", onClick = onDismiss)
        }
    }
}

@Composable
private fun PlaybackSourceCard(
    video: RemoteVideo,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier.onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(when {
                focused -> Color(0xFF314052)
                selected -> Color(0xFF392D1E)
                else -> Color(0xFF202B38)
            })
            .border(if (focused) 2.dp else 1.dp,
                when { focused -> Color.White; selected -> AccentGold; else -> Color.White.copy(alpha = .10f) }, shape)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RemoteArtwork(video.posterUrl, video.title,
            Modifier.width(62.dp).height(86.dp).clip(RoundedCornerShape(6.dp)))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(video.title, color = Color.White, fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(video.sourceName,
                modifier = Modifier.clip(RoundedCornerShape(5.dp))
                    .background(Color.White.copy(alpha = .08f)).padding(horizontal = 8.dp, vertical = 4.dp),
                color = if (selected) AccentGold else Color(0xFFD6DEE8), fontSize = 12.sp,
                fontWeight = FontWeight.Medium, maxLines = 1)
            Text(listOf(video.year, video.category).filter(String::isNotBlank).joinToString(" · "),
                color = ScreenMuted, fontSize = 12.sp, maxLines = 1)
        }
        Spacer(Modifier.width(16.dp))
        Text(if (selected) "✓  当前来源" else "›",
            color = if (selected || focused) AccentGold else ScreenMuted,
            fontSize = if (selected) 12.sp else 26.sp,
            fontWeight = FontWeight.SemiBold)
    }
}
