package io.pocketusb.app

import android.content.Context
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection

internal object VentoyPackage {
    const val VERSION = "1.1.18"
    private const val ZIP_HASH = "082c478e8c432e1ac653899fcf50e3a4077a2851bc6112b5ddd30545962164a9"
    private const val RELEASE = "https://github.com/ventoy/Ventoy/releases/download/v$VERSION/ventoy-$VERSION-windows.zip"
    private const val DOWNLOAD_LIMIT = 64L * 1024 * 1024
    private const val CORE_SIZE = 2047 * 512
    private const val EFI_SIZE = 32 * 1024 * 1024

    fun prepare(
        context: Context, target: File, bytes: Long,
        step: (String) -> Unit, progress: (Long, Long) -> Unit,
    ) {
        val zip = getRelease(context, step, progress)
        step(context.getString(R.string.installing_ventoy))
        val id = UUID.randomUUID().toString().replace("-", "")
        ZipFile(zip).use { archive ->
            ImageBridge.ventoy(target, bytes, id) { out ->
                extract(context, archive, "boot/boot.img", false, out, 512, pad = false)
                extract(context, archive, "boot/core.img.xz", true, out, CORE_SIZE, pad = true)
                extract(context, archive, "ventoy/ventoy.disk.img.xz", true, out, EFI_SIZE, pad = false)
            }
        }
    }

    private fun getRelease(context: Context, step: (String) -> Unit, progress: (Long, Long) -> Unit): File {
        val cache = File(context.filesDir, "ventoy-$VERSION.zip")
        if (cache.isFile && sha256(cache) == ZIP_HASH) return cache
        step(context.getString(R.string.downloading_ventoy, VERSION))
        val temp = File.createTempFile("ventoy-", ".download", context.cacheDir)
        val connection = URL(RELEASE).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 20000
            connection.readTimeout = 30000
            check(connection.responseCode == 200) { context.getString(R.string.ventoy_http_error, connection.responseCode) }
            val length = connection.contentLengthLong
            check(length <= DOWNLOAD_LIMIT) { context.getString(R.string.ventoy_archive_large) }
            connection.inputStream.use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var received = 0L
                    var lastUpdate = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        received += n
                        check(received <= DOWNLOAD_LIMIT) { context.getString(R.string.ventoy_archive_large) }
                        out.write(buffer, 0, n)
                        if (received / buffer.size / 4 != lastUpdate) {
                            lastUpdate = received / buffer.size / 4
                            progress(received, length)
                        }
                    }
                }
            }
            step(context.getString(R.string.checking_ventoy_download))
            check(sha256(temp) == ZIP_HASH) { context.getString(R.string.ventoy_checksum_error) }
            java.nio.file.Files.move(temp.toPath(), cache.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return cache
        } finally {
            connection.disconnect()
            temp.delete()
        }
    }

    private fun extract(context: Context, zip: ZipFile, path: String, xz: Boolean, out: OutputStream, bytes: Int, pad: Boolean) {
        val item = checkNotNull(zip.getEntry("ventoy-$VERSION/$path")) { context.getString(R.string.ventoy_path_missing, path) }
        zip.getInputStream(item).use { packed ->
            val input: InputStream = if (xz) XZInputStream(packed, 64 * 1024) else packed
            input.use {
                val buffer = ByteArray(128 * 1024)
                var left = bytes
                while (left > 0) {
                    val count = it.read(buffer, 0, minOf(buffer.size, left))
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    left -= count
                }
                check(it.read() < 0 && (left == 0 || pad && left < bytes)) { context.getString(R.string.ventoy_path_length, path) }
                if (left > 0) out.write(ByteArray(left))
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
