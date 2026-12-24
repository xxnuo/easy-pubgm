package com.easypubgm.autoeasypubgm.daemon

import org.junit.Assert.assertFalse
import org.junit.Test

class NativeSysTest {
    @Test
    fun ensureLoadedFailsGracefullyOnHostJvm() {
        assertFalse(NativeSys.ensureLoaded())
        assertFalse(NativeSys.isLoaded())
    }
}
