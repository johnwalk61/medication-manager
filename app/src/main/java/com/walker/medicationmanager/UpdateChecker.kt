package com.walker.medicationmanager

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdate(val versionName: String, val downloadUrl: String, val notes: String, val apkName: String)

/** Checks the public GitHub repo's latest release and offers an in-app update. */
object UpdateChecker {
    private const val OWNER = "johnwalk61"

    fun installedVersion(context: Context): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0"
    } catch (e: Exception) {
        "0.0"
    }

    fun isNewer(installed: String, latest: String): Boolean {
        val a = installed.split(".").map { it.toIntOrNull() ?: 0 }
        val b = latest.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val av = a.getOrElse(i) { 0 }; val bv = b.getOrElse(i) { 0 }
            if (bv != av) return bv > av
        }
        return false
    }

    sealed interface UpdateCheckOutcome {
        data class Found(val update: AppUpdate) : UpdateCheckOutcome
        data class UpToDate(val latestTag: String) : UpdateCheckOutcome
        data class Failed(val message: String) : UpdateCheckOutcome
    }

    /** Silent check for automatic resume checks: null on no-update and on any failure. */
    suspend fun check(context: Context, repo: String): AppUpdate? =
        (checkVerbose(context, repo) as? UpdateCheckOutcome.Found)?.update

    /** Like [check], but distinguishes up-to-date from a failed check so the UI can say so. */
    suspend fun checkVerbose(context: Context, repo: String): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        try {
            val connection = (URL("https://api.github.com/repos/$OWNER/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "MedicationManager-Updater")
                connectTimeout = 10000
                readTimeout = 10000
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val errBody = runCatching { connection.errorStream?.bufferedReader()?.readText().orEmpty() }.getOrDefault("")
                val snippet = errBody.replace(Regex("\\s+"), " ").trim().take(140).ifBlank { "no response body" }
                return@withContext UpdateCheckOutcome.Failed("GitHub API returned $code: $snippet")
            }
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(text)
            val tag = root.optString("tag_name").removePrefix("v")
            if (tag.isBlank()) return@withContext UpdateCheckOutcome.Failed("GitHub release response had no tag")
            if (!isNewer(installedVersion(context), tag)) return@withContext UpdateCheckOutcome.UpToDate(tag)
            val assets = root.optJSONArray("assets")
                ?: return@withContext UpdateCheckOutcome.Failed("Release v$tag had no assets")
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    return@withContext UpdateCheckOutcome.Found(
                        AppUpdate(
                            versionName = tag,
                            downloadUrl = asset.optString("browser_download_url"),
                            notes = root.optString("body"),
                            apkName = name
                        )
                    )
                }
            }
            UpdateCheckOutcome.Failed("Release v$tag has no .apk asset")
        } catch (e: Exception) {
            UpdateCheckOutcome.Failed("Update check failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun download(context: Context, update: AppUpdate): File = withContext(Dispatchers.IO) {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "updates").apply { mkdirs() }
        val out = File(dir, update.apkName)
        val connection = (URL(update.downloadUrl).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", "MedicationManager-Updater")
            connectTimeout = 15000
            readTimeout = 120000
            instanceFollowRedirects = true
        }
        connection.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
        out
    }

    /** Opens the system installer for a downloaded APK. Returns false if the user must first allow installs from this app. */
    fun openInstaller(context: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }
}
