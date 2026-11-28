package net.grassline.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** How much of a recording goes to the speech-to-text service at once.
 *  Keep this under MAX_VOICE_SECONDS in grassline-proto. */
const val VOICE_PART_MINUTES = 10

/** 16 kHz mono, 16-bit PCM, as [VoiceRecorder] records it. */
private const val VOICE_BYTES_PER_SECOND = 16_000 * 2
private const val WAV_HEADER = 44L

/** Records a voice message as a 16 kHz mono WAV file, for as long as it takes.
 *  The audio goes to the file as it is heard, so a crash loses none of it; [fixWavHeader] mends its header then. */
class VoiceRecorder {
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private var file: File? = null

    @Volatile
    private var recording = false

    /** Starts recording into [wav]; throws when the microphone cannot be used. */
    fun start(wav: File) {
        stop()
        val min = AudioRecord.getMinBufferSize(
            16_000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(min, 16_000)
        val r = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16_000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .build()
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            throw IOException("the microphone is not available")
        }
        val out = try {
            FileOutputStream(wav).also { writeWavHeader(it, 0) }
        } catch (e: Exception) {
            r.release()
            throw e
        }
        try {
            r.startRecording()
        } catch (e: Exception) {
            r.release()
            out.close()
            wav.delete()
            throw e
        }
        recording = true
        val t = Thread {
            try {
                out.use {
                    val buffer = ByteArray(bufferSize)
                    while (recording) {
                        val n = r.read(buffer, 0, buffer.size)
                        if (n > 0) it.write(buffer, 0, n)
                    }
                }
            } catch (_: Exception) {
                // What reached the file is kept; stop() mends its header.
            }
        }
        recorder = r
        thread = t
        file = wav
        t.start()
    }

    /** Stops recording; returns whether anything was recorded. An empty file is removed. */
    fun stop(): Boolean {
        val wav = file ?: return false
        file = null
        recording = false
        // stop() unblocks a read() that is waiting for the microphone.
        recorder?.let { runCatching { it.stop() } }
        thread?.let { runCatching { it.join(2_000) } }
        thread = null
        recorder?.release()
        recorder = null
        if (wav.length() <= WAV_HEADER) {
            wav.delete()
            return false
        }
        runCatching { fixWavHeader(wav) }
        return true
    }
}

private fun writeWavHeader(out: java.io.OutputStream, bytes: Long) {
    val size = bytes.coerceAtMost(0xffff_ffffL - 36).toInt()
    DataOutputStream(out).run {
        writeBytes("RIFF")
        le32(36 + size)
        writeBytes("WAVEfmt ")
        le32(16)
        le16(1) // PCM
        le16(1) // mono
        le32(16_000)
        le32(VOICE_BYTES_PER_SECOND)
        le16(2)
        le16(16)
        writeBytes("data")
        le32(size)
        flush()
    }
}

/** Sets the sizes in [wav]'s header from its length, which a recording that did not end well left at 0. */
fun fixWavHeader(wav: File) {
    RandomAccessFile(wav, "rw").use { f ->
        val header = java.io.ByteArrayOutputStream()
        writeWavHeader(header, (f.length() - WAV_HEADER).coerceAtLeast(0))
        f.seek(0)
        f.write(header.toByteArray())
    }
}

/** How long [wav] is, in seconds. */
fun wavSeconds(wav: File): Long = ((wav.length() - WAV_HEADER).coerceAtLeast(0)) / VOICE_BYTES_PER_SECOND

/** Where [wav] is cut for the speech-to-text service, as byte ranges of its audio: about [VOICE_PART_MINUTES]
 *  each, at the quietest moment of the half minute before, so that no word is cut in two. */
fun wavParts(wav: File): List<LongRange> {
    val total = ((wav.length() - WAV_HEADER).coerceAtLeast(0)) and 1L.inv()
    val part = VOICE_PART_MINUTES * 60L * VOICE_BYTES_PER_SECOND
    val window = 30 * VOICE_BYTES_PER_SECOND
    // 50 ms.
    val frame = VOICE_BYTES_PER_SECOND / 20
    val parts = mutableListOf<LongRange>()
    RandomAccessFile(wav, "r").use { f ->
        var start = 0L
        val buffer = ByteArray(window)
        while (total - start > part) {
            val from = start + part - window
            f.seek(WAV_HEADER + from)
            f.readFully(buffer)
            var quietest = buffer.size - frame
            var least = Long.MAX_VALUE
            for (at in 0..buffer.size - frame step frame) {
                var loud = 0L
                for (i in at until at + frame step 2) {
                    val sample = (buffer[i].toInt() and 0xff) or (buffer[i + 1].toInt() shl 8)
                    loud += kotlin.math.abs(sample)
                }
                if (loud < least) {
                    least = loud
                    quietest = at
                }
            }
            // In the middle of the quietest 50 ms.
            val cut = from + quietest + frame / 2
            parts += start until cut
            start = cut
        }
        if (total > start) parts += start until total
    }
    return parts
}

/** Writes the audio [range] of [wav] to [out] as a WAV file of its own. */
private fun writeWavPart(wav: File, range: LongRange, out: File) {
    val bytes = range.last - range.first + 1
    RandomAccessFile(wav, "r").use { f ->
        out.outputStream().buffered().use { o ->
            writeWavHeader(o, bytes)
            f.seek(WAV_HEADER + range.first)
            val buffer = ByteArray(64 * 1024)
            var left = bytes
            while (left > 0) {
                val n = f.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) break
                o.write(buffer, 0, n)
                left -= n
            }
        }
    }
}

private fun DataOutputStream.le16(v: Int) {
    write(v and 0xff)
    write((v ushr 8) and 0xff)
}

private fun DataOutputStream.le32(v: Int) {
    write(v and 0xff)
    write((v ushr 8) and 0xff)
    write((v ushr 16) and 0xff)
    write((v ushr 24) and 0xff)
}

/** Turns [audio] into text with the daemon's local model.
 *  [onUploaded] tells when the audio is sent and the answer is being waited for. */
suspend fun transcribeLocal(audio: File, onUploaded: () -> Unit = {}): String = withContext(Dispatchers.IO) {
    onUploaded()
    val bytes = audio.readBytes()
    RustBridge.transcribe(bytes) ?: throw IOException("speech to text: the daemon did not answer")
}

/** Turns [audio] into text with an OpenAI-style `audio/transcriptions` endpoint.
 *  [onUploaded] tells when the audio is sent and the answer is being waited for. */
suspend fun transcribe(t: Transcription, audio: File, onUploaded: () -> Unit = {}): String = withContext(Dispatchers.IO) {
    val boundary = "grassline-" + UUID.randomUUID()
    val conn = URL(t.url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15_000
        // Up to VOICE_PART_MINUTES of audio to get through.
        conn.readTimeout = 300_000
        conn.setRequestProperty("Authorization", "Bearer ${t.key}")
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.outputStream.buffered().use { out ->
            fun line(s: String = "") = out.write((s + "\r\n").toByteArray())
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"model\"")
            line()
            line(t.model)
            line("--$boundary")
            line("Content-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"")
            line("Content-Type: audio/wav")
            line()
            audio.inputStream().use { it.copyTo(out) }
            line()
            line("--$boundary--")
        }
        onUploaded()
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code !in 200..299) {
            // OpenAI and its look-alikes: {"error": {"message": …}}; others say it some other way.
            val why = json?.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json?.optString("message")?.takeIf { it.isNotBlank() }
                ?: body.take(200).ifBlank { conn.responseMessage }
            throw IOException("speech to text: $code $why")
        }
        json?.optString("text") ?: throw IOException("speech to text: unexpected answer: ${body.take(200)}")
    } finally {
        conn.disconnect()
    }
}

enum class VoicePhase { Idle, Recording, Saved, Uploading, Transcribing }

/** Where session [id] keeps its recording until it reaches the agent: the WAV, the text of each part
 *  already transcribed, and what went wrong last. Nothing else uses it, so each session has its own. */
private fun voiceDir(context: Context, id: String) = File(context.filesDir, "voice/$id")

private fun recordingIn(dir: File): File? = dir.listFiles { f -> f.name.endsWith(".wav") }?.firstOrNull()

/** A voice message on its way: recorded to the phone's storage, then turned into text for [onText].
 *  The recording is only deleted once its text is sent, or when the user discards it. */
class VoiceState(
    private val id: String,
    private val context: Context,
    private val scope: CoroutineScope,
    /** Sends the text; false when it could not be sent now. */
    private val onText: (String) -> Boolean,
) {
    private val recorder = VoiceRecorder()
    private val dir = voiceDir(context, id)
    private val errorFile = File(dir, "error.txt")
    /** The recording, while it is made and until it reaches the agent. */
    var file by mutableStateOf<File?>(null)
        private set
    var phase by mutableStateOf(VoicePhase.Idle)
        private set
    /** When the recording started. */
    var started by mutableLongStateOf(0L)
        private set
    /** How long the saved recording is, in seconds. */
    var seconds by mutableLongStateOf(0L)
        private set
    /** Which part is on its way, and of how many, for a recording that goes in more than one. */
    var progress by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    /** What went wrong last. */
    var error by mutableStateOf<String?>(null)
    internal var askPermission: () -> Unit = {}
    internal var saveAs: () -> Unit = {}
    /** A chat shows it; without one, it is dropped once its upload is over. */
    internal var shown = false
    /** The chat was left with this as all it has: it closes once this is sent. */
    internal var closeWhenDone = false

    init {
        // One that was not sent before, maybe before the app was closed or crashed while recording.
        recordingIn(dir)?.let {
            runCatching { fixWavHeader(it) }
            file = it
            seconds = wavSeconds(it)
            phase = VoicePhase.Saved
            error = runCatching { errorFile.readText() }.getOrNull()?.ifBlank { null }
        }
    }

    /** It is on its way to the agent, so leaving the chat must not drop it. */
    val busy: Boolean get() = phase == VoicePhase.Uploading || phase == VoicePhase.Transcribing

    /** There is a recording that has not reached the agent yet. */
    val held: Boolean get() = phase != VoicePhase.Idle

    fun start() {
        // One recording at a time: a saved one is sent or discarded first.
        if (phase != VoicePhase.Idle) return
        error = null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
        else askPermission()
    }

    internal fun begin() {
        if (phase != VoicePhase.Idle) return
        try {
            dir.mkdirs()
            val name = "grassline-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date()) + ".wav"
            val wav = File(dir, name)
            recorder.start(wav)
            file = wav
            started = System.currentTimeMillis()
            phase = VoicePhase.Recording
        } catch (e: Exception) {
            error = "cannot record: ${e.message ?: e}"
        }
    }

    /** Stops recording and keeps it, to be sent, saved elsewhere or discarded. */
    fun stop() {
        if (phase != VoicePhase.Recording) return
        if (recorder.stop()) {
            seconds = file?.let(::wavSeconds) ?: 0
            phase = VoicePhase.Saved
        } else {
            file = null
            phase = VoicePhase.Idle
            error = "nothing was recorded"
        }
    }

    /** Stops recording and sends what was said, once [t] turned it into text. */
    fun finish(t: Transcription) {
        stop()
        send(t)
    }

    /** Sends the saved recording, once [t] turned it into text. */
    fun send(t: Transcription) {
        if (phase != VoicePhase.Saved) return
        val audio = file ?: return
        upload(t, audio)
    }

    /** Deletes the saved recording, and what was transcribed of it. */
    fun discard() {
        if (phase != VoicePhase.Saved) return
        dir.deleteRecursively()
        file = null
        error = null
        phase = VoicePhase.Idle
    }

    /** Hands the saved recording to another app. */
    fun share(from: Context) {
        val audio = file ?: return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", audio)
        val send = Intent(Intent.ACTION_SEND)
            .setType("audio/wav")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        from.startActivity(Intent.createChooser(send, audio.name))
    }

    /** Copies the saved recording to [uri], one the user picked. */
    internal fun saveTo(uri: Uri) {
        val audio = file ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(uri) ?: throw IOException("cannot write there")
                    out.use { o -> audio.inputStream().use { it.copyTo(o) } }
                }
                Toast.makeText(context, "Recording saved", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                error = "cannot save the recording: ${e.message ?: e}"
            }
        }
    }

    private fun upload(t: Transcription, audio: File) {
        phase = VoicePhase.Uploading
        error = null
        errorFile.delete()
        scope.launch {
            var sent = false
            try {
                val text = withContext(Dispatchers.IO) {
                    val parts = wavParts(audio)
                    parts.mapIndexed { i, range ->
                        // A part transcribed by an earlier try is not sent again.
                        val done = File(dir, "part-$i.txt")
                        if (done.exists()) return@mapIndexed done.readText()
                        withContext(Dispatchers.Main) {
                            phase = VoicePhase.Uploading
                            progress = if (parts.size > 1) i + 1 to parts.size else null
                        }
                        val wav = File.createTempFile("voice", ".wav", context.cacheDir)
                        try {
                            writeWavPart(audio, range, wav)
                            val setTranscribing: () -> Unit = {
                                // The service does its work now: the send button says so.
                                scope.launch { if (phase == VoicePhase.Uploading) phase = VoicePhase.Transcribing }
                                Unit
                            }
                            val text = if (t.provider == "local") {
                                transcribeLocal(wav, setTranscribing)
                            } else {
                                transcribe(t, wav, setTranscribing)
                            }.trim()
                            done.writeText(text)
                            text
                        } finally {
                            wav.delete()
                        }
                    }.filter { it.isNotEmpty() }.joinToString(" ")
                }
                when {
                    text.isEmpty() -> fail("no speech was heard")
                    !onText(text) -> fail("not connected to the daemon; the recording is kept, send it again once connected")
                    else -> {
                        dir.deleteRecursively()
                        file = null
                        sent = true
                    }
                }
            } catch (e: Exception) {
                fail(e.message ?: e.toString())
            } finally {
                progress = null
                phase = if (sent) VoicePhase.Idle else VoicePhase.Saved
                if (!shown) release()
            }
        }
    }

    /** Keeps why it was not sent with the recording, for when the chat is opened again. */
    private fun fail(why: String) {
        error = why
        runCatching { errorFile.writeText(why) }
    }

    /** Nothing shows it and it is not on its way any more. */
    internal fun release() {
        voices.remove(id)
        // A recording that was not sent keeps its session.
        if (closeWhenDone && !held) RustBridge.close(id)
    }
}

/** Voice messages still on their way, by session: they go on while the app shows other screens. */
private val voices = HashMap<String, VoiceState>()
/** Outlives the chat that started an upload. */
private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** Whether session [id] has a voice message that is being uploaded or transcribed. */
fun voiceBusy(id: String): Boolean = voices[id]?.busy == true

/** Whether session [id] has a recording that has not reached the agent yet, being made, sent or saved for later. */
fun voiceHeld(context: Context, id: String): Boolean =
    voices[id]?.held ?: (recordingIn(voiceDir(context, id)) != null)

/** Closes session [id] once its voice message is sent. */
fun closeAfterVoice(id: String) {
    voices[id]?.closeWhenDone = true
}

@Composable
fun rememberVoice(sessionId: String, onText: (String) -> Boolean): VoiceState {
    val context = LocalContext.current.applicationContext
    val send by rememberUpdatedState(onText)
    val voice = remember(sessionId) {
        voices.getOrPut(sessionId) { VoiceState(sessionId, context, voiceScope) { send(it) } }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) voice.begin() else voice.error = "Grassline may not use the microphone."
    }
    voice.askPermission = { ask.launch(Manifest.permission.RECORD_AUDIO) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        if (uri != null) voice.saveTo(uri)
    }
    voice.saveAs = { voice.file?.let { save.launch(it.name) } }
    DisposableEffect(sessionId) {
        voice.shown = true
        voice.closeWhenDone = false
        onDispose {
            // Leaving keeps what was recorded, for when the chat is opened again.
            voice.stop()
            voice.shown = false
            // An upload that is already going keeps its state until it is there.
            if (!voice.busy) voice.release()
        }
    }
    // A locked phone stops the app from hearing the microphone: keep the screen on while recording.
    val view = LocalView.current
    val recording = voice.phase == VoicePhase.Recording
    DisposableEffect(recording) {
        view.keepScreenOn = recording
        onDispose { view.keepScreenOn = false }
    }
    return voice
}

/** A spinner and what it waits for, in place of the send button. */
@Composable
fun BusyLabel(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** How long it has been recording, as m:ss. */
@Composable
fun RecordingTime(since: Long, modifier: Modifier = Modifier) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(since) {
        while (true) {
            now = System.currentTimeMillis()
            delay(250)
        }
    }
    val s = ((now - since) / 1000).coerceAtLeast(0)
    Text("● Recording %d:%02d".format(s / 60, s % 60), modifier, color = MaterialTheme.colorScheme.error)
}
