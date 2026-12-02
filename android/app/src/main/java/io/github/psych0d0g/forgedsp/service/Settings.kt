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
    val rangeDb: Int = 60,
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

    fun toJson(): String = JSONObject().put("volumeMode", volumeMode.name).put("rangeDb", rangeDb)
        .put("stepDb", stepDb).put("autostart", autostart).put("speedSource", speedSource.name)
        .put("extLevel", extLevel.toJson()).toString()

    companion object {
        private const val PREFS = "forge"

        fun fromJson(s: String, base: Settings = Settings()): Settings {
            val o = JSONObject(s)
            return Settings(
                volumeMode = runCatching { VolumeMode.valueOf(o.optString("volumeMode", base.volumeMode.name)) }.getOrDefault(base.volumeMode),
                rangeDb = o.optInt("rangeDb", base.rangeDb).coerceIn(20, 100),
                stepDb = o.optDouble("stepDb", base.stepDb).coerceIn(0.5, 6.0),
                autostart = o.optBoolean("autostart", base.autostart),
                speedSource = runCatching { SpeedSource.valueOf(o.optString("speedSource", base.speedSource.name)) }.getOrDefault(base.speedSource),
                extLevel = ExtLevelConfig.fromJson(o.optJSONObject("extLevel"), base.extLevel),
            )
        }

        fun load(ctx: Context): Settings =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("settings", null)?.let { runCatching { fromJson(it) }.getOrNull() } ?: Settings()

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
