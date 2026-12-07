package app.auloud.player.render

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import app.auloud.player.R

/**
 * Notification half of [RenderService] (RN8): builds and posts the
 * foreground progress notification with its Pause/Resume/Cancel actions,
 * plus the one-shot done/error notifications. The service state it reads
 * comes through [snapshot]; [warn] carries the log line.
 */
internal class RenderNotifications(
    private val context: Context,
    private val snapshot: () -> Snapshot,
    private val warn: (String) -> Unit
) {
    /** What the progress notification shows and which actions it offers. */
    data class Snapshot(
        val paused: Boolean,
        val bookId: String?,
        val planTotal: Int,
        val planDone: Int
    )

    /**
     * Resume is a foreground start on API 26+ (a killed service must enter
     * foreground, which userResume does). Pause and cancel stay plain starts:
     * their handlers never enter foreground, so a foreground start there would
     * time out.
     */
    private fun pendingAction(action: String, bookId: String?, requestCode: Int): PendingIntent {
        val intent = Intent(context, RenderService::class.java).setAction(action)
        if (bookId != null) intent.putExtra(RenderService.EXTRA_BOOK_ID, bookId)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (action == RenderService.ACTION_RESUME && Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(context, requestCode, intent, flags)
        } else {
            PendingIntent.getService(context, requestCode, intent, flags)
        }
    }

    fun build(title: String, text: String): Notification {
        val s = snapshot()
        val builder = newBuilder()
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_record_voice)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (s.planTotal > 0) builder.setProgress(s.planTotal, s.planDone, false)
        if (s.paused) {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    "Resume",
                    pendingAction(RenderService.ACTION_RESUME, s.bookId, REQUEST_RESUME)
                ).build()
            )
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    "Pause",
                    pendingAction(RenderService.ACTION_PAUSE, s.bookId, REQUEST_PAUSE)
                ).build()
            )
        }
        builder.addAction(
            Notification.Action.Builder(
                null,
                "Cancel",
                pendingAction(RenderService.ACTION_CANCEL, s.bookId, REQUEST_CANCEL)
            ).build()
        )
        return builder.build()
    }

    /** Channel-bound on API 26+; the plain builder is the API 24 path (no channels). */
    @Suppress("DEPRECATION")
    private fun newBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, RenderForeground.CHANNEL_ID)
        else Notification.Builder(context)

    /**
     * Posts or updates the service notification.
     *
     * The `NotificationPermission` lint check wants POST_NOTIFICATIONS,
     * which the plan forbids (an API 33+ runtime permission that does not
     * exist on the API 24 target). This posts only the foreground
     * service's own notification plus its progress updates, so the
     * suppression lives at this single choke point, not at the callers.
     */
    @android.annotation.SuppressLint("NotificationPermission")
    private fun post(notification: Notification) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    fun refresh(text: String) {
        try {
            post(build("Making audio", text))
        } catch (e: Exception) {
            warn("notification refresh failed: ${e.message}")
        }
    }

    fun error(title: String, text: String) {
        try {
            post(build(title, text))
        } catch (e: Exception) {
            warn("error notification failed: ${e.message}")
        }
    }

    fun done(title: String, text: String) {
        try {
            val done = newBuilder()
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_record_voice)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .build()
            post(done)
        } catch (e: Exception) {
            warn("done notification failed: ${e.message}")
        }
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        private const val REQUEST_PAUSE = 2001
        private const val REQUEST_RESUME = 2002
        private const val REQUEST_CANCEL = 2003

        fun progressText(
            chapterLabel: String,
            planDone: Int,
            planTotal: Int,
            chapterSentenceDone: Int,
            chapterSentences: Int
        ): String {
            val sentence = if (chapterSentences > 0) {
                ", sentence $chapterSentenceDone/$chapterSentences"
            } else {
                ""
            }
            return "$chapterLabel ($planDone/$planTotal chapters$sentence)"
        }
    }
}
