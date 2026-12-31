package app.ytdl.downloader

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

enum class Phase { Idle, Fetching, Downloading, Processing, Saving, Done, Error }

enum class Quality(val label: String, val sort: String) {
    Best("Лучшее", "res,vcodec:h264,acodec:m4a"),
    P1080("1080p", "res:1080,vcodec:h264,acodec:m4a"),
    P720("720p", "res:720,vcodec:h264,acodec:m4a"),
    P480("480p", "res:480,vcodec:h264,acodec:m4a"),
    P360("360p", "res:360,vcodec:h264,acodec:m4a"),
}

data class UiState(
    val phase: Phase = Phase.Idle,
    val title: String = "",
    val progress: Float = 0f,
    val etaSeconds: Long = -1,
    val message: String = "",
    val engineReady: Boolean = false,
    val engineStatus: String = "Подготовка движка…",
    val ytdlpVersion: String = "",
) {
    val busy: Boolean
        get() = phase == Phase.Fetching || phase == Phase.Downloading ||
            phase == Phase.Processing || phase == Phase.Saving
}

/** Single place that talks to yt-dlp (via youtubedl-android) and exposes the state to the UI. */
object Downloader {
    private const val PROCESS_ID = "current-download"
    private const val SAVE_FOLDER = "YouTube Downloader"

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val initMutex = Mutex()
    @Volatile private var cancelRequested = false

    suspend fun ensureEngine(ctx: Context) = initMutex.withLock {
        if (_state.value.engineReady) return@withLock
        withContext(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(ctx.applicationContext)
                FFmpeg.getInstance().init(ctx.applicationContext)
                val version = readVersion(ctx.applicationContext)
                _state.update { it.copy(engineReady = true, engineStatus = "", ytdlpVersion = version) }
                maybeAutoUpdate(ctx.applicationContext)
            } catch (e: Exception) {
                _state.update { it.copy(engineStatus = "Не удалось запустить движок: ${e.message}") }
                throw e
            }
        }
    }

    suspend fun updateEngine(ctx: Context): String = withContext(Dispatchers.IO) {
        ensureEngine(ctx)
        val status = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
        val version = readVersion(ctx.applicationContext)
        _state.update { it.copy(ytdlpVersion = version) }
        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "yt-dlp обновлён до $version"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Уже последняя версия: $version"
            else -> "Обновление: $status"
        }
    }

    private fun readVersion(ctx: Context): String = runCatching {
        YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList<String>()).apply { addOption("--version") }).out.trim()
    }.getOrElse { runCatching { YoutubeDL.getInstance().version(ctx).orEmpty() }.getOrDefault("") }

    private const val PREFS = "ytdl_prefs"
    private const val KEY_LAST_UPDATE = "last_update_ms"

    /** yt-dlp goes stale quickly (YouTube changes), so refresh it at most once a day in the background. */
    private fun maybeAutoUpdate(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE, 0L)
        if (System.currentTimeMillis() - last < 24L * 3600 * 1000) return
        runCatching {
            YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)
            prefs.edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
            _state.update { it.copy(ytdlpVersion = readVersion(ctx)) }
        }
    }

    private fun looksLikeStaleYtdlp(e: Exception): Boolean {
        val m = e.message.orEmpty()
        return m.contains("403") || m.contains("Unable to extract", true) || m.contains("Sign in to confirm", true) ||
            m.contains("Requested format is not available", true) || m.contains("nsig", true)
    }

    private fun checkCancelled() {
        if (cancelRequested) throw InterruptedException("cancelled")
    }

    fun cancel() {
        cancelRequested = true
        runCatching { YoutubeDL.getInstance().destroyProcessById(PROCESS_ID) }
    }

    fun reset() {
        if (!_state.value.busy) _state.update { it.copy(phase = Phase.Idle, progress = 0f, etaSeconds = -1, message = "", title = "") }
    }

    suspend fun run(ctx: Context, url: String, audio: Boolean, quality: Quality) {
        cancelRequested = false
        val app = ctx.applicationContext
        val tmpDir = File(app.getExternalFilesDir(null) ?: app.filesDir, "tmp")
        try {
            _state.update { it.copy(phase = Phase.Fetching, title = "", progress = 0f, etaSeconds = -1, message = "Получаю информацию о видео…") }
            ensureEngine(app)
            withContext(Dispatchers.IO) {
                tmpDir.deleteRecursively(); tmpDir.mkdirs()
                try {
                    downloadOnce(app, url, audio, quality, tmpDir)
                } catch (e: Exception) {
                    if (cancelRequested || !looksLikeStaleYtdlp(e)) throw e
                    // Most likely the bundled yt-dlp is out of date: update it and try once more.
                    _state.update { it.copy(phase = Phase.Fetching, progress = 0f, message = "Обновляю yt-dlp и пробую ещё раз…") }
                    // If the update itself fails, report the original download error.
                    runCatching { YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE) }.onFailure { throw e }
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
                    _state.update { it.copy(ytdlpVersion = readVersion(app)) }
                    tmpDir.deleteRecursively(); tmpDir.mkdirs()
                    downloadOnce(app, url, audio, quality, tmpDir)
                }

                checkCancelled()
                val result = tmpDir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase() in setOf("mp4", "mp3", "m4a", "webm", "mkv", "opus") }
                    ?.maxByOrNull { it.length() }
                    ?: error("Файл не найден после скачивания")

                _state.update { it.copy(phase = Phase.Saving, message = "Сохраняю в «Загрузки»…") }
                val saved = saveToDownloads(app, result)
                tmpDir.deleteRecursively()
                _state.update { it.copy(phase = Phase.Done, progress = 1f, etaSeconds = -1, message = "Готово: Загрузки/$SAVE_FOLDER/$saved") }
            }
        } catch (e: Exception) {
            tmpDir.deleteRecursively()
            if (cancelRequested) {
                _state.update { it.copy(phase = Phase.Idle, progress = 0f, etaSeconds = -1, message = "Отменено") }
            } else {
                _state.update { it.copy(phase = Phase.Error, etaSeconds = -1, message = friendlyError(e)) }
            }
        }
    }

    /** One extraction (dump-single-json) is reused for the download, so the slow YouTube analysis runs only once. */
    private fun downloadOnce(app: Context, url: String, audio: Boolean, quality: Quality, tmpDir: File) {
        checkCancelled()
        val infoReq = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--flat-playlist")
            addOption("--dump-single-json")
        }
        val json = YoutubeDL.getInstance().execute(infoReq, PROCESS_ID).out
        checkCancelled()
        if (runCatching { JSONObject(json).optString("_type") }.getOrNull() == "playlist") {
            error("Это ссылка на плейлист или канал. Нужна ссылка на одно видео.")
        }
        val infoFile = File(tmpDir, "info.json").apply { writeText(json) }
        val title = runCatching { JSONObject(json).optString("title") }.getOrDefault("")
        _state.update { it.copy(title = title, message = "Скачиваю…", phase = Phase.Downloading, progress = 0f) }

        val request = YoutubeDLRequest(emptyList<String>()).apply {
            addOption("--load-info-json", infoFile.absolutePath)
            addOption("--no-mtime")
            addOption("--windows-filenames")
            addOption("--trim-filenames", "120")
            addOption("-o", "${tmpDir.absolutePath}/%(title)s [%(id)s].%(ext)s")
            if (audio) {
                addOption("-f", "bestaudio/best")
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "0")
            } else {
                addOption("-f", "bv*+ba/b")
                addOption("-S", quality.sort)
                addOption("--merge-output-format", "mp4")
            }
        }
        YoutubeDL.getInstance().execute(request, PROCESS_ID) { progress, eta, line ->
            val processing = line.contains("[Merger]") || line.contains("[ExtractAudio]") ||
                line.contains("[VideoConvertor]") || line.contains("[Fixup")
            _state.update {
                if (processing) it.copy(phase = Phase.Processing, progress = 1f, etaSeconds = -1, message = "Обработка (ffmpeg)…")
                else it.copy(phase = Phase.Downloading, progress = (progress / 100f).coerceIn(0f, 1f), etaSeconds = eta, message = "Скачиваю…")
            }
        }
    }

    private fun friendlyError(e: Exception): String {
        val raw = e.message.orEmpty()
        val line = raw.lines().lastOrNull { it.contains("ERROR") } ?: raw.lines().lastOrNull { it.isNotBlank() } ?: "Неизвестная ошибка"
        return line.removePrefix("ERROR:").trim().take(300)
    }

    /** Copies the finished file into the public Downloads collection (works without storage permissions on Android 10+). */
    private fun saveToDownloads(ctx: Context, file: File): String {
        val mime = when (file.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "application/octet-stream"
        }
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SAVE_FOLDER")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Не удалось создать файл в «Загрузках»")
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: error("Не удалось открыть файл для записи")
            values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return file.name
    }
}
