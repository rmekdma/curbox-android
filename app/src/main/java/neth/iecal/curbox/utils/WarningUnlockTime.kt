package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.AppBlockerWarningScreenConfig

/** Digits the warning screen's minutes picker holds, typed or set in code. */
const val MINS_PICKER_MAX_DIGITS = 3

/** Largest value that can be typed into the picker. Its buttons stop earlier. */
private val MINS_PICKER_MAX = "9".repeat(MINS_PICKER_MAX_DIGITS).toInt()

/**
 * Minutes that proceeding grants. [scannedDurationMs] is the duration of the scanned QR code or
 * NFC tag, -1 when nothing was scanned or the key lets the user pick. [pickerMinutes] is read only
 * when the picker decides.
 */
fun grantedUnlockMinutes(
    config: AppBlockerWarningScreenConfig,
    scannedDurationMs: Long,
    pickerMinutes: () -> Int
): Int {
    val needsKey = config.isQrUnlockRequirementEnabled || config.isNfcUnlockRequirementEnabled
    return if (needsKey && scannedDurationMs != -1L) {
        (scannedDurationMs / 60000).toInt()
    } else {
        pickerMinutes()
    }
}

/**
 * The most minutes a single proceed can grant under [config], 0 when there is no way to proceed.
 * It does not cover on-each-open configs, where the grant is not a length of time.
 */
fun maxUnlockMinutes(config: AppBlockerWarningScreenConfig): Int {
    if (config.isProceedDisabled) return 0
    // The picker drops digits past its length limit, so a hidden picker can hold less than was set.
    val hiddenMinutes = (config.timeInterval / 60_000L).coerceAtMost(Int.MAX_VALUE.toLong())
        .toString().take(MINS_PICKER_MAX_DIGITS).toInt()
    // With both requirements on, the NFC scan comes second and its duration wins.
    val keyDurations = when {
        config.isNfcUnlockRequirementEnabled -> config.nfcKeys.values
        config.isQrUnlockRequirementEnabled -> config.qrKeys.values
        else -> return if (config.isDynamicIntervalSettingAllowed) {
            MINS_PICKER_MAX
        } else {
            hiddenMinutes
        }
    }
    return keyDurations.maxOfOrNull { grantedUnlockMinutes(config, it) { MINS_PICKER_MAX } } ?: 0
}
