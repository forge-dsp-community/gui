package io.github.psych0d0g.forgedsp.service

import android.content.Context
import android.net.Uri
import android.provider.Settings as SystemSettings

/**
 * A head unit ROM that serves the Forge itself, for an app without the ROM's host service (gui#64 covers
 * that one; it needs a permission only a preinstalled app gets):
 *  - #60: it couples the Android volume to the master and publishes its state in Settings.System;
 *  - #63: its own service holds the port (kernel driver cp210x) and offers a content provider.
 */
object HeadUnit {
    /** state of the ROM's volume coupling: coupled, taken, waiting, off, app */
    const val KEY_VOLUME_STATE = "avant4_forge_volume_state"
    const val PROVIDER = "com.avin.avant4.car.forge"

    val volumeStateUri: Uri get() = SystemSettings.System.getUriFor(KEY_VOLUME_STATE)

    /** null = no such ROM */
    fun volumeState(ctx: Context): String? =
        runCatching { SystemSettings.System.getString(ctx.contentResolver, KEY_VOLUME_STATE) }.getOrNull()

    private fun provider(ctx: Context): Boolean =
        runCatching { ctx.packageManager.resolveContentProvider(PROVIDER, 0) != null }.getOrDefault(false)

    /** #63: in the background the port stays with the ROM (see [leavesPort]) */
    fun leavesPort(ctx: Context, s: Settings): Boolean = volumeState(ctx).let { leavesPort(provider(ctx), it, s.forRom(it)) }

    // --- pure, unit tested -------------------------------------------------------------------------------
    /** #60: the ROM sets the master ("taken": it would, but the app holds the port) */
    fun controlsVolume(state: String?): Boolean = when (state?.trim()?.lowercase()) {
        null, "", "off", "app" -> false
        else -> true
    }

    /** #63: a service of the ROM serves the Forge, and nothing the user switched on in the app needs the
     *  port without the GUI (a volume mode, the GALA speed) */
    fun leavesPort(provider: Boolean, state: String?, s: Settings): Boolean =
        (provider || controlsVolume(state)) && s.volumeMode == VolumeMode.OFF && s.speedSource == SpeedSource.OFF
}
