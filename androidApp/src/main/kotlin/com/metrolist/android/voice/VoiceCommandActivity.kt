/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.voice

import android.app.Activity
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.metrolist.android.App
import com.metrolist.android.MainActivity
import com.metrolist.android.R
import com.metrolist.android.locale.AppLocale
import com.metrolist.android.playback.VoiceSearchIntent
import com.metrolist.android.playback.parseVoiceCommand
import timber.log.Timber

/**
 * Internal voice-command entry point used by the launcher shortcut and the
 * home-screen widget. Gemini on the phone does not route media requests to
 * third-party apps, so Metrolist asks the system speech recognizer itself and
 * then reuses the existing MEDIA_PLAY_FROM_SEARCH handling in [MainActivity],
 * which parses play / play-next / add-to-queue phrases and starts the player
 * even from a cold process. ACTION_RECOGNIZE_SPEECH runs in the recognizer
 * app, so Metrolist needs no extra microphone permission for this flow.
 */
class VoiceCommandActivity : ComponentActivity() {
    companion object {
        const val ACTION_VOICE_COMMAND = "com.metrolist.music.action.VOICE_COMMAND"
        private const val STATE_LAUNCHED = "voice_command_launched"
        private val SEARCH_PREFIX_REGEX =
            Regex(
                "(?i)^(?:cerca|trova|mostra|search(?:\\s+for)?|find|show)" +
                    "(?:\\s+(?:l['’]|il|la|lo|the))?" +
                    "(?:\\s+(?:artista|gruppo|band|artist))?\\s+(.+)$",
            )
    }

    private var launched = false

    private val recognizerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val transcript =
                if (result.resultCode == Activity.RESULT_OK) {
                    result.data
                        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                        ?.firstOrNull { it.isNotBlank() }
                        ?.trim()
                } else {
                    null
                }
            when {
                !transcript.isNullOrBlank() -> {
                    Timber.tag("VoiceCommand").i("Recognized voice command: %s", transcript)
                    startActivity(dispatchIntent(transcript))
                }

                result.resultCode == Activity.RESULT_OK -> {
                    Toast.makeText(this, R.string.voice_command_not_understood, Toast.LENGTH_LONG).show()
                }
                // User cancelled the recognizer: close silently.
            }
            finish()
        }

    override fun attachBaseContext(newBase: Context) {
        val recovery = (newBase.applicationContext as App).recovery
        var context = newBase
        recovery.run { context = AppLocale.wrap(newBase) }
        super.attachBaseContext(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean(STATE_LAUNCHED) == true
        if (!launched) {
            launched = true
            launchRecognizer()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_LAUNCHED, launched)
        super.onSaveInstanceState(outState)
    }

    /**
     * Explicit play / queue phrases go to the existing voice playback path.
     * A bare name ("faccianuvola") or a search phrase ("cerca faccianuvola")
     * opens search instead, landing on the Artists tab, so the user can pick
     * the artist and then a single song or play all.
     */
    private fun dispatchIntent(transcript: String): Intent {
        val searchQuery = voiceSearchQuery(transcript)
        val command = parseVoiceCommand(transcript)
        val explicitPlayback =
            searchQuery == null &&
                (command.intent != VoiceSearchIntent.PLAY || command.subject != transcript.trim().trimEnd('.', '!', '?', ','))
        val action =
            if (explicitPlayback) {
                MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
            } else {
                MainActivity.ACTION_SEARCH
            }
        return Intent(this, MainActivity::class.java)
            .setAction(action)
            .putExtra(SearchManager.QUERY, searchQuery ?: transcript)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
    }

    private fun voiceSearchQuery(transcript: String): String? {
        val phrase = transcript.trim().trimEnd('.', '!', '?', ',').trim()
        SEARCH_PREFIX_REGEX.matchEntire(phrase)?.let { match ->
            return match.groupValues[1].trim().takeIf(String::isNotBlank)
        }
        // Bare names are searches from this entry point; only explicit
        // play/queue verbs start playback.
        val command = parseVoiceCommand(phrase)
        return if (command.intent == VoiceSearchIntent.PLAY && command.subject == phrase) phrase else null
    }

    private fun launchRecognizer() {
        val languageTag = resources.configuration.locales[0]?.toLanguageTag().orEmpty()
        val intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_search_prompt))
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                if (languageTag.isNotBlank()) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                }
            }
        if (intent.resolveActivity(packageManager) == null) {
            Toast.makeText(this, R.string.voice_search_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        try {
            recognizerLauncher.launch(intent)
        } catch (error: ActivityNotFoundException) {
            Timber.tag("VoiceCommand").w(error, "Speech recognizer activity not found")
            Toast.makeText(this, R.string.voice_search_unavailable, Toast.LENGTH_LONG).show()
            finish()
        } catch (error: SecurityException) {
            Timber.tag("VoiceCommand").w(error, "Speech recognizer blocked")
            Toast.makeText(this, R.string.voice_search_unavailable, Toast.LENGTH_LONG).show()
            finish()
        }
    }
}
