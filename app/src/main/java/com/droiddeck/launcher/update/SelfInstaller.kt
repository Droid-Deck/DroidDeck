package com.droiddeck.launcher.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.Hashes
import com.android.apksig.ApkVerifier
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.Certificate

object SelfInstaller {
    const val ACTION_STATUS = "com.droiddeck.launcher.update.INSTALL_STATUS"

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    fun permissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun download(context: Context, apk: AppUpdates.Apk, progress: (Int) -> Unit): File =
        download(context, apk, progress, ::validateDownloaded)

    internal fun download(
        context: Context,
        apk: AppUpdates.Apk,
        progress: (Int) -> Unit,
        validate: (Context, File, AppUpdates.Apk) -> Unit,
    ): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create update directory")
        val target = updateFile(context, apk)
        val root = dir.canonicalFile
        if (target.canonicalFile.parentFile != root) throw IOException("Invalid update path")
        val resumeMarker = File(target.path + ".resume.properties")
        dir.listFiles()?.forEach { if (it != target && it != resumeMarker) FileUtils.delete(it) }
        if (cachedDownloadValid(context, target, apk, validate)) {
            progress(100)
            return target
        }
        val ok = Downloader.downloadFile(apk.url, target, true, apk.sha256) { f -> progress(if (f < 0) -1 else (f * 100).toInt()) }
        if (!ok) throw IOException(context.getString(R.string.selfinst_download_failed))
        try {
            if (apk.size > 0 && target.length() != apk.size) {
                throw IOException(context.getString(R.string.selfinst_size_mismatch))
            }
            if (!apk.sha256.equals(Hashes.sha256(target), ignoreCase = true)) {
                throw IOException(context.getString(R.string.selfinst_checksum_mismatch))
            }
            validate(context, target, apk)
        } catch (e: Exception) {
            FileUtils.delete(target)
            throw e
        }
        return target
    }

    internal fun updateFile(context: Context, apk: AppUpdates.Apk): File =
        File(File(context.cacheDir, "updates"), "${apk.sha256.lowercase()}.apk")

    private fun cachedDownloadValid(
        context: Context,
        target: File,
        apk: AppUpdates.Apk,
        validate: (Context, File, AppUpdates.Apk) -> Unit,
    ): Boolean {
        if (!target.isFile || apk.sha256.isBlank()) return false
        if (apk.size > 0 && target.length() != apk.size) return false
        val actual = runCatching { Hashes.sha256(target) }
            .onFailure { FileUtils.delete(target) }
            .getOrNull() ?: return false
        if (!apk.sha256.equals(actual, ignoreCase = true)) return false
        return runCatching { validate(context, target, apk) }
            .onFailure { FileUtils.delete(target) }
            .isSuccess
    }

    private fun validateDownloaded(context: Context, file: File, apk: AppUpdates.Apk) {
        if (apk.packageName != context.packageName) {
            throw IOException(context.getString(R.string.selfinst_wrong_package, apk.packageName, context.packageName))
        }
        if (!Regex("^[0-9a-fA-F]{64}$").matches(apk.signerSha256)) throw IOException(context.getString(R.string.selfinst_metadata_signer))

        val downloadedSigners = verifiedApk(file)
        val installedApk = File(context.applicationInfo.sourceDir)
        val installedSigners = verifiedApk(installedApk)
        if (!compatibleUpdate(installedSigners.device, downloadedSigners.device) ||
            !compatibleUpdate(installedSigners.producer, downloadedSigners.producer)) {
            throw IOException(context.getString(R.string.selfinst_wrong_signer))
        }
        if (downloadedSigners.producer.current.none { it.equals(apk.signerSha256, true) }) {
            throw IOException(context.getString(R.string.selfinst_metadata_signer))
        }
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw IOException(context.getString(R.string.selfinst_unreadable))
        if (info.packageName != context.packageName) {
            throw IOException(context.getString(R.string.selfinst_apk_wrong_package, info.packageName, context.packageName))
        }
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (code != apk.versionCode.toLong()) {
            throw IOException(context.getString(R.string.selfinst_version_mismatch, code, apk.versionCode))
        }
        if (code < BuildConfig.VERSION_CODE.toLong()) {
            throw IOException(context.getString(R.string.selfinst_downgrade, code, BuildConfig.VERSION_CODE))
        }

    }

    internal data class VerifiedIdentity(val current: Set<String>, val lineage: Set<String>)
    internal data class VerifiedApk(val device: VerifiedIdentity, val producer: VerifiedIdentity)

    internal fun compatibleUpdate(installed: VerifiedIdentity, downloaded: VerifiedIdentity): Boolean =
        downloaded.current.any { it in installed.current } || installed.current.any { it in downloaded.lineage }

    internal fun verifiedApk(file: File): VerifiedApk =
        verifiedIdentities(Build.VERSION.SDK_INT) { min, max -> verifiedSigners(file, min, max) }

    // SDK-targeted rotation can leave the device on an older signer than the catalog publisher.
    internal fun verifiedIdentities(sdk: Int, verify: (Int, Int?) -> VerifiedIdentity): VerifiedApk =
        VerifiedApk(device = verify(sdk, sdk), producer = verify(maxOf(sdk, Build.VERSION_CODES.P), null))

    private fun verifiedSigners(file: File, minSdk: Int, maxSdk: Int?): VerifiedIdentity {
        val result = try {
            val verifier = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(minSdk)
            if (maxSdk != null) verifier.setMaxCheckedPlatformVersion(maxSdk)
            verifier.build().verify()
        } catch (e: Exception) {
            throw IOException("Could not verify APK signatures", e)
        }
        if (!result.isVerified) throw IOException("APK signature verification failed")
        if (result.signerCertificates.isEmpty()) throw IOException("APK has no verified signer")
        fun digests(certificates: Collection<Certificate>): Set<String> = certificates.mapTo(LinkedHashSet()) { certificate ->
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02x".format(it) }
        }
        return VerifiedIdentity(
            digests(result.signerCertificates),
            digests(result.signingCertificateLineage?.certificatesInLineage.orEmpty()),
        )
    }

    @Suppress("DEPRECATION")
    internal fun archiveSignerDigests(info: android.content.pm.PackageInfo): List<String> {
        val certificates = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null)
            ?: info.signatures
        return certificates.orEmpty().map { certificate ->
            MessageDigest.getInstance("SHA-256").digest(certificate.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }

    fun install(context: Context, apk: File, packageName: String = context.packageName, action: String = ACTION_STATUS,
                onSession: (Int) -> Unit = {}) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            // A session that fails before commit is abandoned, so a retry doesn't leave a staged install behind.
            try {
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        input.copyTo(out, 1 shl 16)
                        session.fsync(out)
                    }
                }
            } catch (e: Exception) {
                runCatching { session.abandon() }
                throw e
            }
            val status = Intent(action).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            onSession(id)
            session.commit(PendingIntent.getBroadcast(context, id, status, flags).intentSender)
        }
    }

    fun safeConfirmIntent(context: Context, confirm: Intent): Intent? {
        val target = confirm.resolveActivity(context.packageManager) ?: return null
        val info = runCatching { context.packageManager.getApplicationInfo(target.packageName, 0) }.getOrNull() ?: return null
        if (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0) return null
        return Intent(confirm).setComponent(target).apply {
            flags = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION).inv()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun describeFailure(context: Context, status: Int, message: String?): String = when {
        message?.contains("VERSION_DOWNGRADE") == true -> context.getString(R.string.upd_fail_downgrade)
        status == PackageInstaller.STATUS_FAILURE_CONFLICT || message?.contains("UPDATE_INCOMPATIBLE") == true ->
            context.getString(R.string.upd_fail_signature)
        status == PackageInstaller.STATUS_FAILURE_STORAGE -> context.getString(R.string.upd_fail_storage)
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> context.getString(R.string.upd_fail_aborted)
        else -> message?.let { context.getString(R.string.upd_fail_with_message, it) } ?: context.getString(R.string.upd_fail_generic)
    }
}
