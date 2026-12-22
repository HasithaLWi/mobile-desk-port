package dev.deskbridge.app.media

import android.content.Context

enum class StreamQuality(
    val label: String,
    val maxShortSide: Int,
    val targetFps: Int,
    val bitrateBps: Int,
) {
    NATIVE("Native", 0, 30, 5_000_000),
    NATIVE_60("Native 60", 0, 60, 7_000_000),
    HD_1080P("1080p", 1080, 30, 5_000_000),
    HD_720P("720p", 720, 30, 2_500_000),
    HD_720P_60("720p 60", 720, 60, 4_500_000),
    SAVER_540P("540p", 540, 20, 1_500_000);

    fun resolveSize(screenW: Int, screenH: Int): Pair<Int, Int> {
        val rawW = screenW.coerceAtLeast(2)
        val rawH = screenH.coerceAtLeast(2)
        val shortSide = minOf(rawW, rawH)
        val targetShort = if (maxShortSide <= 0 || shortSide <= maxShortSide) {
            shortSide
        } else {
            maxShortSide
        }
        val scale = targetShort.toFloat() / shortSide.toFloat()
        // Round down to even integers required by H.264 YUV420 encoders.
        val outW = ((rawW * scale).toInt().coerceAtLeast(16)) and 1.inv()
        val outH = ((rawH * scale).toInt().coerceAtLeast(16)) and 1.inv()
        return outW to outH
    }
}

object StreamQualityPrefs {
    private const val PREF_NAME = "mobidock_stream_prefs"
    private const val KEY_QUALITY = "screen_quality"
    private const val KEY_INCLUDE_PHONE_AUDIO = "include_phone_audio"

    fun load(context: Context): StreamQuality {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_QUALITY, StreamQuality.NATIVE.name)
        return runCatching { StreamQuality.valueOf(raw!!) }.getOrDefault(StreamQuality.NATIVE)
    }

    fun save(context: Context, quality: StreamQuality) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_QUALITY, quality.name)
            .apply()
    }

    fun loadIncludePhoneAudio(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_INCLUDE_PHONE_AUDIO, true)

    fun saveIncludePhoneAudio(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INCLUDE_PHONE_AUDIO, enabled)
            .apply()
    }
}
