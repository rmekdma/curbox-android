package neth.iecal.curbox.ui.fragments.main.reducers.blockertools.appRules

import android.os.Bundle
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleRestConfig
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.databinding.FragmentCreateAppRuleBinding
import neth.iecal.curbox.databinding.ItemAppRuleGroupConditionBinding
import neth.iecal.curbox.databinding.ItemAppRuleTimeRangeBinding
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.GuardianOwnedDialog

class CreateAppRuleFragment : Fragment() {
    companion object {
        const val FRAGMENT_ID = "create_app_rule"
    }

    private var _binding: FragmentCreateAppRuleBinding? = null
    private val binding get() = _binding!!
    private val dataStore by lazy { DataStoreManager(requireContext().applicationContext) }
    private var editingRule: AppRule? = null
    private var groups: List<AppRuleAppGroup> = emptyList()
    private val selectedIncludedGroupIds = mutableSetOf<String>()
    private val selectedExcludedGroupIds = mutableSetOf<String>()
    private val selectedContributorGroupIds = mutableSetOf<String>()
    private val contributorGroupConditionMinutesMap = mutableMapOf<String, Long>()

    private data class RangeEditor(
        val binding: ItemAppRuleTimeRangeBinding,
        var startMinute: Int,
        var endMinute: Int
    )

    private val rangeEditors = mutableListOf<RangeEditor>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentCreateAppRuleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        addTimeRange(AppRuleTimeRange(9 * 60, 17 * 60))
        binding.addTimeRangeButton.setOnClickListener { addTimeRange() }
        binding.saveRuleButton.setOnClickListener { save() }
        binding.deleteRuleButton.setOnClickListener { delete() }

        binding.restRuleSwitch.setOnCheckedChangeListener { _, isRestRule ->
            if (isRestRule && editingRule == null) binding.includeAllAppsSwitch.isChecked = true
            updateRuleType(isRestRule)
        }
        binding.includeAllAppsSwitch.setOnCheckedChangeListener { _, isChecked ->
            updateIncludeAllAppsState(isChecked)
        }
        binding.usageConditionSwitch.setOnCheckedChangeListener { _, isChecked ->
            updateUsageConditionState(isChecked)
        }
        binding.rolloverSwitch.setOnCheckedChangeListener { _, isChecked ->
            updateRolloverState(isChecked)
        }
        binding.selectIncludedGroupsButton.setOnClickListener {
            showGroupSelectionDialog(
                titleRes = R.string.app_rules_include_groups,
                selectedIds = selectedIncludedGroupIds,
                onSelectionUpdated = { updateButtonLabels() }
            )
        }
        binding.selectExcludedGroupsButton.setOnClickListener {
            showGroupSelectionDialog(
                titleRes = R.string.app_rules_exclude_groups,
                selectedIds = selectedExcludedGroupIds,
                onSelectionUpdated = { updateButtonLabels() }
            )
        }
        binding.selectContributorGroupsButton.setOnClickListener {
            showGroupSelectionDialog(
                titleRes = R.string.app_rules_contributor_groups,
                selectedIds = selectedContributorGroupIds,
                // From the stored rule, so an unchecked group can be checked again before saving.
                deletedIds = editingRule?.let { rule ->
                    missingContributorGroupIdsForEditor(rule, groups.map { it.id }.toSet())
                }.orEmpty(),
                onSelectionUpdated = {
                    updateButtonLabels()
                    renderContributorGroupConditionInputs()
                }
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = dataStore.settingsForEditing.first().appRuleSnapshot
            groups = snapshot.appGroups
            val id = requireActivity().intent.getStringExtra("app_rule_id")
            editingRule = snapshot.appRules.find { it.id == id }
            editingRule?.let {
                binding.screenTitle.setText(
                    if (it.restConfig == null) R.string.app_rules_edit_rule
                    else R.string.app_rules_edit_rest_rule
                )
                binding.restRuleSwitch.visibility = View.GONE
                populate(it)
            }
            updateIncludeAllAppsState(binding.includeAllAppsSwitch.isChecked)
            updateUsageConditionState(binding.usageConditionSwitch.isChecked)
            updateRolloverState(binding.rolloverSwitch.isChecked)
            updateButtonLabels()
            renderContributorGroupConditionInputs()
            binding.deleteRuleButton.visibility = if (editingRule == null) View.GONE else View.VISIBLE
        }
    }

    private fun weekdayChecks(): List<CheckBox> = listOf(
        binding.weekdaySunday,
        binding.weekdayMonday,
        binding.weekdayTuesday,
        binding.weekdayWednesday,
        binding.weekdayThursday,
        binding.weekdayFriday,
        binding.weekdaySaturday
    )

    private fun unlockDayChecks(): List<CheckBox> = listOf(
        binding.unlockDaySunday,
        binding.unlockDayMonday,
        binding.unlockDayTuesday,
        binding.unlockDayWednesday,
        binding.unlockDayThursday,
        binding.unlockDayFriday,
        binding.unlockDaySaturday
    )

    private fun populate(rule: AppRule) {
        binding.nameInput.setText(rule.name)
        binding.activeSwitch.isChecked = rule.isActive
        val scope = rule.effectiveScope()
        binding.includeAllAppsSwitch.isChecked = scope.includeAllApps
        selectedIncludedGroupIds.clear()
        selectedIncludedGroupIds.addAll(scope.includedGroupIds)
        selectedExcludedGroupIds.clear()
        selectedExcludedGroupIds.addAll(scope.excludedGroupIds)
        rule.restConfig?.let { config ->
            binding.restRuleSwitch.isChecked = true
            binding.restUsageLimitInput.setText(config.usageLimitMinutes.toString())
            binding.restWindowInput.setText(config.restWindowMinutes.toString())
            binding.requiredRestInput.setText(config.requiredRestMinutes.toString())
            return
        }
        binding.allowanceInput.setText(rule.allowedMinutes.toString())
        binding.usageConditionSwitch.isChecked = rule.usageConditionEnabled
        if (rule.usageConditionMinutes > 0L) {
            binding.usageConditionMinutesInput.setText(rule.usageConditionMinutes.toString())
        } else {
            binding.usageConditionMinutesInput.setText("")
        }
        contributorGroupConditionMinutesMap.clear()
        contributorGroupConditionMinutesMap.putAll(rule.effectiveContributorGroupConditionMinutes())
        binding.earnedAllowanceSwitch.isChecked = rule.earnedAllowanceEnabled
        binding.guardianExtraTimeAllowed.isChecked = rule.guardianExtraTimeAllowed
        weekdayChecks().forEachIndexed { index, check -> check.isChecked = index in rule.weekdays }
        binding.rolloverSwitch.isChecked = rule.rolloverEnabled
        unlockDayChecks().forEachIndexed { index, check -> check.isChecked = index in rule.unlockDays }
        selectedContributorGroupIds.clear()
        selectedContributorGroupIds.addAll(rule.effectiveContributorGroupIds())
        updateIncludeAllAppsState(scope.includeAllApps)
        updateUsageConditionState(rule.usageConditionEnabled)
        updateRolloverState(rule.rolloverEnabled)
        updateButtonLabels()
        renderContributorGroupConditionInputs()

        val ranges = rule.effectiveTimeRanges()
        clearTimeRanges()
        ranges.forEach(::addTimeRange)
    }

    private fun updateRuleType(isRestRule: Boolean) {
        binding.restRuleInputs.visibility = if (isRestRule) View.VISIBLE else View.GONE
        val regularVisibility = if (isRestRule) View.GONE else View.VISIBLE
        (weekdayChecks() + listOf(
            binding.allowanceLayout,
            binding.contributorGroupsSection,
            binding.usageConditionSwitch,
            binding.earnedAllowanceSwitch,
            binding.timeRangesContainer,
            binding.timeRangesSummary,
            binding.addTimeRangeButton,
            binding.guardianExtraTimeAllowed,
            binding.guardianExtraTimeDescription,
            binding.rolloverSwitch
        )).forEach { it.visibility = regularVisibility }
        updateIncludeAllAppsState(binding.includeAllAppsSwitch.isChecked)
        updateUsageConditionState(binding.usageConditionSwitch.isChecked)
        updateRolloverState(binding.rolloverSwitch.isChecked)
    }

    private fun updateIncludeAllAppsState(includeAll: Boolean) {
        binding.includedGroupsSection.visibility = if (includeAll) View.GONE else View.VISIBLE
        binding.excludedGroupsSection.visibility =
            if (!binding.restRuleSwitch.isChecked || includeAll) View.VISIBLE else View.GONE
    }

    private fun updateUsageConditionState(enabled: Boolean) {
        binding.usageConditionSection.visibility =
            if (enabled && !binding.restRuleSwitch.isChecked) View.VISIBLE else View.GONE
    }

    private fun updateRolloverState(enabled: Boolean) {
        binding.unlockDaysSection.visibility =
            if (enabled && !binding.restRuleSwitch.isChecked) View.VISIBLE else View.GONE
    }

    private fun renderContributorGroupConditionInputs() {
        binding.contributorGroupConditionsContainer.removeAllViews()
        val groupsById = groups.associateBy { it.id }
        selectedContributorGroupIds.forEach { groupId ->
            val groupName = groupsById[groupId]?.name?.ifBlank { groupId }
                ?: getString(R.string.app_rules_unknown_contributor_group)
            val itemBinding = ItemAppRuleGroupConditionBinding.inflate(
                LayoutInflater.from(requireContext()),
                binding.contributorGroupConditionsContainer,
                false
            )
            itemBinding.groupConditionInputLayout.hint = getString(
                R.string.app_rules_group_condition_minutes_hint,
                groupName
            )
            val currentMinutes = contributorGroupConditionMinutesMap[groupId] ?: 0L
            if (currentMinutes > 0L) {
                itemBinding.groupConditionMinutesInput.setText(currentMinutes.toString())
            } else {
                itemBinding.groupConditionMinutesInput.setText("")
            }
            itemBinding.groupConditionMinutesInput.doAfterTextChanged { text ->
                val minutes = text?.toString()?.trim()?.toLongOrNull() ?: 0L
                if (minutes > 0L) {
                    contributorGroupConditionMinutesMap[groupId] = minutes
                } else {
                    contributorGroupConditionMinutesMap.remove(groupId)
                }
            }
            binding.contributorGroupConditionsContainer.addView(itemBinding.root)
        }
    }

    private fun updateButtonLabels() {
        updateButtonLabel(
            binding.selectIncludedGroupsButton,
            R.string.app_rules_include_groups,
            selectedIncludedGroupIds.size
        )
        updateButtonLabel(
            binding.selectExcludedGroupsButton,
            R.string.app_rules_exclude_groups,
            selectedExcludedGroupIds.size
        )
        updateButtonLabel(
            binding.selectContributorGroupsButton,
            R.string.app_rules_contributor_groups,
            selectedContributorGroupIds.size
        )
    }

    private fun updateButtonLabel(button: com.google.android.material.button.MaterialButton, titleRes: Int, count: Int) {
        val title = getString(titleRes)
        button.text = if (count > 0) {
            getString(R.string.app_rules_selected_count, title, count)
        } else {
            getString(R.string.app_rules_selected_none, title)
        }
    }

    private fun showGroupSelectionDialog(
        titleRes: Int,
        selectedIds: MutableSet<String>,
        deletedIds: Set<String> = emptySet(),
        onSelectionUpdated: () -> Unit
    ) {
        val deletedName = getString(R.string.app_rules_missing_contributor_item)
        val options = groups.map { it.id to it.name } + deletedIds.map { it to deletedName }
        if (options.isEmpty()) {
            Toast.makeText(requireContext(), R.string.app_rules_no_groups, Toast.LENGTH_SHORT).show()
            return
        }
        val names = options.map { (_, name) -> name }.toTypedArray()
        val checkedItems = options.map { (id, _) -> id in selectedIds }.toBooleanArray()
        val checkedIds = selectedIds.toMutableSet()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(titleRes)
            .setMultiChoiceItems(names, checkedItems) { _, which, isChecked ->
                val groupId = options[which].first
                if (isChecked) checkedIds.add(groupId) else checkedIds.remove(groupId)
            }
            .setPositiveButton(R.string.save) { _, _ ->
                selectedIds.clear()
                selectedIds.addAll(checkedIds)
                onSelectionUpdated()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        GuardianOwnedDialog.show(dialog)
    }

    private fun clearTimeRanges() {
        binding.timeRangesContainer.removeAllViews()
        rangeEditors.clear()
    }

    private fun addTimeRange(range: AppRuleTimeRange = AppRuleTimeRange(9 * 60, 17 * 60)) {
        val rowBinding = ItemAppRuleTimeRangeBinding.inflate(
            LayoutInflater.from(requireContext()),
            binding.timeRangesContainer,
            false
        )
        val editor = RangeEditor(rowBinding, range.startMinute, range.endMinute)
        rowBinding.startTimeButton.setOnClickListener { showTimePicker(editor, isStart = true) }
        rowBinding.endTimeButton.setOnClickListener { showTimePicker(editor, isStart = false) }
        rowBinding.removeTimeRangeButton.setOnClickListener {
            binding.timeRangesContainer.removeView(rowBinding.root)
            rangeEditors.remove(editor)
            renderRangeSummary()
        }
        binding.timeRangesContainer.addView(rowBinding.root)
        rangeEditors += editor
        renderEditor(editor)
    }

    private fun showTimePicker(editor: RangeEditor, isStart: Boolean) {
        val minute = if (isStart) editor.startMinute else editor.endMinute
        val picker = MaterialTimePicker.Builder()
            .setTimeFormat(
                if (DateFormat.is24HourFormat(requireContext())) {
                    TimeFormat.CLOCK_24H
                } else {
                    TimeFormat.CLOCK_12H
                }
            )
            .setHour(minute / 60)
            .setMinute(minute % 60)
            .setTitleText(
                getString(if (isStart) R.string.select_start_time else R.string.select_end_time)
            )
            .build()
        picker.addOnPositiveButtonClickListener {
            val selectedMinute = picker.hour * 60 + picker.minute
            if (isStart) editor.startMinute = selectedMinute else editor.endMinute = selectedMinute
            renderEditor(editor)
        }
        picker.show(childFragmentManager, "app_rule_time_picker")
    }

    private fun renderEditor(editor: RangeEditor) {
        editor.binding.startTimeButton.text = formatMinute(editor.startMinute)
        editor.binding.endTimeButton.text = formatMinute(editor.endMinute)
        renderRangeSummary()
    }

    private fun renderRangeSummary() {
        val summary = rangeEditors.joinToString { editor ->
            "${formatMinute(editor.startMinute)} to ${formatMinute(editor.endMinute)}"
        }
        binding.timeRangesSummary.text = getString(R.string.app_rules_time_ranges_summary, summary)
    }

    private fun formatMinute(minute: Int): String {
        val calendar = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, (minute / 60) % 24)
            set(java.util.Calendar.MINUTE, minute % 60)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        return DateFormat.getTimeFormat(requireContext()).format(calendar.time)
    }

    private fun save() {
        val name = binding.nameInput.text?.toString()?.trim().orEmpty()
        if (binding.restRuleSwitch.isChecked) {
            saveRestRule(name)
            return
        }
        val allowance = binding.allowanceInput.text?.toString()?.toLongOrNull()
        val totalConditionMinutes =
            binding.usageConditionMinutesInput.text?.toString()?.trim()?.toLongOrNull() ?: 0L
        val weekdays = weekdayChecks().mapIndexedNotNull { index, check ->
            index.takeIf { check.isChecked }
        }.toSet()
        val ranges = rangeEditors.map { editor ->
            AppRuleTimeRange(editor.startMinute, editor.endMinute)
        }
        val rolloverEnabled = binding.rolloverSwitch.isChecked
        val unlockDays = unlockDayChecks().mapIndexedNotNull { index, check ->
            index.takeIf { check.isChecked }
        }.toSet()

        val validationError = validateRuleEditorInputs(
            name = name,
            allowance = allowance,
            totalConditionMinutes = totalConditionMinutes,
            weekdays = weekdays,
            ranges = ranges,
            rolloverEnabled = rolloverEnabled,
            unlockDays = unlockDays
        )
        when (validationError) {
            RuleEditorValidationError.MISSING_FIELDS -> {
                Toast.makeText(requireContext(), R.string.app_rules_complete_fields, Toast.LENGTH_SHORT).show()
                return
            }
            RuleEditorValidationError.ROLLOVER_UNLOCK_DAYS_REQUIRED -> {
                Toast.makeText(requireContext(), R.string.app_rules_rollover_unlock_days_required, Toast.LENGTH_SHORT).show()
                return
            }
            null -> Unit
        }

        val scope = AppRuleScope(
            includeAllApps = binding.includeAllAppsSwitch.isChecked,
            includedGroupIds = if (binding.includeAllAppsSwitch.isChecked) emptySet() else selectedIncludedGroupIds.toSet(),
            excludedGroupIds = selectedExcludedGroupIds.toSet()
        )
        val contributorGroupIds = selectedContributorGroupIds.toSet()
        val cleanedGroupConditionMinutes = contributorGroupConditionMinutesMap
            .filterKeys { it in contributorGroupIds }
            .filterValues { it > 0L }
        val usageConditionEnabled = binding.usageConditionSwitch.isChecked
        val earnedAllowanceEnabled = binding.earnedAllowanceSwitch.isChecked
        val firstRange = ranges.first()
        val baseRule = editingRule ?: AppRule.create(
            name = name,
            weekdays = weekdays,
            startMinute = firstRange.startMinute,
            endMinute = firstRange.endMinute,
            appGroupId = "",
            allowedMinutes = allowance!!,
            isActive = binding.activeSwitch.isChecked
        )
        val rule = baseRule.copy(
            name = name,
            isActive = binding.activeSwitch.isChecked,
            weekdays = weekdays,
            startMinute = firstRange.startMinute,
            endMinute = firstRange.endMinute,
            appGroupId = "",
            allowedMinutes = allowance!!,
            scope = scope,
            timeRanges = ranges,
            contributorGroupIds = contributorGroupIds,
            usageConditionEnabled = usageConditionEnabled,
            usageConditionMinutes = totalConditionMinutes,
            contributorGroupConditionMinutes = cleanedGroupConditionMinutes,
            earnedAllowanceEnabled = earnedAllowanceEnabled,
            rolloverEnabled = rolloverEnabled,
            unlockDays = unlockDays,
            guardianExtraTimeAllowed = binding.guardianExtraTimeAllowed.isChecked
        )
        persist(rule)
    }

    private fun saveRestRule(name: String) {
        if (name.isEmpty()) {
            Toast.makeText(requireContext(), R.string.app_rules_complete_fields, Toast.LENGTH_SHORT).show()
            return
        }
        val includeAll = binding.includeAllAppsSwitch.isChecked
        if (!includeAll && selectedIncludedGroupIds.isEmpty()) {
            Toast.makeText(requireContext(), R.string.app_rules_select_target_group, Toast.LENGTH_SHORT).show()
            return
        }
        val config = AppRuleRestConfig(
            usageLimitMinutes = binding.restUsageLimitInput.text?.toString()?.toLongOrNull() ?: 0L,
            restWindowMinutes = binding.restWindowInput.text?.toString()?.toLongOrNull() ?: 0L,
            requiredRestMinutes = binding.requiredRestInput.text?.toString()?.toLongOrNull() ?: 0L
        )
        val baseRule = editingRule ?: AppRule(scope = AppRuleScope.allApps())
        val rule = baseRule.copy(
            name = name,
            isActive = binding.activeSwitch.isChecked,
            guardianExtraTimeAllowed = false,
            appGroupId = "",
            scope = AppRuleScope(
                includeAllApps = includeAll,
                includedGroupIds = if (includeAll) emptySet() else selectedIncludedGroupIds.toSet(),
                excludedGroupIds = if (includeAll) selectedExcludedGroupIds.toSet() else emptySet()
            ),
            restConfig = config
        )
        if (!AppRuleSnapshot(appGroups = groups, appRules = listOf(rule)).isValid) {
            Toast.makeText(requireContext(), R.string.app_rules_invalid_rest_times, Toast.LENGTH_SHORT).show()
            return
        }
        persist(rule)
    }

    private fun persist(rule: AppRule) {
        viewLifecycleOwner.lifecycleScope.launch {
            val current = dataStore.settingsForEditing.first().appRuleSnapshot
            val rules = current.appRules.filterNot { it.id == rule.id } + rule
            if (dataStore.updateAppRuleSnapshot(current.copy(appRules = rules))) {
                requireActivity().finish()
            } else {
                Toast.makeText(requireContext(), R.string.app_rules_rule_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun delete() {
        val id = editingRule?.id ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val current = dataStore.settingsForEditing.first().appRuleSnapshot
            dataStore.updateAppRuleSnapshot(current.copy(appRules = current.appRules.filterNot { it.id == id }))
            requireActivity().finish()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
        rangeEditors.clear()
    }
}

internal fun missingContributorGroupIdsForEditor(
    rule: AppRule,
    availableGroupIds: Set<String>
): Set<String> = rule.effectiveContributorGroupIds() - availableGroupIds

internal fun contributorGroupIdsFromEditorChecks(
    checks: Map<String, Boolean>
): Set<String> = checks.filterValues { it }.keys

internal fun parseGroupConditionInputs(
    inputs: Map<String, String>,
    selectedGroupIds: Set<String>
): Map<String, Long> = inputs
    .filterKeys { it in selectedGroupIds }
    .mapValues { it.value.trim().toLongOrNull() ?: 0L }
    .filterValues { it > 0L }

enum class RuleEditorValidationError {
    MISSING_FIELDS,
    ROLLOVER_UNLOCK_DAYS_REQUIRED
}

internal fun validateRuleEditorInputs(
    name: String,
    allowance: Long?,
    totalConditionMinutes: Long,
    weekdays: Set<Int>,
    ranges: List<AppRuleTimeRange>,
    rolloverEnabled: Boolean,
    unlockDays: Set<Int>
): RuleEditorValidationError? {
    if (name.isEmpty() || allowance == null || allowance < 0 || totalConditionMinutes < 0L ||
        weekdays.isEmpty() || ranges.isEmpty()
    ) {
        return RuleEditorValidationError.MISSING_FIELDS
    }
    if (rolloverEnabled && unlockDays.isEmpty()) {
        return RuleEditorValidationError.ROLLOVER_UNLOCK_DAYS_REQUIRED
    }
    return null
}
