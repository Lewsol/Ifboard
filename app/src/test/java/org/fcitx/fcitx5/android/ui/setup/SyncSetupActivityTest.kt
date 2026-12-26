package org.fcitx.fcitx5.android.ui.setup

import org.fcitx.fcitx5.android.ui.setup.SyncSetupActivity.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncSetupActivityTest {
    @Test
    fun restoreRequiresServerVerificationBeforeReturningToKeyEntry() {
        val saved = listOf("Method", "SelfHosted", "SelfHostedKey")
        assertEquals(listOf(Step.Method, Step.SelfHosted), SyncSetupActivity.restoreSteps(saved))
        assertEquals(listOf(Step.Join), SyncSetupActivity.restoreSteps(listOf("Join") + saved))

        val steps = SyncSetupActivity.restoreSteps(saved + listOf("Backup", "BackupOneDrive"))
        assertEquals(Step.BackupOneDrive, steps.removeAt(steps.lastIndex))
        assertEquals(Step.Backup, steps.removeAt(steps.lastIndex))
        assertEquals(Step.SelfHosted, steps.last())
    }
}
