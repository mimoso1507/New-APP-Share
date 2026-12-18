package com.ilmer.apkextractor

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Copia los APK de una app (base + splits) dentro de un ZIP, junto con un archivo
 * info.txt que describe la app (paquete, versión, huella de la firma, etc.).
 */
object ApkZipper {

    /** "Nombre de la app_v1.2.3", sin caracteres que no se permiten en nombres de archivo. */
    fun baseName(app: AppEntry): String {
        fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.')
        val name = clean(app.label).ifEmpty { app.packageName }
        val version = clean(app.versionName).ifEmpty { "0" }
        return "${name}_v${version}"
    }

    fun suggestedFileName(app: AppEntry): String = "${baseName(app)}.zip"

    /** Nombre del APK dentro del ZIP: el principal lleva el nombre y versión de la app. */
    private fun entryName(app: AppEntry, index: Int, file: java.io.File) =
        if (index == 0) "${baseName(app)}.apk" else file.name

    /** @param onProgress recibe bytes copiados y total de bytes. */
    fun writeZip(
        context: Context,
        app: AppEntry,
        out: OutputStream,
        extras: List<ExtraSource> = emptyList(),
        onProgress: (Long, Long) -> Unit,
    ) {
        val files = app.apkFiles
        // Si una carpeta no se puede leer, se anota en info.txt y se sigue con lo demás.
        val extraErrors = mutableListOf<String>()
        val extraFiles = extras.flatMap { src ->
            runCatching { src.list(context) }.getOrElse {
                extraErrors += "${src.label}: ${it.message}"
                emptyList()
            }
        }
        val total = files.sumOf { it.length() } + extraFiles.sumOf { it.size }
        var copied = 0L
        val buffer = ByteArray(256 * 1024)

        ZipOutputStream(out.buffered()).use { zip ->
            // Los APK ya vienen comprimidos; nivel rápido para no gastar tiempo de más.
            zip.setLevel(Deflater.BEST_SPEED)

            zip.putNextEntry(ZipEntry("info.txt"))
            zip.write(buildInfo(context, app, extras, extraFiles, extraErrors).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            files.forEachIndexed { index, file ->
                // El primero siempre es el APK base; los demás conservan su nombre (split_config.xxx.apk).
                val name = entryName(app, index, file)
                zip.putNextEntry(ZipEntry("apks/$name"))
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        zip.write(buffer, 0, read)
                        copied += read
                        onProgress(copied, total)
                    }
                }
                zip.closeEntry()
            }

            val used = HashSet<String>()
            for (f in extraFiles) {
                if (!used.add(f.zipPath)) continue
                try {
                    zip.putNextEntry(ZipEntry(f.zipPath))
                    f.open().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            zip.write(buffer, 0, read)
                            copied += read
                            onProgress(copied, total)
                        }
                    }
                    zip.closeEntry()
                } catch (e: Exception) {
                    runCatching { zip.closeEntry() }
                }
            }
        }
    }

    private fun buildInfo(
        context: Context,
        app: AppEntry,
        extras: List<ExtraSource>,
        extraFiles: List<ExtraFile>,
        extraErrors: List<String>,
    ): String {
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val sb = StringBuilder()
        sb.appendLine("Nombre: ${app.label}")
        sb.appendLine("Paquete: ${app.packageName}")
        sb.appendLine("Version: ${app.versionName} (code ${app.versionCode})")
        sb.appendLine("minSdk: ${if (Build.VERSION.SDK_INT >= 24) app.info.minSdkVersion else "?"}")
        sb.appendLine("targetSdk: ${app.info.targetSdkVersion}")
        sb.appendLine("App del sistema: ${if (app.isSystem) "si" else "no"}")
        sb.appendLine("Split APKs: ${if (app.isSplit) "si" else "no"}")
        sb.appendLine("Extraido: $date en Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine()
        sb.appendLine("Archivos:")
        app.apkFiles.forEachIndexed { i, f ->
            val name = entryName(app, i, f)
            sb.appendLine("  apks/$name  (${f.length()} bytes)")
        }
        if (extras.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Datos extra incluidos (carpeta datos/): ${extraFiles.size} archivos, ${extraFiles.sumOf { it.size }} bytes")
            extras.forEach { sb.appendLine("  ${it.label}") }
            extraErrors.forEach { sb.appendLine("  ERROR $it") }
            sb.appendLine("Para restaurarlos, copia el contenido de datos/Android/... a la misma ruta en el telefono.")
        }
        sb.appendLine()
        sb.appendLine("Firma original (SHA-256 del certificado):")
        signingSha256(context, app.packageName).forEach { sb.appendLine("  $it") }
        if (app.isSplit) {
            sb.appendLine()
            sb.appendLine("Nota: esta app usa split APKs. Para reinstalarla hay que instalar")
            sb.appendLine("todos los APK juntos (por ejemplo: adb install-multiple apks/*.apk).")
        }
        return sb.toString()
    }

    @Suppress("DEPRECATION")
    private fun signingSha256(context: Context, pkg: String): List<String> = try {
        val pm = context.packageManager
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val si = pi.signingInfo
            when {
                si == null -> emptyArray<android.content.pm.Signature>()
                si.hasMultipleSigners() -> si.apkContentsSigners
                else -> si.signingCertificateHistory
            }
        } else {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
        }
        sigs.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString(":") { "%02X".format(it) }
        }.ifEmpty { listOf("(no disponible)") }
    } catch (e: Exception) {
        listOf("(no disponible: ${e.message})")
    }
}
