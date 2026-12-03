package io.pocketusb.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.nio.file.Files
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

internal class WindowsMediaService : Service() {
    data class Request(val iso: ImageBridge.Pick, val name: String, val sizeGib: Int, val raw: Boolean)

    data class Status(
        val stage: String = "analysis",
        val started: Long = SystemClock.elapsedRealtime(),
        val bytes: Long = 0,
        val total: Long = 0,
        val imageBytes: Long = 0,
        val temporaryBytes: Long = 0,
        val cancelling: Boolean = false,
        val result: Result<File>? = null,
        val raw: Boolean = false,
    ) {
        val percent: Int get() = if (total <= 0) 0 else (100.0 * bytes / total).toInt().coerceIn(0, 100)
    }

    private class Job(val request: Request) {
        val signal = CancellationSignal()
        @Volatile var cancelled = false
            private set
        private var committed = false
        private var process: java.lang.Process? = null

        @Synchronized
        fun cancel() {
            if (committed || cancelled) return
            cancelled = true
            process?.destroyForcibly()
            thread(isDaemon = true) { signal.cancel() }
        }

        @Synchronized
        fun attach(child: java.lang.Process?) {
            process = child
            if (cancelled) child?.destroyForcibly()
        }

        fun checkCancelled() {
            if (cancelled) throw CancellationException()
        }

        @Synchronized
        fun publish(stage: File, target: File): File {
            checkCancelled()
            Files.move(stage.toPath(), target.toPath())
            committed = true
            return target
        }
    }

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val journal by lazy { OperationJournal(getSharedPreferences("journal", MODE_PRIVATE)) }
    private var running: Job? = null
    private var lastNotification = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            cancel()
            if (running == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val job = current
        if (job == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running != null) return START_NOT_STICKY
        running = job
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL, getString(R.string.boot_image_writer), NotificationManager.IMPORTANCE_LOW,
        ))
        startForeground(NOTIFICATION, notification(status ?: Status()))
        thread(name = "PocketUSB image writer") {
            val name = job.request.iso.name.filterNot(Char::isISOControl).take(200)
            log("source=$name, size=${job.request.iso.size ?: "unknown"}")
            val work = runCatching { writeImage(job) }
            val result = if (job.cancelled) Result.failure(CancellationException()) else work
            log(result.fold({ "OK" }, { if (job.cancelled) "CANCELLED" else it.stackTraceToString().take(6_000) }))
            main.post {
                running = null
                current = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                update(status?.copy(result = result) ?: Status(result = result))
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running?.cancel()
        super.onDestroy()
    }

    private fun notification(state: Status): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, WindowsMediaService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.pu_drive)
            .setContentTitle(getString(if (state.raw) R.string.linux_raw_usb else R.string.windows_usb))
            .setContentText(statusLabel(this, state))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, state.percent, state.total == 0L)
            .setContentIntent(open)
            .apply {
                if (!state.cancelling) addAction(Notification.Action.Builder(null, getString(R.string.cancel), stop).build())
            }
            .build()
    }

    private fun writeImage(job: Job): File {
        job.checkCancelled()
        val shared = Environment.getExternalStorageDirectory().canonicalFile
        val drives = File(shared, "PocketUSB")
        check(drives.isDirectory || drives.mkdirs()) { "WINDOWS_OUTPUT_FOLDER" }
        check(drives.canonicalFile == drives) { "WINDOWS_OUTPUT_FOLDER" }
        val target = File(drives, "${job.request.name}.img")
        check(!target.exists()) { "WINDOWS_NAME_EXISTS" }
        cleanInterrupted(drives)
        val staged = File(drives, ".pocket-windows-${UUID.randomUUID()}.part")
        val scratch = Files.createTempDirectory(cacheDir.toPath(), "windows-usb-").toFile()
        try {
            withIso(job, scratch) { descriptor ->
                runHelper(job, descriptor, staged, scratch)
            }
            return job.publish(staged, target).also { ImageBridge.recordRaw(this, it, job.request.raw) }
        } finally {
            runCatching { Files.deleteIfExists(staged.toPath()) }
                .onFailure { log("Cleanup IMG: ${it.message}") }
            if (!scratch.deleteRecursively()) log("Cleanup temporary files: ${scratch.name}")
        }
    }

    private fun cleanInterrupted(drives: File) {
        drives.listFiles()?.filter { it.isFile && STAGED.matches(it.name) }?.forEach { it.delete() }
        cacheDir.listFiles()?.filter { it.isDirectory && CACHE.matches(it.name) }?.forEach { it.deleteRecursively() }
    }

    private fun withIso(job: Job, scratch: File, use: (ParcelFileDescriptor) -> Unit) {
        val asset = contentResolver.openAssetFileDescriptor(job.request.iso.uri, "r", job.signal)
            ?: error("WINDOWS_READ_ISO")
        asset.use {
            val source = it.parcelFileDescriptor
            val fd = source.fileDescriptor
            val seekable = runCatching {
                val info = Os.fstat(fd)
                OsConstants.S_ISREG(info.st_mode) && info.st_size > 0 && it.startOffset == 0L &&
                    (it.declaredLength < 0 || it.declaredLength == info.st_size) &&
                    Os.lseek(fd, 0, OsConstants.SEEK_SET) == 0L
            }.getOrDefault(false)
            if (seekable) {
                use(source)
                return
            }

            val size = it.length.takeIf { length -> length >= 0 } ?: job.request.iso.size
            if (size != null) check(StatFs(scratch.path).availableBytes >= size + STORAGE_RESERVE) {
                "WINDOWS_NO_SPACE: ${size + STORAGE_RESERVE} 0"
            }
            val staging = File(scratch, "source.iso")
            phase("source_copy")
            it.createInputStream().use { input ->
                staging.outputStream().use { out ->
                    val buffer = ByteArray(1024 * 1024)
                    val poll = arrayOf(StructPollfd().apply {
                        this.fd = fd
                        events = OsConstants.POLLIN.toShort()
                    })
                    var copied = 0L
                    var last = 0L
                    while (true) {
                        job.checkCancelled()
                        if (Os.poll(poll, 250) == 0) continue
                        val read = input.read(buffer)
                        if (read < 0) break
                        check(StatFs(scratch.path).availableBytes >= read + STORAGE_RESERVE) { "WINDOWS_NO_SPACE" }
                        out.write(buffer, 0, read)
                        copied += read
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= 250) {
                            progress(copied, size ?: 0)
                            last = now
                        }
                    }
                    check(size == null || copied == size) { "WINDOWS_BAD_ISO" }
                }
            }
            job.checkCancelled()
            ParcelFileDescriptor.open(staging, ParcelFileDescriptor.MODE_READ_ONLY).use(use)
        }
    }

    private fun runHelper(job: Job, source: ParcelFileDescriptor, output: File, scratch: File) {
        job.checkCancelled()
        val helper = File(applicationInfo.nativeLibraryDir, "libpocketusb_windows.so")
        check(helper.canExecute()) { "WINDOWS_HELPER_MISSING" }
        val socket = File(scratch, "iso.sock")
        val mode = if (job.request.raw) listOf("--raw") else emptyList()
        val child = ProcessBuilder(listOf(helper.path) + mode + listOf("--socket", socket.path, output.path,
            scratch.path, job.request.sizeGib.toString(), android.os.Process.myPid().toString()))
            .redirectErrorStream(true).start()
        job.attach(child)
        try {
            child.outputStream.close()
            val errors = ArrayDeque<String>()
            child.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    job.checkCancelled()
                    val fields = line.split(' ', limit = 3)
                    when (fields[0]) {
                        "FD" -> ImageBridge.sendDescriptor(socket, source)
                        "STAGE" -> phase(fields[1])
                        "SOURCE" -> log("filesystem=${fields[1]}")
                        "BOOT" -> log("boot=${line.substringAfter(' ')}")
                        "PROGRESS" -> progress(fields[1].toLong(), fields[2].toLong())
                        "SPACE" -> {
                            val image = fields[1].toLong()
                            val temporary = fields[2].toLong()
                            log("image=$image temporary=$temporary")
                            publishStatus { it.copy(imageBytes = image, temporaryBytes = temporary) }
                        }
                        else -> {
                            if (errors.size == 24) errors.removeFirst()
                            errors.addLast(line.take(500))
                        }
                    }
                }
            }
            val exit = child.waitFor()
            job.checkCancelled()
            val failure = if (job.request.raw) "RAW_HELPER_EXIT" else "WINDOWS_HELPER_EXIT"
            check(exit == 0) { "$failure $exit\n${errors.joinToString("\n")}" }
        } finally {
            if (child.isAlive) {
                child.destroyForcibly()
                child.waitFor()
            }
            job.attach(null)
        }
    }

    private fun phase(stage: String) {
        log(stage)
        val started = SystemClock.elapsedRealtime()
        publishStatus { it.copy(stage = stage, started = started, bytes = 0, total = 0) }
    }

    private fun progress(bytes: Long, total: Long) = publishStatus { it.copy(bytes = bytes, total = total) }

    private fun publishStatus(change: (Status) -> Status) {
        main.post {
            val previous = status ?: return@post
            if (previous.result != null || previous.cancelling) return@post
            val next = change(previous)
            update(next)
            val now = SystemClock.elapsedRealtime()
            if (next.stage != previous.stage || now - lastNotification >= 1000) {
                notifications.notify(NOTIFICATION, notification(next))
                lastNotification = now
            }
        }
    }

    private fun log(message: String) {
        val operation = if (running?.request?.raw == true) "Linux / RAW" else "Windows USB"
        journal.append("${DateFormat.getDateTimeInstance().format(Date())} · $operation · $message")
    }

    companion object {
        private const val CANCEL = "io.pocketusb.app.CANCEL_WINDOWS_MEDIA"
        private const val CHANNEL = "windows-media"
        private const val NOTIFICATION = 82
        private const val STORAGE_RESERVE = 128L * 1024 * 1024
        private val STAGED = Regex("\\.pocket-windows-[0-9a-f-]{36}\\.part")
        private val CACHE = Regex("windows-usb-[0-9]+")
        private val main = Handler(Looper.getMainLooper())
        private var current: Job? = null
        private var status: Status? = null
        var listener: ((Status?) -> Unit)? = null
            set(value) {
                field = value
                value?.invoke(status)
            }

        private fun update(value: Status?) {
            status = value
            listener?.invoke(value)
        }

        fun start(context: Context, request: Request) {
            check(current == null)
            current = Job(request)
            update(Status(stage = if (request.raw) "raw_analysis" else "analysis", raw = request.raw))
            try {
                context.startForegroundService(Intent(context, WindowsMediaService::class.java))
            } catch (failure: Exception) {
                current = null
                update(Status(result = Result.failure(failure), raw = request.raw))
            }
        }

        fun cancel() {
            current?.cancel()
            if (current?.cancelled == true) update(status?.copy(cancelling = true))
        }

        fun consumeResult() = update(null)

        fun statusLabel(context: Context, status: Status): String = context.getString(
            if (status.cancelling) R.string.windows_cancelling else when (status.stage) {
                "source_copy" -> R.string.windows_source_copy
                "space" -> R.string.windows_space
                "partition" -> R.string.windows_partition
                "format" -> R.string.windows_format
                "extract" -> R.string.windows_extract
                "boot_recovery" -> R.string.windows_boot_recovery
                "raw_analysis" -> R.string.raw_analysis
                "raw_write" -> R.string.raw_write
                "wim_stage" -> R.string.windows_wim_stage
                "split" -> R.string.windows_split
                "install_parts" -> R.string.windows_install_parts
                "verify" -> R.string.windows_verify
                "save" -> R.string.windows_save
                else -> R.string.windows_analysis
            }
        )
    }
}
