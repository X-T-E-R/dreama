package com.limelight.local.wall

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.limelight.R
import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterGroupKind
import com.limelight.local.media.FilterOption
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.ResolvedSourceScope
import com.limelight.local.search.StructuredFilterPreset

/** Counts total active selections across groups and paired toggles. */
internal fun countActiveSourceSelections(
    selections: Map<String, FilterSelection>,
): Int = selections.values.sumOf { sel ->
    when (sel) {
        is FilterSelection.Single -> if (sel.value.isNotEmpty()) 1 else 0
        is FilterSelection.Multi -> sel.values.size
    }
}

/** Formats a human-readable summary label for a [StructuredFilterPreset]. */
internal fun formatSourcePresetSummary(
    preset: StructuredFilterPreset,
    spec: FiltersSpec?,
): String {
    if (!preset.label.isNullOrBlank()) return preset.label
    val parts = ArrayList<String>(4)
    if (preset.query.isNotBlank()) parts += "「${preset.query}」"
    if (preset.sort != null) {
        val sortLabel = spec?.sorts?.firstOrNull { it.value == preset.sort }?.label ?: preset.sort
        parts += sortLabel
    }
    for ((k, sel) in preset.selections) {
        val group = spec?.groupByKey(k)
        when (sel) {
            is FilterSelection.Single -> {
                val paired = spec?.pairedToggleByKey(k)
                if (paired != null) {
                    parts += paired.label
                } else {
                    val optLabel = group?.allOptions()?.firstOrNull { it.value == sel.value }?.label ?: sel.value
                    parts += optLabel
                }
            }
            is FilterSelection.Multi -> {
                val labels = sel.values.map { v ->
                    group?.allOptions()?.firstOrNull { it.value == v }?.label ?: v
                }
                if (labels.size <= 2) {
                    parts.addAll(labels)
                } else {
                    parts += "${labels.first()}+${labels.size - 1}"
                }
            }
        }
        if (parts.size >= 3) break
    }
    return parts.joinToString(" · ").ifBlank { preset.id.take(24) }
}

/**
 * Compact VR-ergonomic filter/sort/search pill bar for `GridScreen` (``).
 * Lives in the right half of the Grid header so the header no longer wastes 65% blank space.
 */
@Composable
internal fun SourceGridControlRow(
    resolvedScope: ResolvedSourceScope?,
    queryText: String,
    activeSort: String?,
    activeSelections: Map<String, FilterSelection>,
    hideWatched: Boolean,
    onQueryChange: (String) -> Unit,
    onQuerySubmit: (String) -> Unit,
    onOpenSortSheet: () -> Unit,
    onOpenQuickSelectGroup: (FilterGroup) -> Unit,
    onOpenFilterSheet: () -> Unit,
    onToggleHideWatched: () -> Unit,
    onOpenGlobalSearchForSource: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val spec = resolvedScope?.filtersSpec ?: FiltersSpec.EMPTY
    val activeFilterCount = remember(activeSelections) { countActiveSourceSelections(activeSelections) }
    val showInlineQuery = resolvedScope?.supportsBrowseQuery == true ||
        resolvedScope?.supportsSearchWithFilters == true
    val fallbackSearchAction = onOpenGlobalSearchForSource.takeIf {
        !showInlineQuery && resolvedScope?.supportsSearch == true
    }
    val quickSelectGroup = remember(spec.filters) {
        spec.filters.firstOrNull { it.kind == FilterGroupKind.SELECT && it.options.isNotEmpty() }
    }
    val sortLabel = remember(spec.sorts, activeSort, spec.defaultSort) {
        val eff = activeSort ?: spec.defaultSort
        spec.sorts.firstOrNull { it.value == eff }?.label
            ?: spec.sorts.firstOrNull()?.label
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showInlineQuery) {
            InlineCompactSearchBox(
                text = queryText,
                placeholder = stringResource(R.string.browse_search_hint),
                onTextChange = onQueryChange,
                onSubmit = onQuerySubmit,
                modifier = Modifier.widthIn(min = 210.dp, max = 260.dp),
            )
        } else if (fallbackSearchAction != null) {
            CompactFilterPill(
                text = stringResource(R.string.search_this_source),
                icon = WallIcons.Search,
                selected = false,
                onClick = fallbackSearchAction,
            )
        }

        if (quickSelectGroup != null && resolvedScope?.hasFiltersCapability == true) {
            val selectedVal = (activeSelections[quickSelectGroup.key] as? FilterSelection.Single)?.value
            val quickLabel = selectedVal?.let { v ->
                quickSelectGroup.allOptions().firstOrNull { it.value == v }?.label
            } ?: quickSelectGroup.label
            CompactFilterPill(
                text = quickLabel,
                trailing = WallIcons.ChevD,
                selected = !selectedVal.isNullOrEmpty(),
                onClick = { onOpenQuickSelectGroup(quickSelectGroup) },
            )
        }

        if (spec.sorts.isNotEmpty() && resolvedScope?.hasFiltersCapability == true) {
            CompactFilterPill(
                text = sortLabel ?: stringResource(R.string.lib_sort_sheet_title),
                trailing = WallIcons.ChevD,
                selected = activeSort != null && activeSort != spec.defaultSort,
                onClick = onOpenSortSheet,
            )
        }

        if (spec.filters.isNotEmpty() && resolvedScope?.hasFiltersCapability == true) {
            CompactFilterPill(
                text = if (activeFilterCount > 0) {
                    stringResource(R.string.filter_btn_count, activeFilterCount)
                } else {
                    stringResource(R.string.filter_btn)
                },
                icon = WallIcons.Sliders,
                selected = activeFilterCount > 0,
                onClick = onOpenFilterSheet,
            )
        }

        if (resolvedScope?.supportsHideWatched != false) {
            CompactFilterPill(
                text = stringResource(R.string.filter_hide_watched),
                icon = WallIcons.Eye,
                selected = hideWatched,
                onClick = onToggleHideWatched,
            )
        }
    }
}

/**
 * Row 2 active criteria + structured preset strip shown only when filters/query are active
 * or persisted presets exist for this `(sourceId, scope)`.
 */
@Composable
internal fun SourceActiveCriteriaAndPresetsStrip(
    spec: FiltersSpec,
    query: String,
    activeSort: String?,
    activeSelections: Map<String, FilterSelection>,
    presets: List<StructuredFilterPreset>,
    reconciliationHint: String?,
    onClearQuery: () -> Unit,
    onRemoveSelectionValue: (key: String, value: String?) -> Unit,
    onResetAll: () -> Unit,
    onSavePreset: () -> Unit,
    onApplyPreset: (StructuredFilterPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chips = remember(spec, query, activeSelections) {
        buildList {
            if (query.isNotBlank()) {
                add(ActiveCriteriaChip(key = "__query__", value = query, label = "「$query」"))
            }
            for ((k, sel) in activeSelections) {
                val group = spec.groupByKey(k)
                val paired = spec.pairedToggleByKey(k)
                when (sel) {
                    is FilterSelection.Single -> {
                        val label = when {
                            paired != null -> paired.label
                            group != null -> {
                                val optLabel = group.allOptions().firstOrNull { it.value == sel.value }?.label
                                    ?: formatYearMonthValue(sel.value)
                                if (group.kind == FilterGroupKind.TOGGLE) group.label else "${group.label}: $optLabel"
                            }
                            else -> "$k: ${sel.value}"
                        }
                        add(ActiveCriteriaChip(key = k, value = sel.value, label = label))
                    }
                    is FilterSelection.Multi -> {
                        for (v in sel.values) {
                            val optLabel = group?.allOptions()?.firstOrNull { it.value == v }?.label ?: v
                            add(ActiveCriteriaChip(key = k, value = v, label = optLabel))
                        }
                    }
                }
            }
        }
    }
    val hasAnyCriteria = chips.isNotEmpty() || (activeSort != null && activeSort != spec.defaultSort)
    if (!hasAnyCriteria && presets.isEmpty() && reconciliationHint == null) return

    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Wall.Margin),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(chips, key = { "${it.key}:${it.value}" }) { chip ->
            RemovableCriteriaPill(
                label = chip.label,
                onRemove = {
                    if (chip.key == "__query__") onClearQuery()
                    else onRemoveSelectionValue(chip.key, chip.value)
                },
            )
        }
        if (hasAnyCriteria) {
            item("reset-all") {
                ActionStripPill(
                    label = stringResource(R.string.filter_reset),
                    icon = WallIcons.Restart,
                    accent = false,
                    onClick = onResetAll,
                )
            }
            item("save-preset") {
                ActionStripPill(
                    label = stringResource(R.string.filter_save_preset),
                    icon = WallIcons.Heart,
                    accent = true,
                    onClick = onSavePreset,
                )
            }
        }
        if (presets.isNotEmpty()) {
            items(presets.take(3), key = { "preset:${it.id}" }) { preset ->
                val summary = remember(preset, spec) { formatSourcePresetSummary(preset, spec) }
                ActionStripPill(
                    label = summary,
                    icon = WallIcons.Clock,
                    accent = preset.pinned,
                    onClick = { onApplyPreset(preset) },
                )
            }
        }
        if (!reconciliationHint.isNullOrBlank()) {
            item("reconcile-hint") {
                Text(
                    text = reconciliationHint,
                    style = WallType.Caption.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = Wall.Accent,
                    maxLines = 1,
                )
            }
        }
    }
}

private data class ActiveCriteriaChip(
    val key: String,
    val value: String,
    val label: String,
)

internal fun formatYearMonthValue(raw: String): String {
    val ym = Regex("""^(\d{4})-(\d{2})$""").matchEntire(raw)
    if (ym != null) {
        val y = ym.groupValues[1]
        val m = ym.groupValues[2].toIntOrNull() ?: return raw
        return "${y}年${m}月"
    }
    if (Regex("""^\d{4}$""").matches(raw)) {
        return "${raw}年"
    }
    return raw
}

/**
 * Simple large-target sort picker sheet for plugin `FiltersSpec.sorts`.
 */
@Composable
internal fun SourceSortSheet(
    sorts: List<FilterOption>,
    selectedSort: String?,
    defaultSort: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val effective = selectedSort ?: defaultSort ?: sorts.firstOrNull()?.value
    LibraryModalSheet(
        title = stringResource(R.string.lib_sort_sheet_title),
        width = 620.dp,
        onDismiss = onDismiss,
    ) { firstItemFocus ->
        LazyColumn(
            modifier = Modifier.heightIn(max = 460.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(sorts.size, key = { sorts[it].value }) { idx ->
                val opt = sorts[idx]
                LibrarySheetCheckRow(
                    label = opt.label,
                    sub = null,
                    lead = null,
                    selected = opt.value == effective,
                    subDanger = false,
                    modifier = if (idx == 0) Modifier.focusRequester(firstItemFocus) else Modifier,
                    onClick = { onSelect(opt.value) },
                )
            }
        }
    }
}
