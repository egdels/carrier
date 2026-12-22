package de.schliweb.carrier;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.service.notification.StatusBarNotification;
import de.schliweb.carrier.core.Clean;
import de.schliweb.carrier.core.Entry;
import java.util.List;

/**
 * Tells of new letters while nobody looks at the app. Only how many and for which account, unless the user
 * wants more; and on a locked screen never more than that.
 */
final class Notify {
    private static final String CHANNEL = "new";
    private static final int MOST_LINES = 5;
    private static final int LONGEST = 80;
    private static final int LONGEST_NAME = 30;

    private Notify() {}

    static boolean isAllowed(Context context) {
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private static int number(String account) {
        return account.hashCode();
    }

    /**
     * @param account its id
     * @param name as the user has named it
     * @param isMore with who wrote and about what
     */
    static void arrived(Context context, String account, String name, List<Entry> fresh, boolean isMore) {
        if (fresh.isEmpty() || !isAllowed(context)) {
            return;
        }
        NotificationManager all = context.getSystemService(NotificationManager.class);
        all.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.notice_channel),
                NotificationManager.IMPORTANCE_DEFAULT));
        // What is told already counts on: the process may have ended in between, the notice has not.
        int count = fresh.size();
        for (StatusBarNotification one : all.getActiveNotifications()) {
            if (one.getId() == number(account)) {
                count += Math.max(0, one.getNotification().number);
            }
        }
        String words = context.getResources().getQuantityString(R.plurals.notice_new, count, count);
        PendingIntent open = PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder told = new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notice)
                .setContentTitle(name).setContentText(words).setNumber(count).setContentIntent(open).setAutoCancel(true)
                .setCategory(Notification.CATEGORY_EMAIL).setOnlyAlertOnce(false).setVisibility(Notification.VISIBILITY_PRIVATE);
        told.setPublicVersion(new Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notice)
                .setContentTitle(context.getString(R.string.app_name)).setContentText(words).build());
        if (isMore) {
            // Written by strangers: as plain words in one line each, and not too many of them.
            Notification.InboxStyle lines = new Notification.InboxStyle().setSummaryText(words);
            for (Entry one : fresh.subList(0, Math.min(fresh.size(), MOST_LINES))) {
                lines.addLine(who(one.from()) + ": " + shortened(one.subject(), LONGEST));
            }
            told.setStyle(lines);
        }
        all.notify(number(account), told.build());
    }

    private static String shortened(String words, int most) {
        String line = Clean.line(words).strip();
        return line.length() > most ? line.substring(0, most) + "…" : line;
    }

    /** The name may be anything, also somebody else's address: it is cut, the real address never. */
    private static String who(String from) {
        java.util.List<de.schliweb.carrier.core.Address> all = de.schliweb.carrier.core.Draft.addresses(from);
        if (all.isEmpty() || all.get(0).address().isEmpty()) {
            return shortened(from, LONGEST_NAME);
        }
        String name = shortened(all.get(0).name(), LONGEST_NAME);
        return (name.isEmpty() ? "" : name + " ") + "<" + shortened(all.get(0).address(), 200) + ">";
    }

    /** The user looks at the letters now. */
    static void clear(Context context) {
        context.getSystemService(NotificationManager.class).cancelAll();
    }
}
