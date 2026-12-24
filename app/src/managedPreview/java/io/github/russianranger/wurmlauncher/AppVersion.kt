package io.github.russianranger.wurmlauncher

import android.content.Context
import java.io.File

/** The installed package is the only source for version text; see version.properties. */
object AppVersion {
    fun name(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    fun diagnostics(context: Context) = ClientNativeHeap.packaged(File(context.applicationInfo.nativeLibraryDir))
}
