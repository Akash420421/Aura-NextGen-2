package com.example.gemini.data.live

import com.example.gemini.data.automation.CameraController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraControllerAndAudioRouterTest {

    @Test
    fun `HeadsetAudioRouter prefers A2DP when SCO inactive and active SCO when comm route is up`() {
        val airPodsOutputs = listOf(
            HeadsetAudioRouter.DEVICE_BUILTIN_SPEAKER,
            HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
            HeadsetAudioRouter.DEVICE_BLUETOOTH_A2DP
        )
        assertEquals(
            HeadsetAudioRouter.DEVICE_BLUETOOTH_A2DP,
            HeadsetAudioRouter.selectPreferredOutputType(airPodsOutputs, scoActive = false)
        )
        // When SCO is active, A2DP may be suspended; route playback through SCO too.
        assertEquals(
            HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
            HeadsetAudioRouter.selectPreferredOutputType(airPodsOutputs, scoActive = true)
        )
        // Only-SCO output when SCO is inactive must fall back to null/speaker rather than a dead pipe.
        assertNull(
            HeadsetAudioRouter.selectPreferredOutputType(
                listOf(HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO),
                scoActive = false
            )
        )
        assertEquals(
            HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
            HeadsetAudioRouter.selectPreferredOutputType(
                listOf(HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO),
                scoActive = true
            )
        )
        // BLE earbuds (no classic SCO) win over A2DP when the BLE communication route is active.
        assertEquals(
            HeadsetAudioRouter.DEVICE_BLE_HEADSET,
            HeadsetAudioRouter.selectPreferredOutputType(
                listOf(
                    HeadsetAudioRouter.DEVICE_BUILTIN_SPEAKER,
                    HeadsetAudioRouter.DEVICE_BLUETOOTH_A2DP,
                    HeadsetAudioRouter.DEVICE_BLE_HEADSET
                ),
                scoActive = true
            )
        )
    }

    @Test
    fun `HeadsetAudioRouter skips unstarted BT SCO mic input and picks built-in or wired mic`() {
        val btInputs = listOf(
            HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
            HeadsetAudioRouter.DEVICE_BUILTIN_MIC
        )
        assertEquals(
            HeadsetAudioRouter.DEVICE_BUILTIN_MIC,
            HeadsetAudioRouter.selectPreferredInputType(btInputs, scoActive = false)
        )
        assertEquals(
            HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
            HeadsetAudioRouter.selectPreferredInputType(btInputs, scoActive = true)
        )
        assertEquals(
            HeadsetAudioRouter.DEVICE_WIRED_HEADSET,
            HeadsetAudioRouter.selectPreferredInputType(
                listOf(
                    HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
                    HeadsetAudioRouter.DEVICE_WIRED_HEADSET,
                    HeadsetAudioRouter.DEVICE_BUILTIN_MIC
                ),
                scoActive = false
            )
        )
        // With active Bluetooth comm route, earbuds mic beats built-in/wired-phone fallback.
        assertEquals(
            HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
            HeadsetAudioRouter.selectPreferredInputType(
                listOf(
                    HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO,
                    HeadsetAudioRouter.DEVICE_BUILTIN_MIC
                ),
                scoActive = true
            )
        )
    }

    @Test
    fun `HeadsetAudioRouter activates BT comm route except during calls or with wired headset`() {
        org.junit.Assert.assertTrue(
            HeadsetAudioRouter.shouldActivateBluetoothCommRoute(
                hasBtHeadset = true, hasWiredHeadset = false, inPhoneCall = false
            )
        )
        org.junit.Assert.assertFalse(
            HeadsetAudioRouter.shouldActivateBluetoothCommRoute(
                hasBtHeadset = true, hasWiredHeadset = true, inPhoneCall = false
            )
        )
        org.junit.Assert.assertFalse(
            HeadsetAudioRouter.shouldActivateBluetoothCommRoute(
                hasBtHeadset = true, hasWiredHeadset = false, inPhoneCall = true
            )
        )
        org.junit.Assert.assertFalse(
            HeadsetAudioRouter.shouldActivateBluetoothCommRoute(
                hasBtHeadset = false, hasWiredHeadset = true, inPhoneCall = false
            )
        )
        org.junit.Assert.assertTrue(HeadsetAudioRouter.isBluetoothCommunicationType(HeadsetAudioRouter.DEVICE_BLUETOOTH_SCO))
        org.junit.Assert.assertTrue(HeadsetAudioRouter.isBluetoothCommunicationType(HeadsetAudioRouter.DEVICE_BLE_HEADSET))
        org.junit.Assert.assertFalse(HeadsetAudioRouter.isBluetoothCommunicationType(HeadsetAudioRouter.DEVICE_BLUETOOTH_A2DP))
        org.junit.Assert.assertTrue(HeadsetAudioRouter.isBluetoothCommRouteActive(scoOn = true, commDeviceType = null))
        org.junit.Assert.assertTrue(HeadsetAudioRouter.isBluetoothCommRouteActive(scoOn = false, commDeviceType = HeadsetAudioRouter.DEVICE_BLE_HEADSET))
        org.junit.Assert.assertFalse(HeadsetAudioRouter.isBluetoothCommRouteActive(scoOn = false, commDeviceType = HeadsetAudioRouter.DEVICE_BLUETOOTH_A2DP))
        org.junit.Assert.assertFalse(HeadsetAudioRouter.isBluetoothCommRouteActive(scoOn = false, commDeviceType = null))
    }

    @Test
    fun `CameraController normalizes actions lenses filters flash zoom exposure timer and orientation`() {
        assertEquals("take_photo", CameraController.normalizeAction("selfie"))
        assertEquals("record_video", CameraController.normalizeAction("start_recording"))
        assertEquals("stop_recording", CameraController.normalizeAction("stop"))
        assertEquals("switch_lens", CameraController.normalizeAction("flip_camera"))
        assertEquals("configure", CameraController.normalizeAction("set_filter"))
        assertEquals("status", CameraController.normalizeAction("info"))

        assertEquals("front", CameraController.normalizeLens("selfie"))
        assertEquals("back", CameraController.normalizeLens("rear"))
        assertNull(CameraController.normalizeLens(""))

        assertEquals("bw", CameraController.normalizeFilter("black and white"))
        assertEquals("bw", CameraController.normalizeFilter("kala safed"))
        assertEquals("sepia", CameraController.normalizeFilter("Sepia"))
        assertEquals("vintage", CameraController.normalizeFilter("retro"))
        assertEquals("warm", CameraController.normalizeFilter("warm"))
        assertEquals("cool", CameraController.normalizeFilter("thanda"))
        assertEquals("vivid", CameraController.normalizeFilter("vibrant"))
        assertEquals("dramatic", CameraController.normalizeFilter("dramatic"))
        assertEquals("none", CameraController.normalizeFilter("hatao"))
        assertEquals("none", CameraController.normalizeFilter("unknown_xyz"))

        assertEquals("on", CameraController.normalizeFlash("chalu"))
        assertEquals("auto", CameraController.normalizeFlash("auto"))
        assertEquals("torch", CameraController.normalizeFlash("torch"))
        assertEquals("off", CameraController.normalizeFlash("off"))

        assertEquals(1.0f, CameraController.clampZoom(0.2f), 0.001f)
        assertEquals(2.5f, CameraController.clampZoom(2.5f), 0.001f)
        assertEquals(8.0f, CameraController.clampZoom(20f), 0.001f)
        assertEquals(1.0f, CameraController.clampZoom(Float.NaN), 0.001f)

        assertEquals(-2, CameraController.clampExposure(-5))
        assertEquals(2, CameraController.clampExposure(9))
        assertEquals(0, CameraController.clampTimerSeconds(-1))
        assertEquals(10, CameraController.clampTimerSeconds(30))

        assertEquals(90, CameraController.computeJpegOrientation(90, 0, isFront = false))
        assertEquals(0, CameraController.computeJpegOrientation(90, 90, isFront = false))
        assertEquals(270, CameraController.computeJpegOrientation(270, 0, isFront = true))
        assertEquals(0, CameraController.computeJpegOrientation(270, 90, isFront = true))
    }
}
