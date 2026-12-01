package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.R
import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.PairedToggle
import com.limelight.local.search.StructuredFilterPreset

/**
 * 960dp wide high-craft VR two-pane Advanced Filter Sheet (``), inspired by `AnimeCatalogViewer`
 * `AdvancedSearchSheet` and upgraded for Quest 3S ray ergonomics:
 * - Left rail: History Presets + all [FilterGroup] dimensions with live selection count badges
 * - Right pane:
 *   - `SELECT`: 3-column large selectable chips
 *   - `MULTI`: `pairedToggle` bar (e.g. `广泛配对 broad`), optional `searchable` keyword + A-Z filter,
 *     optional `sections` horizontal tabs (e.g. 7 tag groups), 3-column multi-select chips
 *   - `TOGGLE`: crisp `WallSwitch` card
 *   - `YEAR_MONTH`: mutually exclusive Quick Relative chips + 4-column Year grid + 4x3 Month grid
 * - Sticky bottom action bar: active count summary + Reset + Save Preset + Apply CTA
 */
@Composable
internal fun SourceFilterSheet(
    title: String,
    spec: FiltersSpec,
    initialSelections: Map<String, FilterSelection>,
    presets: List<StructuredFilterPreset> = emptyList(),
    initialGroupKey: String? = null,
    onApply: (Map<String, FilterSelection>) -> Unit,
    onSavePreset: ((Map<String, FilterSelection>) -> Unit)? = null,
    onApplyPreset: ((StructuredFilterPreset) -> Unit)? = null,
    onTogglePinPreset: ((StructuredFilterPreset) -> Unit)? = null,
    onDeletePreset: ((StructuredFilterPreset) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val draft = remember(spec, initialSelections) {
        mutableStateMapOf<String, FilterSelection>().apply { putAll(initialSelections) }
    }
    val hasPresetsTab = presets.isNotEmpty() && onApplyPreset != null
    var activeRailKey by remember(spec, initialGroupKey, hasPresetsTab) {
        mutableStateOf(
            initialGroupKey?.takeIf { k -> spec.filters.any { it.key == k } }
                ?: spec.filters.firstOrNull()?.key
                ?: if (hasPresetsTab) PRESETS_RAIL_KEY else "",
        )
    }

    val firstFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    var hasSheetFocus by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        runCatching { firstFocus.requestFocus() }
        if (!hasSheetFocus) runCatching { closeFocus.requestFocus() }
    }

    val totalSelected = countActiveSourceSelections(draft)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Wall.Scrim)
            .pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(960.dp)
                .heightIn(max = 720.dp)
                .shadow(40.dp, RoundedCornerShape(Wall.RadiusXl))
                .clip(RoundedCornerShape(Wall.RadiusXl))
                .background(Wall.Sheet)
                .pointerInput(Unit) { detectTapGestures {} }
                .onFocusChanged { hasSheetFocus = it.hasFocus }
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusRestorer(firstFocus)
                .focusGroup()
                .padding(horizontal = 36.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = WallType.Head,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                RoundButton(
                    icon = WallIcons.Close,
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(closeFocus),
                    filled = true,
                )
            }

            // Two-pane body
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // Left rail (232dp)
                LazyColumn(
                    modifier = Modifier
                        .width(232.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (hasPresetsTab) {
                        item(PRESETS_RAIL_KEY) {
                            FilterRailItem(
                                label = stringResource(R.string.filter_presets_tab),
                                badgeCount = presets.size,
                                selected = activeRailKey == PRESETS_RAIL_KEY,
                                onClick = { activeRailKey = PRESETS_RAIL_KEY },
                            )
                        }
                    }
                    items(spec.filters.size, key = { spec.filters[it].key }) { idx ->
                        val group = spec.filters[idx]
                        val groupCount = selectionCountForGroup(draft, group)
                        FilterRailItem(
                            label = group.label,
                            badgeCount = groupCount,
                            selected = activeRailKey == group.key,
                            modifier = if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier,
                            onClick = { activeRailKey = group.key },
                        )
                    }
                }

                // Vertical hairline divider
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(Color.White.copy(alpha = 0.08f)),
                )

                // Right content pane
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    if (activeRailKey == PRESETS_RAIL_KEY && onApplyPreset != null) {
                        FilterPresetsPane(
                            presets = presets,
                            spec = spec,
                            onApplyPreset = {
                                onApplyPreset(it)
                                onDismiss()
                            },
                            onTogglePin = onTogglePinPreset,
                            onDelete = onDeletePreset,
                        )
                    } else {
                        val activeGroup = spec.groupByKey(activeRailKey) ?: spec.filters.firstOrNull()
                        if (activeGroup != null) {
                            when (activeGroup.kind) {
                                FilterGroupKind.SELECT -> SelectGroupPane(
                                    group = activeGroup,
                                    selectedValue = (draft[activeGroup.key] as? FilterSelection.Single)?.value,
                                    onSelect = { value ->
                                        if (value == null) draft.remove(activeGroup.key)
                                        else draft[activeGroup.key] = FilterSelection.Single(value)
                                    },
                                )
                                FilterGroupKind.MULTI -> MultiGroupPane(
                                    group = activeGroup,
                                    selectedValues = (draft[activeGroup.key] as? FilterSelection.Multi)?.values.orEmpty(),
                                    pairedToggleOn = activeGroup.pairedToggle?.let { pt ->
                                        (draft[pt.key] as? FilterSelection.Single)?.value == pt.onValue
                                    } ?: false,
                                    onToggleOption = { value ->
                                        val cur = (draft[activeGroup.key] as? FilterSelection.Multi)?.values.orEmpty()
                                        val next = if (value in cur) cur - value else cur + value
                                        if (next.isEmpty()) draft.remove(activeGroup.key)
                                        else draft[activeGroup.key] = FilterSelection.Multi(next)
                                    },
                                    onClearGroup = { draft.remove(activeGroup.key) },
                                    onPairedToggleChanged = { checked ->
                                        val pt = activeGroup.pairedToggle ?: return@MultiGroupPane
                                        if (checked) draft[pt.key] = FilterSelection.Single(pt.onValue)
                                        else draft.remove(pt.key)
                                    },
                                )
                                FilterGroupKind.TOGGLE -> ToggleGroupPane(
                                    group = activeGroup,
                                    checked = (draft[activeGroup.key] as? FilterSelection.Single)?.value == activeGroup.onValue,
                                    onCheckedChange = { checked ->
                                        if (checked) draft[activeGroup.key] = FilterSelection.Single(activeGroup.onValue)
                                        else draft.remove(activeGroup.key)
                                    },
                                )
                                FilterGroupKind.YEAR_MONTH -> YearMonthGroupPane(
                                    group = activeGroup,
                                    selectedValue = (draft[activeGroup.key] as? FilterSelection.Single)?.value,
                                    onSelect = { value ->
                                        if (value == null) draft.remove(activeGroup.key)
                                        else draft[activeGroup.key] = FilterSelection.Single(value)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Bottom sticky footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = if (totalSelected > 0) {
                        stringResource(R.string.filter_selected_count, totalSelected)
                    } else {
                        stringResource(R.string.filter_none_selected)
                    },
                    style = WallType.Caption,
                    color = if (totalSelected > 0) Wall.Accent else Wall.Text2,
                )
                Spacer(Modifier.weight(1f))
                if (totalSelected > 0) {
                    WallButton(
                        text = stringResource(R.string.filter_reset_all),
                        onClick = { draft.clear() },
                        kind = ButtonKind.Ghost,
                        small = true,
                    )
                    if (onSavePreset != null) {
                        WallButton(
                            text = stringResource(R.string.filter_save_preset),
                            onClick = { onSavePreset(draft.toMap()) },
                            kind = ButtonKind.Plain,
                            small = true,
                        )
                    }
                }
                WallButton(
                    text = stringResource(R.string.filter_apply),
                    onClick = {
                        onApply(draft.toMap())
                        onDismiss()
                    },
                    kind = ButtonKind.Primary,
                    small = true,
                )
            }
        }
    }
}

private const val PRESETS_RAIL_KEY = "__v4_presets__"

private fun selectionCountForGroup(
    draft: Map<String, FilterSelection>,
    group: FilterGroup,
): Int {
    val main = when (val s = draft[group.key]) {
        null -> 0
        is FilterSelection.Single -> if (s.value.isNotEmpty()) 1 else 0
        is FilterSelection.Multi -> s.values.size
    }
    val paired = group.pairedToggle?.let { pt ->
        if ((draft[pt.key] as? FilterSelection.Single)?.value == pt.onValue) 1 else 0
    } ?: 0
    return main + paired
}

@Composable
private fun SelectGroupPane(
    group: FilterGroup,
    selectedValue: String?,
    onSelect: (String?) -> Unit,
) {
    var filterQuery by remember(group.key) { mutableStateOf("") }
    val allOpts = remember(group) { group.allOptions() }
    val visibleOpts = remember(allOpts, filterQuery) {
        val q = filterQuery.trim()
        if (q.isEmpty()) allOpts
        else allOpts.filter { it.label.contains(q, ignoreCase = true) || it.value.contains(q, ignoreCase = true) }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (group.searchable || allOpts.size >= 20) {
            InlineCompactSearchBox(
                text = filterQuery,
                placeholder = stringResource(R.string.filter_search_options_hint),
                onTextChange = { filterQuery = it },
                onSubmit = {},
                modifier = Modifier.fillMaxWidth(),
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            if (filterQuery.isBlank() && allOpts.none { it.value.isEmpty() }) {
                item("select-all") {
                    FilterChoiceChip(
                        label = stringResource(R.string.filter_all),
                        selected = selectedValue.isNullOrEmpty(),
                        onClick = { onSelect(null) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            items(visibleOpts, key = { it.value }) { opt ->
                val isSelected = if (opt.value.isEmpty()) selectedValue.isNullOrEmpty() else selectedValue == opt.value
                FilterChoiceChip(
                    label = opt.label,
                    count = opt.count,
                    selected = isSelected,
                    onClick = { onSelect(opt.value.takeIf { it.isNotEmpty() }) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun MultiGroupPane(
    group: FilterGroup,
    selectedValues: List<String>,
    pairedToggleOn: Boolean,
    onToggleOption: (String) -> Unit,
    onClearGroup: () -> Unit,
    onPairedToggleChanged: (Boolean) -> Unit,
) {
    val selectedSet = remember(selectedValues) { selectedValues.toSet() }
    var activeSectionIndex by remember(group.key) { mutableIntStateOf(0) }
    var searchText by remember(group.key) { mutableStateOf("") }
    var letterFilter by remember(group.key) { mutableStateOf<String?>(null) }

    val hasSections = group.sections.isNotEmpty()
    val safeSecIdx = activeSectionIndex.coerceIn(0, (group.sections.size - 1).coerceAtLeast(0))
    val baseOptions = remember(group, hasSections, safeSecIdx, searchText) {
        when {
            searchText.isNotBlank() -> group.allOptions()
            hasSections -> group.sections[safeSecIdx].options
            else -> group.options
        }
    }
    val visibleOptions = remember(baseOptions, searchText, letterFilter) {
        val q = searchText.trim()
        val byQuery = if (q.isEmpty()) baseOptions else {
            baseOptions.filter { it.label.contains(q, ignoreCase = true) || it.value.contains(q, ignoreCase = true) }
        }
        val bucket = letterFilter
        if (bucket == null) byQuery else byQuery.filter { matchesAlphaBucket(it.label, bucket) }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Top pairedToggle bar (e.g., 广泛配对 broad=on) + selected count summary
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val pt: PairedToggle? = group.pairedToggle
            if (pt != null) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Wall.Surface)
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = pt.label,
                            style = WallType.Caption.copy(fontWeight = FontWeight.SemiBold),
                            color = Wall.Text,
                            maxLines = 1,
                        )
                        if (!pt.hint.isNullOrBlank()) {
                            Text(
                                text = pt.hint,
                                style = WallType.Caption.copy(fontSize = 18.sp, lineHeight = 23.sp),
                                color = Wall.Text2,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    WallSwitch(checked = pairedToggleOn, onToggle = onPairedToggleChanged)
                }
            } else {
                Text(
                    text = if (selectedSet.isNotEmpty()) {
                        stringResource(R.string.filter_selected_count, selectedSet.size)
                    } else {
                        group.label
                    },
                    style = WallType.Caption,
                    color = if (selectedSet.isNotEmpty()) Wall.Accent else Wall.Text2,
                    modifier = Modifier.weight(1f),
                )
            }

            if (selectedSet.isNotEmpty()) {
                ActionStripPill(
                    label = stringResource(R.string.filter_reset),
                    icon = WallIcons.Restart,
                    accent = false,
                    onClick = onClearGroup,
                )
            }
        }

        // Searchable quick filter bar + A-Z / CJK quick bucket chips (great for 65 brands!)
        if (group.searchable || group.allOptions().size >= 24) {
            InlineCompactSearchBox(
                text = searchText,
                placeholder = stringResource(R.string.filter_search_options_hint),
                onTextChange = {
                    searchText = it
                    if (it.isNotBlank()) letterFilter = null
                },
                onSubmit = {},
                modifier = Modifier.fillMaxWidth(),
            )
            if (searchText.isBlank() && !hasSections) {
                val buckets = listOf(null to stringResource(R.string.filter_all), "A-G" to "A–G", "H-N" to "H–N", "O-Z" to "O–Z", "CJK" to "中文/其他")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(buckets, key = { it.first ?: "all" }) { (bucketKey, bucketLabel) ->
                        CompactFilterPill(
                            text = bucketLabel,
                            selected = letterFilter == bucketKey,
                            onClick = { letterFilter = bucketKey },
                        )
                    }
                }
            }
        }

        // Section tabs (e.g. 7 tag groups)
        if (hasSections && searchText.isBlank()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(group.sections.size, key = { group.sections[it].id }) { idx ->
                    val sec = group.sections[idx]
                    val secSelectedCount = sec.options.count { it.value in selectedSet }
                    val tabText = if (secSelectedCount > 0) "${sec.label} ($secSelectedCount)" else sec.label
                    CompactFilterPill(
                        text = tabText,
                        selected = idx == safeSecIdx,
                        onClick = { activeSectionIndex = idx },
                    )
                }
            }
        }

        // 3-column multi-select chip grid
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            items(visibleOptions, key = { it.value }) { opt ->
                FilterChoiceChip(
                    label = opt.label,
                    count = opt.count,
                    selected = opt.value in selectedSet,
                    onClick = { onToggleOption(opt.value) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun matchesAlphaBucket(label: String, bucket: String): Boolean {
    val first = label.trim().firstOrNull()?.uppercaseChar() ?: return false
    return when (bucket) {
        "A-G" -> first in 'A'..'G'
        "H-N" -> first in 'H'..'N'
        "O-Z" -> first in 'O'..'Z'
        "CJK" -> first !in 'A'..'Z'
        else -> true
    }
}

@Composable
private fun ToggleGroupPane(
    group: FilterGroup,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val activeLabel = group.options.firstOrNull { it.value == group.onValue }?.label ?: group.label
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Wall.Radius))
            .background(Wall.Surface)
            .padding(horizontal = 24.dp, vertical = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = activeLabel, style = WallType.Label, color = Wall.Text)
        }
        WallSwitch(checked = checked, onToggle = onCheckedChange)
    }
}

@Composable
private fun YearMonthGroupPane(
    group: FilterGroup,
    selectedValue: String?,
    onSelect: (String?) -> Unit,
) {
    val quickValues = remember(group.options) { group.options.mapTo(HashSet()) { it.value } }
    val selectedYear = remember(selectedValue) {
        selectedValue?.let { v ->
            Regex("""^(\d{4})(?:-(\d{2}))?$""").matchEntire(v)?.groupValues?.get(1)?.toIntOrNull()
        }
    }
    val selectedMonth = remember(selectedValue) {
        selectedValue?.let { v ->
            Regex("""^\d{4}-(\d{2})$""").matchEntire(v)?.groupValues?.get(1)?.toIntOrNull()
        }
    }
    val range = group.yearRange
    val years = remember(range) {
        val maxY = range?.max ?: 2026
        val minY = range?.min ?: 2000
        (maxY downTo minY).toList()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        if (group.options.isNotEmpty()) {
            item("ym-quick") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.filter_year_quick),
                        style = WallType.Caption,
                        color = Wall.Text2,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (group.options.none { it.value.isEmpty() }) {
                            item("ym-any") {
                                FilterChoiceChip(
                                    label = stringResource(R.string.filter_all),
                                    selected = selectedValue.isNullOrEmpty(),
                                    onClick = { onSelect(null) },
                                )
                            }
                        }
                        items(group.options, key = { it.value }) { opt ->
                            val isSel = if (opt.value.isEmpty()) selectedValue.isNullOrEmpty()
                            else selectedValue == opt.value && opt.value in quickValues
                            FilterChoiceChip(
                                label = opt.label,
                                selected = isSel,
                                onClick = { onSelect(opt.value.takeIf { it.isNotEmpty() }) },
                            )
                        }
                    }
                }
            }
        }

        if (group.allowMonth && selectedYear != null) {
            item("ym-months") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "${stringResource(R.string.filter_year_fmt, selectedYear)} · ${stringResource(R.string.filter_month_exact)}",
                        style = WallType.Caption,
                        color = Wall.Accent,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FilterChoiceChip(
                            label = stringResource(R.string.filter_whole_year),
                            selected = selectedMonth == null,
                            onClick = { onSelect(selectedYear.toString()) },
                            modifier = Modifier.weight(1f),
                        )
                        for (m in 1..3) {
                            FilterChoiceChip(
                                label = stringResource(R.string.filter_month_fmt, m),
                                selected = selectedMonth == m,
                                onClick = { onSelect("%04d-%02d".format(selectedYear, m)) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    for (rowStart in listOf(4, 8)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            for (m in rowStart until rowStart + 4) {
                                FilterChoiceChip(
                                    label = stringResource(R.string.filter_month_fmt, m),
                                    selected = selectedMonth == m,
                                    onClick = { onSelect("%04d-%02d".format(selectedYear, m)) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FilterChoiceChip(
                            label = stringResource(R.string.filter_month_fmt, 12),
                            selected = selectedMonth == 12,
                            onClick = { onSelect("%04d-12".format(selectedYear)) },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.weight(3f))
                    }
                }
            }
        }

        item("ym-years-header") {
            Text(
                text = stringResource(R.string.filter_year_exact),
                style = WallType.Caption,
                color = Wall.Text2,
            )
        }
        items(years.chunked(4), key = { "yrow:${it.first()}" }) { yearRow ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (y in yearRow) {
                    FilterChoiceChip(
                        label = stringResource(R.string.filter_year_fmt, y),
                        selected = selectedYear == y,
                        onClick = { onSelect(y.toString()) },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(4 - yearRow.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun FilterPresetsPane(
    presets: List<StructuredFilterPreset>,
    spec: FiltersSpec,
    onApplyPreset: (StructuredFilterPreset) -> Unit,
    onTogglePin: ((StructuredFilterPreset) -> Unit)?,
    onDelete: ((StructuredFilterPreset) -> Unit)?,
) {
    if (presets.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.filter_presets_empty),
                style = WallType.Body,
                color = Wall.Text2,
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(presets, key = { it.id }) { preset ->
            val summary = remember(preset, spec) { formatSourcePresetSummary(preset, spec) }
            val src = remember { MutableInteractionSource() }
            val hovered by rememberRayHover(src)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 68.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (hovered) Wall.SurfaceHi else Wall.Surface)
                    .ray(src) { onApplyPreset(preset) }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = if (preset.pinned) WallIcons.HeartFilled else WallIcons.Clock,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = if (preset.pinned) Wall.Accent else Wall.Text2,
                )
                Text(
                    text = summary,
                    style = WallType.Caption.copy(fontSize = 22.sp, fontWeight = FontWeight.Medium),
                    color = Wall.Text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onTogglePin != null) {
                    ActionStripPill(
                        label = stringResource(if (preset.pinned) R.string.filter_preset_unpin else R.string.filter_preset_pin),
                        icon = if (preset.pinned) WallIcons.HeartFilled else WallIcons.Heart,
                        accent = preset.pinned,
                        onClick = { onTogglePin(preset) },
                    )
                }
                if (onDelete != null) {
                    ActionStripPill(
                        label = stringResource(R.string.filter_preset_delete),
                        icon = WallIcons.Trash,
                        accent = false,
                        onClick = { onDelete(preset) },
                    )
                }
            }
        }
    }
}
