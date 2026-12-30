package io.github.psych0d0g.forgedsp.service

import android.content.Context
import org.json.JSONObject

/** How the Android volume acts on the Forge (#29); the own ROM will do it natively later. */
enum class VolumeMode { OFF, MIRROR, MIRROR_FIXED, REMOTE, ABSOLUTE }

/** Where the service takes the speed for GALA from (#49). A vehicle source (speed values of the car app
 *  in Settings.System on the head unit) may follow as another entry; it is not checked yet. */
enum class SpeedSource { OFF, GPS }

/** Settings of the service, shared with the GUI as JSON (Bridge.settings / setSettings). */
data class Settings(
    val volumeMode: VolumeMode = VolumeMode.OFF,
    /** dB between the lowest step above 0 and the top of the Android volume */
    val rangeDb: Int = RANGE_DB,
    /** #57: the volume modes set the master at most to this, dB (0 = no limit); the GUI is not limited */
    val maxDb: Int = 0,
    /** #60: a volume mode although the ROM of the head unit sets the master (the user insisted) */
    val forceVolume: Boolean = false,
    /** volume key step in MIRROR_FIXED, dB */
    val stepDb: Double = 1.0,
    /** start with the head unit (needs the USB permission "by default") */
    val autostart: Boolean = true,
    /** GALA speed (set system.kmh) from GPS; off by default, the location permission is asked when switched on */
    val speedSource: SpeedSource = SpeedSource.OFF,
    /** external level controls (#50): the target "sub" */
    val extLevel: ExtLevelConfig = ExtLevelConfig(),
) {
    /** gui#64: through the host service of the ROM the volume is the ROM's: the app never claims it there
     *  (a mode other than OFF in Settings.System makes the ROM step back and nobody would set the master) */
    fun forTransport(host: Boolean): Settings = if (host && volumeMode != VolumeMode.OFF) copy(volumeMode = VolumeMode.OFF) else this

    /** #60: the ROM sets the master: two controls with different curves would write to it */
    fun forRom(state: String?): Settings = when {
        volumeMode == VolumeMode.OFF -> if (forceVolume) copy(forceVolume = false) else this
        !forceVolume && HeadUnit.controlsVolume(state) -> copy(volumeMode = VolumeMode.OFF)
        else -> this
    }

    fun toJson(): String = JSONObject().put("volumeMode", volumeMode.name).put("rangeDb", rangeDb)
        .put("maxDb", maxDb).put("forceVolume", forceVolume)
        .put("stepDb", stepDb).put("autostart", autostart).put("speedSource", speedSource.name)
        .put("extLevel", extLevel.toJson()).toString()

    companion object {
        private const val PREFS = "forge"

        /** #73: with 60 dB the lowest of 30 steps was -58 dB, while -22 dB is very quiet in a car already */
        const val RANGE_DB = 25
        /** the default before; settings stored without a range keep it, so no level changes with an update */
        const val RANGE_DB_OLD = 60

        fun fromJson(s: String, base: Settings = Settings()): Settings {
            val o = JSONObject(s)
            return Settings(
                volumeMode = runCatching { VolumeMode.valueOf(o.optString("volumeMode", base.volumeMode.name)) }.getOrDefault(base.volumeMode),
                rangeDb = o.optInt("rangeDb", base.rangeDb).coerceIn(20, 100),
                maxDb = o.optInt("maxDb", base.maxDb).coerceIn(-60, 0),
                forceVolume = o.optBoolean("forceVolume", base.forceVolume),
                stepDb = o.optDouble("stepDb", base.stepDb).coerceIn(0.5, 6.0),
                autostart = o.optBoolean("autostart", base.autostart),
                speedSource = runCatching { SpeedSource.valueOf(o.optString("speedSource", base.speedSource.name)) }.getOrDefault(base.speedSource),
                extLevel = ExtLevelConfig.fromJson(o.optJSONObject("extLevel"), base.extLevel),
            )
        }

        fun load(ctx: Context): Settings =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("settings", null)?.let { runCatching { fromJson(it, Settings(rangeDb = RANGE_DB_OLD)) }.getOrNull() } ?: Settings()

        fun save(ctx: Context, s: Settings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("settings", s.toJson()).apply()
            publish(ctx, s)
        }

        /** Settings.System key with the volume mode (enum name), for other system apps (e.g. a car app
         *  applies its own start volume only with OFF: in the other modes the Android volume is the Forge's) */
        const val KEY_VOLUME_MODE = "forge_volume_mode"

        /** writes [KEY_VOLUME_MODE]; only as a preinstalled privileged app (WRITE_SETTINGS, custom keys
         *  in Settings.System), else it is left out */
        fun publish(ctx: Context, s: Settings) {
            if (!android.provider.Settings.System.canWrite(ctx)) return
            runCatching {
                val cr = ctx.contentResolver
                if (android.provider.Settings.System.getString(cr, KEY_VOLUME_MODE) != s.volumeMode.name)
                    android.provider.Settings.System.putString(cr, KEY_VOLUME_MODE, s.volumeMode.name)
            }.onFailure { android.util.Log.w("ForgeSvc", "$KEY_VOLUME_MODE not written: ${it.message}") }
        }
    }
}
