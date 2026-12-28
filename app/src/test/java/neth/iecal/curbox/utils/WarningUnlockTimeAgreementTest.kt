package neth.iecal.curbox.utils

import kotlin.random.Random
import neth.iecal.curbox.data.models.AppBlockerWarningScreenConfig
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 설정 변경 지연 없이 바로 적용되는 경고 설정 변경이 해제 시간을 늘리지 않는지, 경고 화면이 쓰는
 * [grantedUnlockMinutes]에 고를 수 있는 모든 입력을 넣어 [RestrictionComparator.warningConfig]와 견준다.
 *
 * `isOnOpenConfig`는 시간이 아니라 열 때마다 묻는지의 문제라 여기서는 켜지 않는다.
 */
class WarningUnlockTimeAgreementTest {

    @Test
    fun `same-or-stricter changes never grant more unlock time`() {
        // 시간을 바꾸는 종류별 통과 수. 하나라도 0이면 test가 그 경로를 만들지 못한 것이다.
        var passedKeyEnables = 0
        var passedShorter = 0
        var passedKeyChanges = 0
        for (seed in 1L..SEEDS) {
            val random = Random(seed)
            val old = randomConfig(random)
            val new = changed(random, old)
            if (!RestrictionComparator.warningConfig(old, new)) continue

            val oldMax = grants(old).maxOrNull() ?: 0
            val newMax = grants(new).maxOrNull() ?: 0
            assertTrue("seed $seed: $oldMax -> $newMax minutes\nold=$old\nnew=$new", newMax <= oldMax)

            if (newMax == 0) continue
            if (needsKey(new) && !needsKey(old)) passedKeyEnables++
            if (newMax < oldMax) passedShorter++
            if (needsKey(old) && (old.qrKeys != new.qrKeys || old.nfcKeys != new.nfcKeys)) {
                passedKeyChanges++
            }
        }
        val counts = "key enables $passedKeyEnables, shorter $passedShorter, key changes $passedKeyChanges"
        println("passed: $counts")
        assertTrue(counts, passedKeyEnables > 0 && passedShorter > 0 && passedKeyChanges > 0)
    }

    private fun needsKey(config: AppBlockerWarningScreenConfig) =
        config.isQrUnlockRequirementEnabled || config.isNfcUnlockRequirementEnabled

    /** 화면에서 진행했을 때 나올 수 있는 모든 해제 시간(분). */
    private fun grants(config: AppBlockerWarningScreenConfig): List<Int> {
        if (config.isProceedDisabled) return emptyList()
        val scans = when {
            config.isNfcUnlockRequirementEnabled -> config.nfcKeys.values.toList()
            config.isQrUnlockRequirementEnabled -> config.qrKeys.values.toList()
            else -> listOf(-1L)
        }
        return scans.flatMap { scanned ->
            val pickerShown =
                if (needsKey(config)) scanned == -1L else config.isDynamicIntervalSettingAllowed
            // 숨은 picker는 설정 시간을 세 자리까지만 담는다.
            val choices: Iterable<Int> = if (pickerShown) {
                0..999
            } else {
                listOf((config.timeInterval / 60_000L).toString().take(3).toInt())
            }
            choices.map { picked -> grantedUnlockMinutes(config, scanned) { picked } }
        }
    }

    private fun randomConfig(random: Random) = AppBlockerWarningScreenConfig(
        timeInterval = INTERVALS.random(random),
        isDynamicIntervalSettingAllowed = random.nextInt(4) == 0,
        isProceedDisabled = random.nextInt(10) == 0,
        isQrUnlockRequirementEnabled = random.nextInt(3) == 0,
        qrKeys = randomKeys(random),
        isNfcUnlockRequirementEnabled = random.nextInt(3) == 0,
        nfcKeys = randomKeys(random)
    )

    /** 서로 무관한 두 설정은 거의 통과하지 못하므로, 일부 field만 다시 뽑는다. */
    private fun changed(random: Random, old: AppBlockerWarningScreenConfig): AppBlockerWarningScreenConfig {
        val other = randomConfig(random)
        fun <T> pick(kept: T, drawn: T) = if (random.nextInt(4) == 0) drawn else kept
        return old.copy(
            timeInterval = pick(old.timeInterval, other.timeInterval),
            isDynamicIntervalSettingAllowed =
                pick(old.isDynamicIntervalSettingAllowed, other.isDynamicIntervalSettingAllowed),
            isProceedDisabled = pick(old.isProceedDisabled, other.isProceedDisabled),
            isQrUnlockRequirementEnabled =
                pick(old.isQrUnlockRequirementEnabled, other.isQrUnlockRequirementEnabled),
            qrKeys = pick(old.qrKeys, other.qrKeys),
            isNfcUnlockRequirementEnabled =
                pick(old.isNfcUnlockRequirementEnabled, other.isNfcUnlockRequirementEnabled),
            nfcKeys = pick(old.nfcKeys, other.nfcKeys)
        )
    }

    private fun randomKeys(random: Random): Map<String, Long> =
        listOf("A", "B", "C").filter { random.nextInt(3) == 0 }
            .associateWith { KEY_DURATIONS.random(random) }

    private companion object {
        const val SEEDS = 5_000L
        val INTERVALS = listOf(
            59_999L, 60_000L, 119_999L, 120_000L, 600_000L, 6_000_000L,
            998 * 60_000L, 999 * 60_000L, 1_000 * 60_000L, 1_440 * 60_000L
        )
        val KEY_DURATIONS = listOf(
            -1L, 60_000L, 119_999L, 120_000L, 600_000L, 999 * 60_000L, 1_000 * 60_000L
        )
    }
}
