package neth.iecal.curbox.ui.activity

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import neth.iecal.curbox.R
import neth.iecal.curbox.databinding.DialogGuardianExtraTimeBinding
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantBasis
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantCandidate
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantFormState
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeInputSource
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeSubmission
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeValidationError
import neth.iecal.curbox.domain.apprules.AdditionalTimeOfferFormState
import neth.iecal.curbox.utils.GuardianOwnedDialog
import neth.iecal.curbox.plugins.PluginTimeAnswer
import neth.iecal.curbox.plugins.PluginTimeNotExhausted
import neth.iecal.curbox.plugins.PluginTimeOffer
import neth.iecal.curbox.plugins.PluginTimeUnavailable
import neth.iecal.plugin.AdditionalTimeUnavailableReason

/** Shared form used by the lock screen and the authenticated app rule screen. */
internal class GuardianExtraTimeGrantFormDialog(
    private val context: Context,
    private val inflater: LayoutInflater,
    private val scope: CoroutineScope,
    private val readCurrentBasis: suspend (String) -> GuardianExtraTimeGrantBasis?,
    private val readCurrentCandidates: suspend () -> List<GuardianExtraTimeGrantCandidate>,
    private val onSubmit: (GuardianExtraTimeGrantBasis, Long) -> Unit,
    private val onDismiss: (AlertDialog) -> Unit = {},
    /** Calls `onChecking` with the plugin's name before a lookup that the parent may have to wait for. */
    private val readOffer: suspend (
        GuardianExtraTimeGrantBasis, onChecking: (String) -> Unit
    ) -> PluginTimeAnswer? = { _, _ -> null },
    private val onOfferSubmit: (GuardianExtraTimeGrantBasis, PluginTimeOffer, Long, Long) -> Unit = { _, _, _, _ -> }
) {
    fun show(
        options: List<GuardianExtraTimeGrantCandidate>,
        selectedIndex: Int = 0
    ): AlertDialog? {
        if (options.isEmpty()) return null
        val initialIndex = selectedIndex.coerceIn(options.indices)
        val binding = DialogGuardianExtraTimeBinding.inflate(inflater)
        var currentOptions = options
        var state = GuardianExtraTimeGrantFormState.initial(options[initialIndex].basis)
        var positiveButton: android.widget.Button? = null
        var dialog: AlertDialog? = null
        var updatingDerivedValue = false
        var normalInputEdited = false
        var offerState = AdditionalTimeOfferFormState.initial(state.input.currentTotalMinutes)
        var currentOffer: PluginTimeOffer? = null
        var offerRequest = 0L

        fun offerMode() = currentOffer != null

        fun renderOfferTotal() {
            updatingDerivedValue = true
            binding.totalMinutesInput.setText(offerState.totalMinutes?.toString().orEmpty())
            updatingDerivedValue = false
        }

        fun showOfferStatus(sentence: String?) {
            binding.offerStatus.text = sentence.orEmpty()
            binding.offerStatus.visibility =
                if (sentence == null) android.view.View.GONE else android.view.View.VISIBLE
        }

        fun startOfferLookup() {
            val basis = state.basis ?: return
            val request = ++offerRequest
            currentOffer = null
            binding.offerMinutesLayout.visibility = android.view.View.GONE
            showOfferStatus(null)
            binding.additionalMinutesLayout.hint = context.getString(R.string.guardian_extra_minutes)
            binding.totalMinutesInput.isFocusable = true
            binding.totalMinutesInput.isFocusableInTouchMode = true
            fun isLatest() = request == offerRequest && dialog?.isShowing == true && state.basis == basis

            scope.launch {
                val answer = try {
                    readOffer(basis) { name ->
                        if (isLatest()) showOfferStatus(context.getString(R.string.guardian_offer_checking, name))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (!isLatest()) return@launch
                showOfferStatus(answer?.let(::offerSentence))
                val offer = answer as? PluginTimeOffer ?: return@launch
                if (normalInputEdited && state.input.activeSource == GuardianExtraTimeInputSource.TOTAL_MINUTES &&
                    state.input.submit() is GuardianExtraTimeSubmission.Invalid
                ) return@launch
                currentOffer = offer
                val manualText = binding.additionalMinutesInput.text?.toString().orEmpty()
                offerState = AdditionalTimeOfferFormState.initial(basis.currentTotalMinutes)
                    .editManual(if (normalInputEdited) manualText else manualText.ifEmpty { "0" })
                    .receiveOffer(0, offer.maxMinutes, if (normalInputEdited) 0 else offer.proposedMinutes)
                binding.offerMinutesLayout.hint = offer.displayName
                binding.offerMinutesLayout.visibility = android.view.View.VISIBLE
                binding.totalMinutesInput.isFocusable = false
                binding.totalMinutesInput.isFocusableInTouchMode = false
                updatingDerivedValue = true
                if (manualText != offerState.manualText) binding.additionalMinutesInput.setText(offerState.manualText)
                binding.offerMinutesInput.setText(offerState.offeredText)
                updatingDerivedValue = false
                renderOfferTotal()
            }
        }

        val adapter = ArrayAdapter(
            context,
            android.R.layout.simple_list_item_1,
            currentOptions.map(::grantCandidateLabel)
        )
        binding.rulePicker.setAdapter(adapter)
        binding.rulePicker.setText(grantCandidateLabel(currentOptions[initialIndex]), false)
        binding.additionalMinutesInput.setSelectAllOnFocus(true)
        binding.totalMinutesInput.setSelectAllOnFocus(true)

        fun render() {
            val basis = state.basis
            val currentTotalMinutes = state.input.currentTotalMinutes
            binding.currentTotal.text = context.getString(
                R.string.guardian_current_total,
                currentTotalMinutes
            )
            binding.totalMinutesLayout.placeholderText = currentTotalMinutes.toString()
            binding.additionalMinutesLayout.error = null
            binding.totalMinutesLayout.error = null
            positiveButton?.isEnabled = basis != null
        }

        fun reset(basis: GuardianExtraTimeGrantBasis?) {
            if (basis == null) {
                state = state.clearInputs()
            } else {
                if (basis.ruleId != state.selectedRuleId) {
                    state = state.selectRule(basis.ruleId)
                }
                state = state.receiveBasis(state.selectionRevision, basis)
            }
            normalInputEdited = false
            updatingDerivedValue = true
            binding.additionalMinutesInput.setText("")
            binding.totalMinutesInput.setText("")
            updatingDerivedValue = false
            render()
            if (basis != null) startOfferLookup() else {
                offerRequest++
                currentOffer = null
                binding.offerMinutesLayout.visibility = android.view.View.GONE
                showOfferStatus(null)
                binding.totalMinutesInput.isFocusable = true
                binding.totalMinutesInput.isFocusableInTouchMode = true
            }
        }

        binding.additionalMinutesInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && !updatingDerivedValue) {
                state = state.editAdditionalMinutes(
                    binding.additionalMinutesInput.text?.toString().orEmpty()
                )
            }
        }
        binding.totalMinutesInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && !updatingDerivedValue) {
                state = state.editTotalMinutes(
                    binding.totalMinutesInput.text?.toString().orEmpty()
                )
            }
        }
        binding.additionalMinutesInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(editable: Editable?) {
                if (updatingDerivedValue) return
                if (offerMode()) {
                    offerState = offerState.editManual(editable?.toString().orEmpty())
                    renderOfferTotal()
                    return
                }
                normalInputEdited = true
                state = state.editAdditionalMinutes(editable?.toString().orEmpty())
                binding.additionalMinutesLayout.error = null
                binding.totalMinutesLayout.error = null
                updatingDerivedValue = true
                binding.totalMinutesInput.setText(state.input.totalMinutesText)
                updatingDerivedValue = false
            }
        })
        binding.offerMinutesInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(editable: Editable?) {
                if (updatingDerivedValue || !offerMode()) return
                offerState = offerState.editOffer(editable?.toString().orEmpty())
                binding.offerMinutesLayout.error = null
                renderOfferTotal()
            }
        })
        binding.totalMinutesInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(editable: Editable?) {
                if (updatingDerivedValue) return
                normalInputEdited = true
                state = state.editTotalMinutes(editable?.toString().orEmpty())
                binding.additionalMinutesLayout.error = null
                binding.totalMinutesLayout.error = null
                updatingDerivedValue = true
                binding.additionalMinutesInput.setText(state.input.additionalMinutesText)
                updatingDerivedValue = false
            }
        })

        binding.rulePicker.setOnItemClickListener { _, _, position, _ ->
            val option = currentOptions.getOrNull(position) ?: return@setOnItemClickListener
            if (option.rule.id == state.selectedRuleId) {
                // Picking the shown rule again is how a parent retries a lookup that gave no time.
                if (currentOffer == null) startOfferLookup()
                return@setOnItemClickListener
            }

            state = state.selectRule(option.rule.id)
            val revision = state.selectionRevision
            reset(null)
            scope.launch {
                val currentBasis = readBasis(option.rule.id)
                if (revision != state.selectionRevision || dialog?.isShowing != true) return@launch
                if (currentBasis != null) {
                    state = state.receiveBasis(revision, currentBasis)
                    render()
                    startOfferLookup()
                    return@launch
                }

                val refreshedOptions = readCandidates()
                    ?: return@launch
                if (revision != state.selectionRevision || dialog?.isShowing != true) return@launch
                if (refreshedOptions.isEmpty()) {
                    dialog?.dismiss()
                    Toast.makeText(
                        context,
                        R.string.guardian_no_extra_time_rules,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }

                currentOptions = refreshedOptions
                adapter.clear()
                adapter.addAll(currentOptions.map(::grantCandidateLabel))
                adapter.notifyDataSetChanged()
                val refreshedIndex = currentOptions.indexOfFirst {
                    it.rule.id == option.rule.id
                }.takeIf { it >= 0 } ?: 0
                binding.rulePicker.setText(
                    grantCandidateLabel(currentOptions[refreshedIndex]),
                    false
                )
                reset(currentOptions[refreshedIndex].basis)
            }
        }

        render()
        val grantDialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.guardian_add_time)
            .setView(binding.root)
            .setPositiveButton(R.string.guardian_apply, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog = grantDialog
        grantDialog.setOnShowListener {
            positiveButton = grantDialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            positiveButton?.isEnabled = state.basis != null
            startOfferLookup()
            positiveButton?.setOnClickListener {
                val basis = state.basis ?: return@setOnClickListener
                if (offerMode()) {
                    val submission = offerState.submission()
                    val offer = currentOffer ?: return@setOnClickListener
                    if (submission == null) {
                        binding.offerMinutesLayout.error = context.getString(R.string.guardian_invalid_minutes)
                        return@setOnClickListener
                    }
                    positiveButton?.isEnabled = false
                    grantDialog.dismiss()
                    onOfferSubmit(basis, offer, submission.first, submission.second)
                    return@setOnClickListener
                }
                when (val submission = state.input.submit()) {
                    is GuardianExtraTimeSubmission.Invalid -> {
                        val errorLayout = if (
                            state.input.activeSource == GuardianExtraTimeInputSource.TOTAL_MINUTES
                        ) binding.totalMinutesLayout else binding.additionalMinutesLayout
                        errorLayout.error = context.getString(
                            when (submission.error) {
                                GuardianExtraTimeValidationError.TOTAL_NOT_GREATER ->
                                    R.string.guardian_total_not_greater
                                GuardianExtraTimeValidationError.INVALID_MINUTES,
                                GuardianExtraTimeValidationError.DURATION_OVERFLOW,
                                GuardianExtraTimeValidationError.TOTAL_OVERFLOW ->
                                    R.string.guardian_invalid_minutes
                            }
                        )
                    }

                    is GuardianExtraTimeSubmission.Valid -> {
                        positiveButton?.isEnabled = false
                        grantDialog.dismiss()
                        onSubmit(basis, submission.additionalMinutes)
                    }
                }
            }
        }
        GuardianOwnedDialog.show(grantDialog, onDismiss = { onDismiss(grantDialog) })
        return grantDialog
    }

    /** An offer speaks for itself through its own input, so it has no sentence. */
    private fun offerSentence(answer: PluginTimeAnswer): String? = when (answer) {
        is PluginTimeOffer -> null
        is PluginTimeNotExhausted -> context.getString(R.string.guardian_offer_not_exhausted, answer.displayName)
        is PluginTimeUnavailable -> context.getString(
            when (answer.reason) {
                AdditionalTimeUnavailableReason.NONE_LEFT -> R.string.guardian_offer_none_left
                AdditionalTimeUnavailableReason.SIGN_IN_NEEDED -> R.string.guardian_offer_sign_in
                AdditionalTimeUnavailableReason.LOOKUP_FAILED -> R.string.guardian_offer_lookup_failed
            },
            answer.displayName
        )
    }

    private suspend fun readBasis(ruleId: String): GuardianExtraTimeGrantBasis? = try {
        readCurrentBasis(ruleId)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun readCandidates(): List<GuardianExtraTimeGrantCandidate>? = try {
        readCurrentCandidates()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        Toast.makeText(context, R.string.guardian_write_failed, Toast.LENGTH_SHORT).show()
        null
    }
}

private fun grantCandidateLabel(candidate: GuardianExtraTimeGrantCandidate): String =
    candidate.rule.name.takeIf(String::isNotBlank) ?: candidate.rule.id
