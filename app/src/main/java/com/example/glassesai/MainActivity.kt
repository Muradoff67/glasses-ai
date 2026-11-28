package com.example.glassesai

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    companion object {
        const val MODEL = "claude-haiku-5-5" // для более умных ответов: "claude-sonnet-5-5"
        const val SYSTEM_PROMPT =
            "Ты голосовой ассистент в умных очках. Отвечай по-русски, коротко: 1–3 предложения, " +
            "без списков, markdown и эмодзи, потому что ответ будет озвучен."
    }

    private lateinit var keyInput: EditText
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var talkButton: Button

    private lateinit var recognizer: SpeechRecognizer
    private lateinit var tts: TextToSpeech
    private lateinit var audio: AudioManager
    private var session: MediaSession? = null
    private var silentTrack: AudioTrack? = null
    private var lastPress = 0L

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()
    private val history = mutableListOf<JSONObject>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        tts = TextToSpeech(this) { tts.language = Locale("ru") }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }

        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: android.os.Bundle) {
                stopSco()
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text.isNullOrBlank()) log("Не расслышал, попробуйте ещё раз") else askClaude(text)
            }
            override fun onError(error: Int) {
                stopSco()
                log("Ошибка распознавания ($error)")
            }
            override fun onReadyForSpeech(p: android.os.Bundle?) { log("Слушаю...") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: android.os.Bundle?) {}
            override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
        })

        startSilentAudio()
        setupHeadsetButton()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        keyInput = EditText(this).apply {
            hint = "API-ключ Anthropic (sk-ant-...)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(getPreferences(MODE_PRIVATE).getString("key", ""))
        }
        talkButton = Button(this).apply {
            text = "Говорить"
            setOnClickListener { listen() }
        }
        logView = TextView(this).apply { textSize = 16f }
        scroll = ScrollView(this).apply { addView(logView) }
        root.addView(keyInput)
        root.addView(talkButton)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    // Беззвучный звук по кругу: так Android считает наше приложение «играющим»
    // и отдаёт ему кнопки гарнитуры
    private fun startSilentAudio() {
        val rate = 8000
        val bytes = rate * 2
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(bytes)
            .build()
        track.write(ByteArray(bytes), 0, bytes)
        track.setLoopPoints(0, rate, -1)
        track.play()
        silentTrack = track
    }

    // Кнопка на гарнитуре/очках работает, пока приложение открыто
    private fun setupHeadsetButton() {
        session = MediaSession(this, "glasses-ai").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val e = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    val now = SystemClock.elapsedRealtime()
                    if (e?.action == KeyEvent.ACTION_DOWN && now - lastPress > 1500) {
                        lastPress = now
                        runOnUiThread { listen() }
                    }
                    return true
                }
            })
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                    .build()
            )
            isActive = true
        }
    }

    private fun listen() {
        getPreferences(MODE_PRIVATE).edit().putString("key", keyInput.text.toString().trim()).apply()
        tts.stop()
        // Направляем микрофон на Bluetooth-гарнитуру (очки), если она подключена
        @Suppress("DEPRECATION")
        audio.startBluetoothSco()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
        }
        recognizer.startListening(intent)
    }

    private fun stopSco() {
        @Suppress("DEPRECATION")
        audio.stopBluetoothSco()
    }

    private fun askClaude(userText: String) {
        log("Вы: $userText")
        history.add(JSONObject().put("role", "user").put("content", userText))
        while (history.size > 10) { history.removeAt(0); history.removeAt(0) }

        val apiKey = keyInput.text.toString().trim()
        Thread {
            try {
                val body = JSONObject()
                    .put("model", MODEL)
                    .put("max_tokens", 300)
                    .put("system", SYSTEM_PROMPT)
                    .put("messages", JSONArray(history))
                val req = Request.Builder()
                    .url("https://api.anthropic.com/v1/messages")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}: $raw")
                    val answer = JSONObject(raw).getJSONArray("content").getJSONObject(0).getString("text")
                    history.add(JSONObject().put("role", "assistant").put("content", answer))
                    runOnUiThread {
                        log("Claude: $answer")
                        tts.speak(answer, TextToSpeech.QUEUE_FLUSH, null, "reply")
                    }
                }
            } catch (e: Exception) {
                history.removeAt(history.size - 1) // чтобы роли в истории чередовались
                runOnUiThread { log("Ошибка: ${e.message}") }
            }
        }.start()
    }

    private fun log(line: String) {
        logView.append(line + "\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        silentTrack?.release()
        session?.release()
        recognizer.destroy()
        tts.shutdown()
        super.onDestroy()
    }
}
