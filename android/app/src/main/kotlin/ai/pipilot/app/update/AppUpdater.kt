package ai.pipilot.app.update

import ai.pipilot.app.MainActivity
import ai.pipilot.app.R
import ai.pipilot.domain.repository.userMessage
import ai.pipilot.domain.model.AppUpdate
import ai.pipilot.domain.repository.Repositories
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** A 404 means the Pi's agent predates the update channel; say so instead of showing a bare "Route not found". */
internal fun checkFailureMessage(e: Throwable): String =
    if (e is ai.pipilot.domain.repository.ApiException && e.status == 404)
        "This Pi's agent is older than the app and has no update channel yet. Update the PiPilot agent on the Pi (see docs/ANDROID.md, In-app updates), then check again."
    else e.userMessage()

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAt: Long) : UpdateState
    data class Available(val update: AppUpdate) : UpdateState
    data class Downloading(val update: AppUpdate, val done: Long, val total: Long) : UpdateState
    /** Android needs "Install unknown apps" allowed for PiPilot before it can install. */
    data class NeedsPermission(val update: AppUpdate) : UpdateState
    data class Installing(val update: AppUpdate) : UpdateState
    data class Failed(val message: String, val update: AppUpdate?) : UpdateState
}

/** What the downloaded file actually contains (read with PackageManager). */
data class ArchiveFacts(val packageName: String?, val versionCode: Long, val signers: Set<String>)

/**
 * Decides whether a downloaded APK may be installed. Returns null when OK, otherwise the reason.
 * Pure: unit-tested. Android also refuses a differently signed update, but checking here gives a clear
 * message and refuses before the system dialog is ever shown.
 */
fun verifyUpdate(
    update: AppUpdate,
    downloadedSha256: String,
    installedPackage: String,
    installedVersion: Long,
    installedSigners: Set<String>,
    archive: ArchiveFacts?,
    signersReadable: Boolean = true,
): String? = when {
    !downloadedSha256.equals(update.sha256, ignoreCase = true) -> "The download is corrupted (SHA-256 mismatch). Try again."
    archive == null || archive.packageName == null -> "The downloaded file is not a valid APK."
    archive.packageName != installedPackage || update.appId != installedPackage -> "The APK is for a different app (${archive.packageName})."
    archive.versionCode != update.versionCode -> "The APK is version ${archive.versionCode}, but ${update.versionCode} was published."
    archive.versionCode <= installedVersion -> "This version is not newer than the installed one."
    signersReadable && (installedSigners.isEmpty() || archive.signers != installedSigners) ->
        "The APK is signed with a different key, so it was not installed."
    else -> null
}

fun isNewer(update: AppUpdate?, installedPackage: String, installedVersion: Long) =
    update != null && update.appId == installedPackage && update.versionCode > installedVersion

/**
 * In-app updates from the Pi: check → download (streamed, hashed) → verify → PackageInstaller session.
 * The first update after a manual (adb / file manager) install shows Android's confirmation dialog;
 * once PiPilot is the installer of record, Android 12+ installs later updates without a prompt.
 */
class AppUpdater(private val context: Context, private val repos: Repositories, private val scope: CoroutineScope) {
    private val pm = context.packageManager
    private val pkg = context.packageName
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private var job: Job? = null
    private var verifiedFile: Pair<Long, File>? = null

    val installedVersion: Long get() = PackageInfoCompat.getLongVersionCode(pm.getPackageInfo(pkg, 0))
    val installedVersionName: String get() = pm.getPackageInfo(pkg, 0).versionName ?: "?"

    fun canInstall(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || pm.canRequestPackageInstalls()

    fun check(): Job = scope.launch {
        if (busy()) return@launch
        _state.value = UpdateState.Checking
        _state.value = try {
            val latest = repos.updates.latest()
            if (isNewer(latest, pkg, installedVersion)) UpdateState.Available(latest!!) else UpdateState.UpToDate(System.currentTimeMillis())
        } catch (e: CancellationException) { throw e } catch (e: Throwable) { UpdateState.Failed(checkFailureMessage(e), null) }
    }

    /** Background check (WorkManager): notifies once per new version. */
    suspend fun checkAndNotify() {
        val latest = repos.updates.latest() ?: return
        if (!isNewer(latest, pkg, installedVersion)) return
        if (_state.value !is UpdateState.Downloading && _state.value !is UpdateState.Installing) _state.value = UpdateState.Available(latest)
        val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        if (prefs.getLong("notified", 0) >= latest.versionCode) return
        notify("PiPilot ${latest.versionName} is available", latest.notes.ifBlank { "Tap to update from your Pi." })
        prefs.edit().putLong("notified", latest.versionCode).apply()
    }

    private fun busy() = _state.value.let { it is UpdateState.Downloading || it is UpdateState.Installing || it is UpdateState.Checking }

    fun install(update: AppUpdate) {
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                val file = verifiedFile?.takeIf { it.first == update.versionCode && it.second.exists() }?.second ?: downloadAndVerify(update)
                if (!canInstall()) { _state.value = UpdateState.NeedsPermission(update); return@launch }
                _state.value = UpdateState.Installing(update)
                withContext(Dispatchers.IO) { commitSession(file) }
            } catch (e: CancellationException) {
                _state.value = UpdateState.Available(update); throw e
            } catch (e: Throwable) {
                _state.value = UpdateState.Failed(e.userMessage(), update)
            }
        }
    }

    fun cancel() { job?.cancel() }

    /** Opens Android's "Install unknown apps" page for PiPilot. */
    fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Call when the app returns to the foreground (e.g. back from the permission page). */
    fun onResume() {
        val s = _state.value
        if (s is UpdateState.NeedsPermission && canInstall()) install(s.update)
    }

    private suspend fun downloadAndVerify(update: AppUpdate): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "pipilot-${update.versionCode}.apk")
        _state.value = UpdateState.Downloading(update, 0, update.size)
        val sha = repos.updates.download(file) { done, total ->
            _state.value = UpdateState.Downloading(update, done, if (total > 0) total else update.size)
        }
        val archive = readArchive(file)
        val signersReadable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        verifyUpdate(update, sha, pkg, installedVersion, installedSigners(), archive, signersReadable)?.let { reason ->
            file.delete(); throw IllegalStateException(reason)
        }
        verifiedFile = update.versionCode to file
        file
    }

    private fun commitSession(file: File) {
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            file.inputStream().use { input -> session.openWrite("base.apk", 0, file.length()).use { out -> input.copyTo(out); session.fsync(out) } }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, id, Intent(context, UpdateInstallReceiver::class.java).setPackage(pkg), flags)
            session.commit(pi.intentSender)
        }
    }

    internal fun onInstallStatus(status: Int, message: String?) {
        val update = (_state.value as? UpdateState.Installing)?.update ?: (_state.value as? UpdateState.Available)?.update
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> Unit
            PackageInstaller.STATUS_SUCCESS -> _state.value = UpdateState.UpToDate(System.currentTimeMillis())
            PackageInstaller.STATUS_FAILURE_ABORTED -> _state.value = update?.let { UpdateState.Available(it) } ?: UpdateState.Idle
            else -> _state.value = UpdateState.Failed("Android refused the update: ${message ?: "status $status"}", update)
        }
    }

    // ---- package facts ----
    private fun readArchive(file: File): ArchiveFacts? {
        val info = archiveInfo(file.absolutePath) ?: return null
        return ArchiveFacts(info.packageName, PackageInfoCompat.getLongVersionCode(info), signersOf(info))
    }

    private fun installedSigners(): Set<String> = signersOf(packageInfo(pkg))

    @Suppress("DEPRECATION")
    private fun packageInfo(name: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pm.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
        else pm.getPackageInfo(name, PackageManager.GET_SIGNATURES)

    @Suppress("DEPRECATION")
    private fun archiveInfo(path: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        else pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES)

    @Suppress("DEPRECATION")
    private fun signersOf(info: PackageInfo): Set<String> {
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo ?: return emptySet()
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else info.signatures
        return certs.orEmpty().map { sha256(it.toByteArray()) }.toSet()
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    // ---- notifications ----
    fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    @SuppressLint("MissingPermission")
    internal fun notify(title: String, body: String) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_UPDATES, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_pipilot)
            .setContentTitle(title).setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open).setAutoCancel(true).build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n)
    }

    companion object {
        const val CHANNEL = "updates"
        const val EXTRA_OPEN_UPDATES = "ai.pipilot.open_updates"
        private const val NOTIFICATION_ID = 7_001
    }
}

/** Receives PackageInstaller session results. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                ?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        (context.applicationContext as? ai.pipilot.app.PiPilotApp)?.container?.updater
            ?.onInstallStatus(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}

/** After PiPilot replaced itself, say so (Android does not relaunch the app). */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? ai.pipilot.app.PiPilotApp ?: return
        app.container.updater.notify("PiPilot updated to ${app.container.updater.installedVersionName}", "Tap to open.")
    }
}
