package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.AppBlockerWarningScreenConfig

/** Digits the warning screen's minutes picker holds, typed or set in code. */
const val MINS_PICKER_MAX_DIGITS = 3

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
