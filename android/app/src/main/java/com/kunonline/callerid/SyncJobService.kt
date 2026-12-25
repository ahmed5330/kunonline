package com.kunonline.callerid

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlin.concurrent.thread

class SyncJobService : JobService() {
    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        if (!KunApi.hasSession(app)) {
            cancel(app)
            return false
        }
        worker = thread(name = "kun-caller-sync") {
            try {
                // Skip duplicate order-alert polling if the foreground monitor is already active.
                if (!OrderAlerts.isEnabled(app)) {
                    runCatching { OrderNotifications.poll(this) }
                }
                val result = runCatching { KunApi.syncWithStoredSession(app) }.getOrNull()
                val shouldRetry = result?.ok == false && KunApi.hasSession(app)
                if (!KunApi.hasSession(app)) cancel(app)
                jobFinished(params, shouldRetry)
            } finally {
                worker = null
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        worker = null
        return KunApi.hasSession(applicationContext)
    }

    companion object {
        private const val JOB_ID = 24091
        private const val PERIOD_MS = 15L * 60L * 1000L

        fun schedule(context: Context): Boolean = runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return@runCatching false
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, SyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(PERIOD_MS)
                .build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }.getOrDefault(false)

        fun cancel(context: Context) {
            runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
        }
    }
}
