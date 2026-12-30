package io.github.psych0d0g.forgedsp.service

import android.app.Activity
import android.os.Bundle
import io.github.psych0d0g.forgedsp.ui.MainActivity

/**
 * Receives USB_DEVICE_ATTACHED for the Forge (only activities can): Android grants the USB
 * permission with it (with "use by default" for good). Starts the service and closes at once, so
 * plugging in does not open the GUI.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // #63: a head unit with its own Forge service keeps the port (also after every standby, when the Forge
        // comes back); the permission is granted all the same, the GUI takes the port when it is opened
        if (MainActivity.visible) ForgeService.start(this)
        if (MainActivity.visible || ForgeService.startInBackground(this)) ForgeService.instance?.connect()
        finish()
    }
}
