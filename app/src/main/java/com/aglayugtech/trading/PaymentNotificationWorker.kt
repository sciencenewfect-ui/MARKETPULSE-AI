
package com.aglayugtech.trading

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
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore

class PaymentNotificationWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    private val appContext = context.applicationContext

    companion object {
        const val ADMIN_UID = "633wZSCp4rYXP9hcPtn3rAZsoiL2"
        const val CHANNEL_ID = "marketpulse_payment_alerts"
        const val PREFS_NAME = "marketpulse_payment_notifications"
        const val SEEN_IDS_KEY = "seen_pending_ids"
        const val BASELINE_KEY = "baseline_created"
    }

    override suspend fun doWork(): ListenableWorker.Result {
        return try {
            val currentUser = FirebaseAuth.getInstance().currentUser

            if (currentUser == null || currentUser.uid != ADMIN_UID) {
                return ListenableWorker.Result.success()
            }

            if (
                Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return ListenableWorker.Result.success()
            }

            if (!NotificationManagerCompat.from(appContext)
                    .areNotificationsEnabled()
            ) {
                return ListenableWorker.Result.success()
            }

            createNotificationChannel()

            val snapshot = Tasks.await(
                FirebaseFirestore.getInstance()
                    .collection("paymentRequests")
                    .whereEqualTo("status", "pending")
                    .get()
            )

            val currentIds = snapshot.documents
                .map { it.id }
                .toSet()

            val prefs = appContext.getSharedPreferences(
                PREFS_NAME,
                Context.MODE_PRIVATE
            )

            val baselineCreated = prefs.getBoolean(
                BASELINE_KEY,
                false
            )

            if (!baselineCreated) {
                prefs.edit()
                    .putStringSet(
                        SEEN_IDS_KEY,
                        currentIds.toMutableSet()
                    )
                    .putBoolean(BASELINE_KEY, true)
                    .apply()

                return ListenableWorker.Result.success()
            }

            val previousIds = prefs.getStringSet(
                SEEN_IDS_KEY,
                emptySet()
            )?.toSet() ?: emptySet()

            val newIds = currentIds - previousIds

            if (newIds.isNotEmpty()) {
                showNotification(newIds.size)
            }

            prefs.edit()
                .putStringSet(
                    SEEN_IDS_KEY,
                    currentIds.toMutableSet()
                )
                .apply()

            ListenableWorker.Result.success()

        } catch (e: Exception) {
            ListenableWorker.Result.retry()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Payment Requests",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "New MARKETPULSE AI payment requests"
            }

            val manager = appContext.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager

            manager.createNotificationChannel(channel)
        }
    }

    private fun showNotification(count: Int) {
        val intent = Intent(
            appContext,
            MainActivity::class.java
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val pendingIntent = PendingIntent.getActivity(
            appContext,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(
            appContext,
            CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("MARKETPULSE AI - New Payment")
            .setContentText(
                "$count new payment request(s) waiting for approval."
            )
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(
                        "$count new customer payment request(s) are waiting. Open the Admin Dashboard to review."
                    )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        NotificationManagerCompat.from(appContext)
            .notify(2001, notification)
    }
}
