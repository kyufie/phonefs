package com.kyufie.phonefs.service

import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA as CAMERA
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION as LOCATION
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE as SPECIAL_USE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundTypesTest {

    private fun types(sdk: Int, granted: Boolean = true, fromBoot: Boolean = false) =
        foregroundServiceTypes(sdk, hasLocation = granted, hasCamera = granted, fromBoot = fromBoot)

    @Test
    fun bootStartWithoutBackgroundLocation() {
        assertEquals(SPECIAL_USE, types(37, fromBoot = true))
        assertEquals(0, types(33, fromBoot = true))
        assertEquals(0, types(29, fromBoot = true))
        assertNull(types(28, fromBoot = true))
    }

    @Test
    fun bootStartWithBackgroundLocationRequestsLocationOnly() {
        fun boot(sdk: Int) = foregroundServiceTypes(
            sdk, hasLocation = true, hasCamera = true, fromBoot = true, hasBackgroundLocation = true
        )
        assertEquals(SPECIAL_USE or LOCATION, boot(37))
        assertEquals(LOCATION, boot(33))
        assertEquals(LOCATION, boot(29))
        assertNull(boot(28))
    }

    @Test
    fun normalStartRequestsGrantedTypes() {
        assertEquals(SPECIAL_USE or LOCATION or CAMERA, types(34))
        assertEquals(LOCATION or CAMERA, types(30))
        assertEquals(LOCATION, types(29))
        assertNull(types(28))
    }

    @Test
    fun normalStartWithoutPermissions() {
        assertEquals(SPECIAL_USE, types(34, granted = false))
        assertNull(types(33, granted = false))
    }
}
