package com.example.cinema.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.cinema.model.AnamorphicDesqueeze
import com.example.cinema.model.AspectGuide
import com.example.cinema.model.PeakingColor
import com.example.cinema.model.VideoCodec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.cinemaDataStore by preferencesDataStore(name = "cinegate_rig_prefs")

data class SavedCinemaPrefs(
    val codec: VideoCodec = VideoCodec.HEVC_H265,
    val bitrateMbps: Int = 120,
    val fps: Int = 24,
    val openGate: Boolean = true,
    val bakeLut: Boolean = false,
    val zebraIre: Int = 95,
    val peakingColor: PeakingColor = PeakingColor.CYAN,
    val aspectGuide: AspectGuide = AspectGuide.NONE,
    val anamorphic: AnamorphicDesqueeze = AnamorphicDesqueeze.X1_00,
    val externalStorageUri: String? = null,
    val externalStorageName: String? = null
)

class CinemaSettingsRepository(private val context: Context) {

    private object Keys {
        val CODEC = stringPreferencesKey("codec")
        val BITRATE_MBPS = intPreferencesKey("bitrate_mbps")
        val FPS = intPreferencesKey("fps")
        val OPEN_GATE = booleanPreferencesKey("open_gate")
        val BAKE_LUT = booleanPreferencesKey("bake_lut")
        val ZEBRA_IRE = intPreferencesKey("zebra_ire")
        val PEAKING_COLOR = stringPreferencesKey("peaking_color")
        val ASPECT_GUIDE = stringPreferencesKey("aspect_guide")
        val ANAMORPHIC = stringPreferencesKey("anamorphic")
        val EXTERNAL_URI = stringPreferencesKey("external_storage_uri")
        val EXTERNAL_NAME = stringPreferencesKey("external_storage_name")
    }

    val prefsFlow: Flow<SavedCinemaPrefs> = context.cinemaDataStore.data.map { p ->
        SavedCinemaPrefs(
            codec = p[Keys.CODEC]?.let { runCatching { VideoCodec.valueOf(it) }.getOrNull() }
                ?: VideoCodec.HEVC_H265,
            bitrateMbps = p[Keys.BITRATE_MBPS] ?: 120,
            fps = p[Keys.FPS] ?: 24,
            openGate = p[Keys.OPEN_GATE] ?: true,
            bakeLut = p[Keys.BAKE_LUT] ?: false,
            zebraIre = p[Keys.ZEBRA_IRE] ?: 95,
            peakingColor = p[Keys.PEAKING_COLOR]?.let { runCatching { PeakingColor.valueOf(it) }.getOrNull() }
                ?: PeakingColor.CYAN,
            aspectGuide = p[Keys.ASPECT_GUIDE]?.let { runCatching { AspectGuide.valueOf(it) }.getOrNull() }
                ?: AspectGuide.NONE,
            anamorphic = p[Keys.ANAMORPHIC]?.let { runCatching { AnamorphicDesqueeze.valueOf(it) }.getOrNull() }
                ?: AnamorphicDesqueeze.X1_00,
            externalStorageUri = p[Keys.EXTERNAL_URI],
            externalStorageName = p[Keys.EXTERNAL_NAME]
        )
    }

    suspend fun saveCodec(codec: VideoCodec) {
        context.cinemaDataStore.edit { it[Keys.CODEC] = codec.name }
    }

    suspend fun saveBitrate(mbps: Int) {
        context.cinemaDataStore.edit { it[Keys.BITRATE_MBPS] = mbps }
    }

    suspend fun saveFps(fps: Int) {
        context.cinemaDataStore.edit { it[Keys.FPS] = fps }
    }

    suspend fun saveOpenGate(enabled: Boolean) {
        context.cinemaDataStore.edit { it[Keys.OPEN_GATE] = enabled }
    }

    suspend fun saveBakeLut(enabled: Boolean) {
        context.cinemaDataStore.edit { it[Keys.BAKE_LUT] = enabled }
    }

    suspend fun saveZebraIre(ire: Int) {
        context.cinemaDataStore.edit { it[Keys.ZEBRA_IRE] = ire }
    }

    suspend fun savePeakingColor(color: PeakingColor) {
        context.cinemaDataStore.edit { it[Keys.PEAKING_COLOR] = color.name }
    }

    suspend fun saveAspectGuide(guide: AspectGuide) {
        context.cinemaDataStore.edit { it[Keys.ASPECT_GUIDE] = guide.name }
    }

    suspend fun saveAnamorphic(desqueeze: AnamorphicDesqueeze) {
        context.cinemaDataStore.edit { it[Keys.ANAMORPHIC] = desqueeze.name }
    }

    suspend fun saveExternalStorage(uri: String?, displayName: String?) {
        context.cinemaDataStore.edit { prefs ->
            if (uri == null) {
                prefs.remove(Keys.EXTERNAL_URI)
                prefs.remove(Keys.EXTERNAL_NAME)
            } else {
                prefs[Keys.EXTERNAL_URI] = uri
                prefs[Keys.EXTERNAL_NAME] = displayName ?: "USB-C SSD"
            }
        }
    }
}
