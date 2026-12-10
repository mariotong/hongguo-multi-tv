package dev.margbug.mydouyin.tv.ui

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.margbug.mydouyin.tv.core.Aspect
import dev.margbug.mydouyin.tv.core.ChannelKind
import dev.margbug.mydouyin.tv.core.ChannelTab
import dev.margbug.mydouyin.tv.core.DramaTopic
import dev.margbug.mydouyin.tv.core.FeedPage
import dev.margbug.mydouyin.tv.core.MediaCard
import dev.margbug.mydouyin.tv.core.Mode
import dev.margbug.mydouyin.tv.core.Shelf
import dev.margbug.mydouyin.tv.ui.theme.TvColors

@OptIn(ExperimentalFoundationApi::class)
private val ColumnPivot = PivotSpec(0.42f)


/** What a channel shows depends on its kind (contract §5 ChannelTab). */
@Composable
fun ChannelPane(vm: AppViewModel, tab: ChannelTab) {
    when {
        tab.kind == ChannelKind.SOURCES -> SourcesPane(vm)
        tab.kind == ChannelKind.DISK -> DiskPane(vm)
        tab.kind == ChannelKind.LIVE && vm.mode == Mode.TVBOX -> LivePane(vm)
        else -> FeedContent(vm, vm.feedKey(vm.mode, tab.id), tab, vm.feeds[vm.feedKey(vm.mode, tab.id)])
    }
}

@Composable
private fun TopicGrid(topics: List<DramaTopic>, onSelect: (String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (topics.isEmpty()) {
            StatusMessage("当前平台暂无分类")
            return@Column
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(145.dp), modifier = Modifier.fillMaxSize().focusRestorer(),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(topics, key = { it.id }) { topic ->
                TvSurface(onClick = { onSelect(topic.id) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalArrangement = Arrangement.Center) {
                        Text(topic.title, maxLines = 2, style = MaterialTheme.typography.titleSmall)
                        if (topic.count > 0) Text("${topic.count} 部", color = TvColors.textDim,
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedContent(vm: AppViewModel, key: String, tab: ChannelTab, state: FeedState?) {
    if (state == null) return StatusMessage("加载中…")
    when (val load = state.load) {
        Load.Loading -> StatusMessage("加载中…")
        is Load.Failed -> ErrorPane(vm, load.error) { vm.reloadFeed() }
        is Load.Ready -> {
            GridFeed(vm, key, tab, load.value, state)
        }
    }
}

/** Faded poster behind the hero header; it follows the debounced focused card. */
@Composable
fun HeroBackdrop(vm: AppViewModel) {
    val hero = vm.hero ?: return
    Crossfade(hero, label = "backdrop") { card ->
        Box(Modifier.fillMaxSize()) {
            Cover(LocalCoverUrl.current(card), Modifier.fillMaxWidth(0.68f).fillMaxHeight(0.62f).align(Alignment.TopEnd), alpha = 0.55f)
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0.25f to Color.Black, 0.6f to Color(0x99000000), 1f to Color.Transparent)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.3f to Color.Transparent, 0.62f to Color.Black)))
        }
    }
}

/**
 * One titled part of a feed's grid: a shelf, or the page's own cards ([shelf] null). [start] is
 * the index of its first card among [FeedPage.gridCards].
 */
private class GridSection(val shelf: Shelf?, val title: String, val aspect: Aspect, val cards: List<MediaCard>, val start: Int)

/** Every card of the page in grid order, its shelves' then its own; focus keys and saved focus index into it. */
internal fun FeedPage.gridCards(): List<MediaCard> = shelves.flatMap { it.items } + items

private fun gridSections(page: FeedPage, vertical: Boolean): List<GridSection> {
    val out = ArrayList<GridSection>()
    var start = 0
    fun add(shelf: Shelf?, title: String, cards: List<MediaCard>, aspect: Aspect) {
        if (cards.isEmpty()) return
        out += GridSection(shelf, title, aspect, cards, start)
        start += cards.size
    }
    page.shelves.forEach { add(it, it.title, it.items, if (vertical && it.aspect == Aspect.LANDSCAPE) Aspect.VERTICAL else it.aspect) }
    // A vertical mode's lists are portrait, unless they hold landscape videos (Douyin's 精选).
    val first = page.items.firstOrNull()
    val ownAspect = if (vertical && first?.aspect != Aspect.LANDSCAPE) Aspect.VERTICAL else first?.aspect ?: Aspect.LANDSCAPE
    add(null, if (out.isEmpty()) "" else "猜你喜欢", page.items, ownAspect)
    return out
}

/**
 * Filterable, paging grid: 4 landscape or 6 portrait cards per row. Shelves are titled sections of
 * it, each paging on when its end comes into view, so nothing scrolls sideways.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridFeed(vm: AppViewModel, key: String, tab: ChannelTab, page: FeedPage, state: FeedState) {
    val isTv = LocalIsTv.current
    val mode = vm.mode
    val sections = remember(page, mode) { gridSections(page, mode.vertical) }
    val cards = remember(page) { page.gridCards() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (page.sourceLabel.isNotBlank()) {
                Text(page.sourceLabel, style = MaterialTheme.typography.labelMedium, color = TvColors.textDim, modifier = Modifier.weight(1f).align(Alignment.CenterVertically))
            }
            if (mode == Mode.HONGGUO) {
                PillButton("列表", { vm.showHongguoAsFeed(false) }, selected = !vm.hongguoFeed)
                PillButton("Feed", { vm.showHongguoAsFeed(true) }, selected = vm.hongguoFeed)
            }
            if (mode == Mode.PINEDRAMA) {
                PillButton("🔍 搜索", { vm.showPage(Page.SEARCH) })
                PillButton(vm.dramaTranslateMode.label, { vm.toggleDramaTranslate() }, selected = vm.dramaTranslateMode != dev.margbug.mydouyin.tv.core.DramaTranslateMode.OFF)
            }
            PillButton("刷新", { vm.refreshFeed() })
        }
        if (page.stale) {
            Text("片源暂时无法刷新，正在显示上次保存的片单", color = TvColors.textDim,
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 6.dp))
        }
        if (page.filters.isNotEmpty()) {
            Column(Modifier.padding(bottom = 8.dp).focusRestorer(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                page.filters.forEach { group ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(group.label, style = MaterialTheme.typography.labelMedium, color = TvColors.textDim, modifier = Modifier.width(56.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp, horizontal = 4.dp)) {
                            items(group.options, key = { it.value }) { opt ->
                                val selected = (state.filter[group.key] ?: group.options.first().value) == opt.value
                                PillButton(opt.label, { vm.setFilter(group.key, opt.value) }, selected = selected)
                            }
                        }
                    }
                }
            }
        }
        if (page.sourceError.isNotBlank()) {
            StatusMessage(page.sourceError)
            return@Column
        }
        if (mode == Mode.PINEDRAMA && tab.id == "categories") {
            if (state.filter["category"].isNullOrBlank()) {
                TopicGrid(page.dramaTopics) { vm.setFilter("category", it) }
                return@Column
            }
            PillButton("返回分类", { vm.setFilter("category", "") }, modifier = Modifier.padding(bottom = 8.dp))
        }
        if (state.refreshError.isNotEmpty()) {
            Text("${state.refreshError} · 显示上次片单", color = TvColors.textDim, modifier = Modifier.padding(bottom = 8.dp))
        }
        if (cards.isEmpty()) {
            val authTabs = setOf("subs", "follow", "following", "dynamic", "favorites", "likes", "history")
            val signedIn = vm.modes.firstOrNull { it.id == mode }?.signedIn == true || vm.auth.modes[mode.id]?.signedIn == true
            if (mode != Mode.HONGGUO && tab.id in authTabs && !signedIn) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("尚未登录 ${mode.fallbackLabel}，登录后可查看「${tab.title}」", style = MaterialTheme.typography.titleMedium, color = TvColors.textDim)
                        PillButton("去登录", { vm.startLogin(mode) })
                    }
                }
            } else {
                StatusMessage("这里还没有内容")
            }
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val portraitPerRow = if (isTv) 6 else tabletColumns(maxWidth - 12.dp, cardWidth(Aspect.VERTICAL), 16.dp)
            val landscapePerRow = if (isTv) 4 else tabletColumns(maxWidth - 12.dp, cardWidth(Aspect.LANDSCAPE), 16.dp)
            // A portrait card spans landscapePerRow cells and a landscape one portraitPerRow, so both keep their width.
            val cells = portraitPerRow * landscapePerRow
            fun perRow(s: GridSection) = if (s.aspect == Aspect.LANDSCAPE) landscapePerRow else portraitPerRow
            // Grid index of each section's first card, past the titles and loading rows before it.
            val firstAt = IntArray(sections.size)
            var n = 0
            sections.forEachIndexed { k, s ->
                if (s.title.isNotEmpty()) n++
                firstAt[k] = n
                n += s.cards.size
                if (s.shelf != null && s.shelf.id in state.loadingShelves) n++
            }
            fun sectionOf(i: Int) = sections.indexOfLast { it.start <= i }
            fun gridIndex(i: Int) = sectionOf(i).let { k -> firstAt[k] + i - sections[k].start }
            /** The grid index to scroll to so card [i] shows with the row above it. */
            fun rowAbove(i: Int): Int {
                val k = sectionOf(i)
                val j = i - sections[k].start
                return (firstAt[k] + j - j % perRow(sections[k]) - perRow(sections[k])).coerceAtLeast(0)
            }
            val grid = rememberLazyGridState(initialFirstVisibleItemIndex = remember(key) { vm.feedFocusIndex(key)?.takeIf { it in cards.indices }?.let(::rowAbove) ?: 0 })
            // A card to refocus that is scrolled out of the grid is brought in, so it can take focus.
            val restoreAt = vm.restoreFocusKey?.takeIf { it.startsWith("$key/grid/") }?.substringAfterLast('/')?.toIntOrNull()
            LaunchedEffect(restoreAt, cells) {
                if (restoreAt == null || restoreAt !in cards.indices) return@LaunchedEffect
                if (grid.layoutInfo.visibleItemsInfo.none { it.index == gridIndex(restoreAt) }) grid.scrollToItem(rowAbove(restoreAt))
            }
            if (page.hasMore && !state.loadingMore && state.loadMoreError.isEmpty()) {
                LaunchedEffect(grid, key, page.nextCursor, cells, n) {
                    snapshotFlow {
                        val layout = grid.layoutInfo
                        val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index
                        layout.totalItemsCount >= n && nearGridEnd(lastVisible, n, portraitPerRow)
                    }.collect { nearEnd ->
                        if (nearEnd) vm.loadMore(mode, tab.id)
                    }
                }
            }
            val pagedShelves = sections.filter { s -> s.shelf != null && s.shelf.hasMore && s.shelf.cursor.isNotEmpty() && s.shelf.id !in state.loadingShelves }
            if (pagedShelves.isNotEmpty()) {
                LaunchedEffect(grid, key, sections, state.loadingShelves) {
                    snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }.collect { lastVisible ->
                        pagedShelves.forEach { s ->
                            if (lastVisible >= gridIndex(s.start + s.cards.size - 1) - perRow(s)) vm.loadMoreShelf(mode, tab.id, s.shelf!!.id)
                        }
                    }
                }
            }
            CompositionLocalProvider(LocalBringIntoViewSpec provides ColumnPivot) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(cells),
                    modifier = Modifier.fillMaxSize().focusRestorer(),
                    state = grid,
                    contentPadding = PaddingValues(top = 10.dp, bottom = if (isTv) 120.dp else 20.dp, start = 6.dp, end = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    sections.forEach { s ->
                        val sectionId = s.shelf?.id ?: "__own__"
                        if (s.title.isNotEmpty()) {
                            item(key = "__title__$sectionId", span = { GridItemSpan(cells) }) { SectionTitle(s.title, Modifier.padding(top = 8.dp)) }
                        }
                        val span = cells / perRow(s)
                        itemsIndexed(s.cards, key = { j, c -> "${c.source.id}:${c.id}:${s.start + j}" }, span = { _, _ -> GridItemSpan(span) }) { j, card ->
                            val i = s.start + j
                            val focusKey = "$key/grid/${card.id}/$i"
                            MediaCardView(
                                card = card,
                                aspect = s.aspect,
                                width = null,
                                onClick = { vm.openCard(card, cards, key) },
                                onFocused = {
                                    vm.onCardFocused(card, focusKey)
                                    if (isTv && s.shelf == null && nearGridEnd(j, s.cards.size, perRow(s))) vm.loadMore(mode, tab.id)
                                },
                                restoreFocus = vm.restoreFocusKey == focusKey || (i == 0 && vm.restoreFocusKey == FOCUS_FIRST),
                                onRestored = { vm.restoreFocusKey = null },
                                blockRightFocus = isTv && ((j + 1) % perRow(s) == 0 || j == s.cards.lastIndex),
                            )
                        }
                        if (s.shelf != null && s.shelf.id in state.loadingShelves) {
                            item(key = "__loading__$sectionId", span = { GridItemSpan(cells) }) {
                                Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                                    Text("加载中…", style = MaterialTheme.typography.bodyMedium, color = TvColors.textDim)
                                }
                            }
                        }
                    }
                    if (state.loadingMore) {
                        item(key = "__loading_more__", span = { GridItemSpan(cells) }) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                                Text("正在加载更多…", style = MaterialTheme.typography.bodyMedium, color = TvColors.textDim)
                            }
                        }
                    } else if (page.hasMore && state.loadMoreError.isNotEmpty()) {
                        item(key = "__load_more_error__", span = { GridItemSpan(cells) }) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                                PillButton("加载更多失败（${state.loadMoreError}）· 点击重试", { vm.loadMore(mode, tab.id) })
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun tabletColumns(width: Dp, cardWidth: Dp, spacing: Dp): Int =
    ((width + spacing) / (cardWidth + spacing)).toInt().coerceAtLeast(1)

internal fun nearGridEnd(lastVisible: Int?, total: Int, columns: Int): Boolean =
    lastVisible != null && total > 0 && lastVisible >= total - columns * 2
