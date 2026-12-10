package ai.pipilot.app.notifications

import ai.pipilot.app.MainActivity
import ai.pipilot.app.R
import ai.pipilot.app.container
import ai.pipilot.data.local.AlertEntity
import ai.pipilot.data.local.CacheDao
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.repository.Repositories
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** Which open alerts still need a notification. Pure: unit-tested. */
fun alertsToNotify(open: List<AlertItem>, alreadyNotified: Set<String>): List<AlertItem> =
    open.filter { it.resolvedAt == null && it.acknowledgedAt == null && it.id !in alreadyNotified && it.severity in setOf("warning", "critical") }

/** Posts one notification per new alert; remembers what was notified in the local cache. */
class AlertNotifier(private val context: Context, private val repos: Repositories, private val dao: CacheDao) {
    private val mutex = Mutex()

    fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_CRITICAL, "Critical alerts", NotificationManager.IMPORTANCE_HIGH).apply { description = "Pi health problems that need attention" })
        nm.createNotificationChannel(NotificationChannel(CH_WARNING, "Warnings", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Pi health warnings" })
    }

    suspend fun sync(): Int = mutex.withLock {
        if (repos.session.server.value == null) return 0
        val open = repos.alerts.alerts(openOnly = true)
        val notified = dao.notifiedIds().toSet()
        val fresh = alertsToNotify(open, notified)
        val allowed = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) fresh.forEach(::post)
        dao.putAlerts(open.map { a -> AlertEntity(a.id, a.kind, a.severity, a.message, a.startedAt, a.resolvedAt, notified = a.id in notified || (allowed && a in fresh)) })
        dao.pruneAlerts(System.currentTimeMillis() - 30L * 86_400_000)
        fresh.size
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun post(a: AlertItem) {
        val intent = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, if (a.severity == "critical") CH_CRITICAL else CH_WARNING)
            .setSmallIcon(R.drawable.ic_stat_pipilot)
            .setContentTitle(if (a.severity == "critical") "Pi needs attention" else "Pi warning")
            .setContentText(a.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(a.message))
            .setContentIntent(intent)
            .setAutoCancel(true)
            .setWhen(a.startedAt)
            .build()
        NotificationManagerCompat.from(context).notify(a.id.hashCode(), n)
    }

    companion object {
        const val CH_CRITICAL = "alerts.critical"
        const val CH_WARNING = "alerts.warning"
    }
}

/** Background poll (min. 15 min, network required) so alerts arrive while the app is closed. */
class AlertSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = try {
        applicationContext.container.notifier.sync()
        runCatching { applicationContext.container.updater.checkAndNotify() }
        Result.success()
    } catch (e: Exception) {
        Result.retry()
    }

    companion object {
        private const val NAME = "pipilot.alert-sync"
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<AlertSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }
        fun cancel(ctx: Context) { WorkManager.getInstance(ctx).cancelUniqueWork(NAME) }
    }
}
