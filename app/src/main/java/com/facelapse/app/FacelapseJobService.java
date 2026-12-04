package com.facelapse.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

import androidx.core.content.ContextCompat;

/**
 * Keeps long-running exports, backups, restores, and bulk imports alive when the user switches
 * apps or locks the screen, exposing live status and a Cancel action via startForeground().
 */
public final class FacelapseJobService extends Service {
    private static final String CHANNEL_ID = "facelapse_jobs";
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "com.facelapse.app.JOB_START";
    private static final String ACTION_STOP = "com.facelapse.app.JOB_STOP";
    private static final String ACTION_CANCEL = "com.facelapse.app.JOB_CANCEL";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_STATUS = "status";
    private static final String EXTRA_CANCELLABLE = "cancellable";

    private static volatile FacelapseJobService activeInstance;

    static void start(Context context, String title, String status, boolean cancellable) {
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

    static void update(Context context, String title, String status, boolean cancellable) {
        FacelapseJobService live = activeInstance;
        if (live == null) return;
        live.postForeground(title, status, cancellable);
    }

    static void stop(Context context) {
        try {
            context.stopService(new Intent(context, FacelapseJobService.class));
        } catch (RuntimeException ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        activeInstance = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            ProjectSession.ActiveJob<?> active = ProjectSession.get(this).activeJob();
            if (active != null && active.cancellable) {
                active.requestCancel();
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent != null && intent.getStringExtra(EXTRA_TITLE) != null
                ? intent.getStringExtra(EXTRA_TITLE) : getString(R.string.app_name);
        String status = intent != null && intent.getStringExtra(EXTRA_STATUS) != null
                ? intent.getStringExtra(EXTRA_STATUS) : "Working…";
        boolean cancellable = intent != null && intent.getBooleanExtra(EXTRA_CANCELLABLE, false);
        if (!postForeground(title, status, cancellable)) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private boolean postForeground(String title, String status, boolean cancellable) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) ensureChannel(manager);
        Notification notification = buildNotification(this, title, status, cancellable);
        try {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            return true;
        } catch (RuntimeException restricted) {
            return false;
        }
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
