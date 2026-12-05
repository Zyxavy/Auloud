package app.auloud.player.tts

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.util.Log

/**
 * D-220: hand-off to Android's own voice apps instead of downloading voices
 * in Auloud (keeps INTERNET LAN-only per D-167). The app already reads
 * whatever engine and voices System TTS exposes, so a new engine or voice
 * pack installed here shows up in Choose voices with no code change.
 *
 * DEVICE-TEST (Tab E): confirm the TTS settings screen opens on Samsung
 * Android 7.1.1 and that Play Store resolves the market link.
 */
object VoiceAppIntents {
    const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
    private const val TTS_SETTINGS_ACTION = "com.android.settings.TTS_SETTINGS"

    /** Android's text-to-speech settings (engine choice, voice data); falls back to the engine's install-data screen. */
    fun openTtsSettings(context: Context) {
        if (!tryStart(context, Intent(TTS_SETTINGS_ACTION))) {
            tryStart(context, Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
        }
    }

    /** Google Speech Services listing in the store app; falls back to the web listing. */
    fun openGoogleTtsListing(context: Context) {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$GOOGLE_TTS_PACKAGE"))
        if (!tryStart(context, market)) {
            tryStart(
                context,
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$GOOGLE_TTS_PACKAGE")
                )
            )
        }
    }

    private fun tryStart(context: Context, intent: Intent): Boolean =
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot open ${intent.action}: ${e.message}")
            false
        }

    private const val TAG = "AuloudVoiceApps"
}
