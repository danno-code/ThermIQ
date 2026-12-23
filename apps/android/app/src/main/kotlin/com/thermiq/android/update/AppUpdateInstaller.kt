package com.thermiq.android.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Handles cleanup, unknown-sources permission handoff, and FileProvider installation intent
 * for self-hosted ThermIQ APK updates.
 */
object AppUpdateInstaller {
    private val versionFileRegex = Regex("""^thermiq-(\d+)\.apk$""")

    fun updatesDir(context: Context): File = File(context.applicationContext.cacheDir, "updates")

    fun cleanupOldApks(context: Context, installedVersionCode: Int) {
        val dir = updatesDir(context)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name.endsWith(".part")) {
                file.delete()
                return@forEach
            }
            val version = versionFileRegex.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
            if (version != null && version <= installedVersionCode) {
                file.delete()
            }
        }
    }

    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openUnknownSourcesSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun launchPackageInstaller(context: Context, apkFile: File) {
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
