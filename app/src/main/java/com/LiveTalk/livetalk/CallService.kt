package com.LiveTalk.livetalk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration

class CallService : Service() {

    companion object {
        @Volatile
        var isAppForeground: Boolean = false

        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_CALL_ACTION = "extra_call_action"
        const val ACTION_OPEN = "OPEN"
        const val ACTION_ACCEPT = "ACCEPT"
        const val ACTION_DECLINE = "DECLINE"

        private const val CHANNEL_SERVICE = "livetalk_service"
        private const val CHANNEL_INCOMING = "livetalk_incoming_call"
        private const val SERVICE_NOTIF_ID = 1001
        private const val INCOMING_NOTIF_ID = 1002

        fun start(context: Context) {
            val intent = Intent(context, CallService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CallService::class.java))
            } catch (_: Exception) {
            }
        }

        fun dismissIncomingNotification(context: Context) {
            val nm = context.getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(INCOMING_NOTIF_ID)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var registration: ListenerRegistration? = null
    private var listeningUid: String? = null
    private var activeIncomingId: String? = null
    private val timeoutRunnable = Runnable { clearIncoming() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()

        if (intent?.action == ACTION_DECLINE) {
            val callId = intent.getStringExtra(EXTRA_CALL_ID)
            if (!callId.isNullOrBlank()) {
                FirebaseFirestore.getInstance()
                    .collection("calls")
                    .document(callId)
                    .update("status", "declined")
            }
            clearIncoming()
            return START_STICKY
        }

        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (uid.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (listeningUid != uid || registration == null) {
            startListening(uid)
        }

        return START_STICKY
    }

    private fun createChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            "Call availability",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Keeps LiveTalk ready to receive incoming calls"
            setShowBadge(false)
        }
        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            "Incoming calls",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts for incoming LiveTalk voice calls"
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(serviceChannel)
        nm.createNotificationChannel(incomingChannel)
    }

    private fun ensureForeground() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("LiveTalk")
            .setContentText("Ready for incoming calls")
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                SERVICE_NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else {
            startForeground(SERVICE_NOTIF_ID, notif)
        }
    }

    private fun startListening(uid: String) {
        registration?.remove()
        listeningUid = uid
        registration = FirebaseFirestore.getInstance()
            .collection("calls")
            .whereEqualTo("calleeUid", uid)
            .whereEqualTo("status", "ringing")
            .addSnapshotListener { snap, _ ->
                if (snap == null) return@addSnapshotListener
                val latest = snap.documents
                    .mapNotNull { d -> d.toObject(CallDoc::class.java)?.copy(callId = d.id) }
                    .maxByOrNull { it.createdAt }

                if (latest == null) {
                    clearIncoming()
                } else {
                    handler.removeCallbacks(timeoutRunnable)
                    handler.postDelayed(timeoutRunnable, 15_000)

                    if (!isAppForeground && activeIncomingId != latest.callId) {
                        activeIncomingId = latest.callId
                        showIncomingNotification(latest)
                        RingHelper(this).startIncoming()
                    }
                }
            }
    }

    private fun showIncomingNotification(call: CallDoc) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CALL_ID, call.callId)
            putExtra(EXTRA_CALL_ACTION, ACTION_OPEN)
        }
        val openPi = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CALL_ID, call.callId)
            putExtra(EXTRA_CALL_ACTION, ACTION_ACCEPT)
        }
        val acceptPi = PendingIntent.getActivity(
            this,
            102,
            acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val declineIntent = Intent(this, CallService::class.java).apply {
            action = ACTION_DECLINE
            putExtra(EXTRA_CALL_ID, call.callId)
        }
        val declinePi = PendingIntent.getService(
            this,
            103,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val callerName = call.callerEmail.substringBefore("@").ifBlank { call.callerEmail }
        val notif = NotificationCompat.Builder(this, CHANNEL_INCOMING)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(callerName)
            .setContentText("Incoming LiveTalk call (${call.callerLangName})")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(openPi)
            .setFullScreenIntent(openPi, true)
            .addAction(0, "Decline", declinePi)
            .addAction(0, "Accept", acceptPi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(INCOMING_NOTIF_ID, notif)
    }

    private fun clearIncoming() {
        handler.removeCallbacks(timeoutRunnable)
        if (activeIncomingId != null) {
            activeIncomingId = null
            RingHelper.stopAll()
        }
        dismissIncomingNotification(this)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        registration?.remove()
        registration = null
        clearIncoming()
        super.onDestroy()
    }
}
