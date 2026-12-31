package io.relimus.zflow.xposed.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class ImeUsageRegistryTest {

    @Before
    fun setUp() {
        ImeUsageRegistry.clearAll()
    }

    @Test
    fun unmarkedTaskHasNoEvidence() {
        assertNull(ImeUsageRegistry.evidence(588, "com.tencent.mm"))
    }

    @Test
    fun markedTaskHitsByTaskId() {
        ImeUsageRegistry.markUsed(588, "com.tencent.mm")
        assertEquals("registry-task", ImeUsageRegistry.evidence(588, "com.tencent.mm"))
    }

    @Test
    fun markedPackageHitsWhenTaskIdDiffers() {
        ImeUsageRegistry.markUsed(-1, "com.tencent.mm")
        assertEquals("registry-package", ImeUsageRegistry.evidence(999, "com.tencent.mm"))
    }

    @Test
    fun clearTaskRemovesTaskEvidenceButKeepsPackage() {
        ImeUsageRegistry.markUsed(588, "com.tencent.mm")
        ImeUsageRegistry.clearTask(588)
        assertEquals("registry-package", ImeUsageRegistry.evidence(588, "com.tencent.mm"))
    }

    @Test
    fun invalidIdsAreIgnored() {
        ImeUsageRegistry.markUsed(0, "")
        ImeUsageRegistry.markUsed(-1, null)
        assertNull(ImeUsageRegistry.evidence(0, ""))
        assertNull(ImeUsageRegistry.evidence(-1, null))
    }
}
