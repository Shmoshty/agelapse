package com.facelapse.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.content.ContextCompat;

/**
 * Keeps long-running exports, backups, restores, and bulk imports alive when the user switches
 * apps or locks the screen, exposing live progress and a Cancel action in the notification shade.
 * Complies with Android 12-15 startForeground() timing, main-thread update, and dataSync timeout rules.
 */
public final class FacelapseJobService extends Service {
    private static final String CHANNEL_ID = "facelapse_jobs";
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "com.facelapse.app.JOB_START";
    private static final String ACTION_CANCEL = "com.facelapse.app.JOB_CANCEL";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_STATUS = "status";
    private static final String EXTRA_CANCELLABLE = "cancellable";

    private static volatile FacelapseJobService activeInstance;
    private static volatile boolean pendingStop;

    static void start(Context context, String title, String status, boolean cancellable) {
        pendingStop = false;
        Intent intent = new Intent(context, FacelapseJobService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_STATUS, status)
                .putExtra(EXTRA_CANCELLABLE, cancellable);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (RuntimeException ignored) {
            // Fall back cleanly if the OS restricts foreground start while backgrounded.
        }
    }

    /** Must be called on the main thread; updates the ongoing notification without re-entering startForeground(). */
    static void updateOnMainThread(Context context, String title, String status, boolean cancellable) {
        if (activeInstance == null || pendingStop) return;
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        try {
            ensureChannel(manager);
            manager.notify(NOTIFICATION_ID, buildNotification(context, title, status, cancellable));
        } catch (RuntimeException ignored) {}
    }

    static void stop(Context context) {
        pendingStop = true;
        FacelapseJobService live = activeInstance;
        if (live != null) {
            live.stopForeground(STOP_FOREGROUND_REMOVE);
            live.stopSelf();
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        activeInstance = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            // Route cancel through ProjectSession so the Activity updates to "Cancelling…" and stops
            // the service cleanly once the background worker finishes unwinding.
            ProjectSession.get(this).requestCancelFromService();
            return START_NOT_STICKY;
        }
        String title = intent != null && intent.getStringExtra(EXTRA_TITLE) != null
                ? intent.getStringExtra(EXTRA_TITLE) : getString(R.string.app_name);
        String status = intent != null && intent.getStringExtra(EXTRA_STATUS) != null
                ? intent.getStringExtra(EXTRA_STATUS) : "Working…";
        boolean cancellable = intent != null && intent.getBooleanExtra(EXTRA_CANCELLABLE, false);

        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) ensureChannel(manager);
        Notification notification = buildNotification(this, title, status, cancellable);
        try {
            // Always satisfy startForeground() before stopping if the job already finished quickly.
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (RuntimeException restricted) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (pendingStop || ProjectSession.get(this).activeJob() == null) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int startId, int fgsType) {
        // Android 15 (targetSdk 35) dataSync foreground-service timeout handler.
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    private static void ensureChannel(NotificationManager manager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Background tasks", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Progress for video exports, backups, restores, and photo imports.");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private static Notification buildNotification(Context context, String title, String status, boolean cancellable) {
        Intent launch = new Intent(context, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(
                context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_facelapse_badge)
                .setContentTitle(title != null ? title : context.getString(R.string.app_name))
                .setContentText(status != null ? status : "Working…")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .setProgress(0, 0, true);

        if (cancellable) {
            Intent cancelIntent = new Intent(context, FacelapseJobService.class).setAction(ACTION_CANCEL);
            PendingIntent cancelPending = PendingIntent.getService(
                    context, 1, cancelIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(null, "Cancel", cancelPending).build());
        }
        return builder.build();
    }
}
