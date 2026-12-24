package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantBasis
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The service opens the app only when it finds the grant that the receipt names in the stored
 * settings, so the receipt must describe exactly what was stored. It needs a real DataStore.
 */
class GuardianGrantReceiptTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private lateinit var original: Settings

    @Before
    fun saveOriginalSettings() {
        original = runBlocking { store.data.first() }
    }

    @After
    fun restoreOriginalSettings() {
        runBlocking { store.updateData { original } }
    }

    @Test
    fun theReceiptOfADirectGrantNamesTheStoredGrant() = runBlocking {
        val settings = store.updateData {
            Settings(
                guardianAuthConfig = GuardianPassword.createCredential("password"),
                appRuleSnapshot = AppRuleSnapshot(
                    appGroups = listOf(
                        AppRuleAppGroup("group", "Reader", listOf("com.example.reader"))
                    ),
                    appRules = listOf(
                        AppRule(
                            id = "rule",
                            appGroupId = "group",
                            allowedMinutes = 30L,
                            guardianExtraTimeAllowed = true
                        )
                    )
                )
            )
        }
        val basis = GuardianExtraTimeGrantBasis.capture(settings, "rule", System.currentTimeMillis())!!

        val result = DataStoreManager(context).grantAppRuleTime("password", basis, 15L)

        val receipt = (result as GuardianExtraTimeGrantWrite.Result.StoredWithReceipt).receipt
        val grant = store.data.first().appRuleOverrideState.grants.single()
        assertEquals(900_000L, receipt.grantedMillis)
        assertEquals(grant.grantedMillis, receipt.grantedMillis)
        assertEquals(grant.ruleId, receipt.ruleId)
        assertEquals(grant.useDayId, receipt.useDayId)
        assertEquals(grant.grantedAtMs, receipt.grantedAtMs)
    }
}
