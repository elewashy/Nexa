package com.elewashy.nexa.feature.adblock.domain.usecase

import android.util.Log
import com.elewashy.nexa.core.storage.AppPreferences
import com.elewashy.nexa.feature.adblock.data.AdBlockRepository
import com.elewashy.nexa.feature.adblock.data.engine.FilterRuleSyntax
import com.elewashy.nexa.feature.adblock.domain.model.FilterListInfo
import com.elewashy.nexa.feature.adblock.domain.model.FilterListState
import com.elewashy.nexa.feature.adblock.domain.model.FilterUpdateInterval
import com.elewashy.nexa.feature.adblock.domain.model.RuleKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Outcome of a user-requested filter update, ready to be shown. */
sealed interface FilterUpdateOutcome {
    data object UpToDate : FilterUpdateOutcome
    data class Updated(val lists: Int) : FilterUpdateOutcome
    data class PartiallyFailed(val failed: Int) : FilterUpdateOutcome
    data object Failed : FilterUpdateOutcome
}

/** Checks every enabled list now (conditional requests) and recompiles when something changed. */
class UpdateFilterListsUseCase @Inject constructor(
    private val adBlockRepository: AdBlockRepository,
    private val appPreferences: AppPreferences,
) {
    suspend operator fun invoke(): FilterUpdateOutcome {
        val interval = FilterUpdateInterval.fromStoredValue(appPreferences.filterUpdateIntervalHours.first())
        return try {
            val result = adBlockRepository.refresh(interval.intervalMs, force = true)
            when {
                result.failed > 0 -> FilterUpdateOutcome.PartiallyFailed(result.failed)
                result.updated > 0 -> FilterUpdateOutcome.Updated(result.updated)
                else -> FilterUpdateOutcome.UpToDate
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Filter update failed", e)
            FilterUpdateOutcome.Failed
        }
    }

    private companion object {
        const val TAG = "UpdateFilterLists"
    }
}

/** When the filters were last checked and when the next automatic check is due. */
data class FilterUpdateSchedule(
    val interval: FilterUpdateInterval,
    val lastUpdatedAt: Long,
    val nextCheckAt: Long?,
)

class ObserveFilterUpdateScheduleUseCase @Inject constructor(
    private val appPreferences: AppPreferences,
) {
    operator fun invoke(lists: Flow<List<FilterListInfo>>): Flow<FilterUpdateSchedule> = combine(
        appPreferences.filterUpdateIntervalHours.map(FilterUpdateInterval::fromStoredValue),
        lists,
    ) { interval, all -> schedule(interval, all) }

    companion object {
        fun schedule(interval: FilterUpdateInterval, lists: List<FilterListInfo>): FilterUpdateSchedule {
            val enabled = lists.filter { it.enabled }
            val last = enabled.maxOfOrNull { it.lastUpdatedAt } ?: 0L
            val intervalMs = interval.intervalMs
            val next = when {
                intervalMs == null || enabled.isEmpty() -> null
                enabled.any { it.state == FilterListState.Downloading || it.lastUpdatedAt == 0L } -> 0L
                else -> enabled.minOf { it.lastUpdatedAt } + intervalMs
            }
            return FilterUpdateSchedule(interval, last, next)
        }
    }
}

/** One line of custom-rule input, normalized and classified. */
data class CustomRuleDraft(val rule: String, val kind: RuleKind)

/** Turns editor input (one rule per line) into the normalized, classified rules that would be stored. */
fun parseCustomRuleDrafts(
    input: String,
    intent: FilterRuleSyntax.Intent,
    trusted: Boolean,
): List<CustomRuleDraft> = input.lineSequence()
    .mapNotNull { FilterRuleSyntax.normalize(it, intent) }
    .distinct()
    .map { CustomRuleDraft(it, FilterRuleSyntax.classify(it, trusted)) }
    .toList()
