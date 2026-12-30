package io.github.psych0d0g.forgedsp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Level of a target per intent (#50), e.g. the subwoofer on a second rotary knob of the head unit.
 * Needs the permission io.github.psych0d0g.forgedsp.permission.ADJUST_LEVEL (signature|privileged:
 * a privileged system app such as the car app of the head unit, or an app with the same key):
 *
 *   action  io.github.psych0d0g.forgedsp.action.ADJUST_LEVEL, package io.github.psych0d0g.forgedsp
 *   extras  "target"  String, "sub"
 *           "step_db" Int, signed dB (+1 = one dB up); or "steps" Int, signed detents of the configured step
 *
 * #60: target "master" with "value" Int 0..255 (0 = muted, 255 = 0 dB, 0.5 dB per step) sets the master, for
 * a ROM that couples the Android volume to it while the app holds the port.
 *
 * Without the running service or a connected Forge the intent is logged and dropped.
 */
class LevelReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val svc = ForgeService.instance
        val cfg = svc?.settings?.extLevel ?: Settings.load(ctx).extLevel
        val stepDb = if (intent.hasExtra(EXTRA_STEP_DB)) intent.getIntExtra(EXTRA_STEP_DB, 0) else null
        val steps = if (intent.hasExtra(EXTRA_STEPS)) intent.getIntExtra(EXTRA_STEPS, 0) else null
        when (val r = LevelRequest.parse(intent.action, intent.getStringExtra(EXTRA_TARGET), stepDb, steps, cfg,
            if (intent.hasExtra(EXTRA_VALUE)) intent.getIntExtra(EXTRA_VALUE, -1) else null)) {
            is LevelRequest.Bad -> android.util.Log.w(TAG, "ignored: ${r.why}")
            is LevelRequest.Master -> {
                val why = when {
                    svc == null -> "service not running"
                    svc.hostMode -> "the master is the ROM's (host service)"
                    svc.quiet || svc.status != ForgeService.Status.ONLINE -> "not connected"
                    svc.master == null -> "no volume block"
                    // one control at a time
                    svc.settings.volumeMode != VolumeMode.OFF -> "volume mode ${svc.settings.volumeMode} is on"
                    else -> { svc.setMaster(r.value); "" }
                }
                if (why.isNotEmpty()) android.util.Log.w(TAG, "ignored master ${r.value}: $why")
            }
            is LevelRequest.Move -> {
                // gui#64: with the host service of the ROM the ROM moves the levels itself
                val why = if (svc?.hostMode == true) "levels are the ROM's (host service)" else svc?.level?.adjust(r.deltaDb) ?: "service not running"
                if (why.isNotEmpty()) android.util.Log.w(TAG, "ignored ${r.target} ${r.deltaDb} dB: $why")
            }
        }
    }

    companion object {
        const val TAG = "ForgeLevel"
        const val PERMISSION = "io.github.psych0d0g.forgedsp.permission.ADJUST_LEVEL"
        const val ACTION_ADJUST = "io.github.psych0d0g.forgedsp.action.ADJUST_LEVEL"
        const val EXTRA_TARGET = "target"
        const val EXTRA_STEP_DB = "step_db"
        const val EXTRA_STEPS = "steps"
        const val EXTRA_VALUE = "value"
    }
}
