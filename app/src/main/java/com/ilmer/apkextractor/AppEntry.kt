package com.ilmer.apkextractor

import android.content.pm.ApplicationInfo
import java.io.File

/** Una app instalada y los archivos APK que la componen. */
data class AppEntry(
    val label: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    val info: ApplicationInfo,
) {
    /** APK principal + APKs divididos (split APKs), si los hay. */
    val apkFiles: List<File>
        get() = buildList {
            add(File(info.sourceDir))
            info.splitSourceDirs?.forEach { add(File(it)) }
        }

    val totalBytes: Long get() = apkFiles.sumOf { it.length() }

    val isSplit: Boolean get() = !info.splitSourceDirs.isNullOrEmpty()
}
