package uk.co.tsasystems.tvhub.screensaver

import android.service.dreams.DreamService
import uk.co.tsasystems.tvhub.core.DeviceState

/**
 * System screensaver. Set it with:
 * `adb shell settings put secure screensaver_components uk.co.tsasystems.tvhub/.screensaver.HubDreamService`
 */
class HubDreamService : DreamService() {

    private var content: ScreensaverContent? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        isScreenBright = true
        content = ScreensaverContent(this).also { setContentView(it.build()) }
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        DeviceState.screensaverActive.value = true
    }

    override fun onDreamingStopped() {
        DeviceState.screensaverActive.value = false
        super.onDreamingStopped()
    }

    override fun onDetachedFromWindow() {
        content?.dispose()
        content = null
        super.onDetachedFromWindow()
    }
}
