package de.schliweb.carrier;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import de.schliweb.carrier.core.Collector;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * Looks for new letters now and then while the app is not open, when the user wants that. The system says
 * when: about every quarter of an hour, less often when it saves energy, and not at all without a network.
 * It only fetches; nothing is sent or changed on the server from here, and nothing is tried again.
 */
public final class Watch extends JobService {
    private static final int JOB = 1;
    private static final long EVERY = 15 * 60_000;
    /** So long a look may take; what is not fetched by then is fetched next time. */
    static volatile long longest = 120_000;
    private static final long AT_LEAST = 3000;

    private volatile boolean isStopped;

    /** Asks the system for it, or tells it to leave it. */
    static void plan(Context context, boolean isWanted) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (!isWanted) {
            jobs.cancel(JOB);
            return;
        }
        if (jobs.getPendingJob(JOB) != null) {
            return; // asked for again, it would begin to count anew
        }
        jobs.schedule(new JobInfo.Builder(JOB, new ComponentName(context, Watch.class)).setPeriodic(EVERY)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build());
    }

    static boolean isPlanned(Context context) {
        return context.getSystemService(JobScheduler.class).getPendingJob(JOB) != null;
    }

    @Override
    public boolean onStartJob(JobParameters asked) {
        new Thread(() -> {
            try {
                look(getApplicationContext(), () -> isStopped);
            } finally {
                jobFinished(asked, false);
            }
        }, "watch").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters asked) {
        isStopped = true;
        return false; // the next turn comes by itself
    }

    /**
     * Opens the accounts if they are not, lets them fetch what is new and waits until they have. The notices
     * come from where they always come from, see {@link Carrier}. If no screen is there, everything is closed
     * again: a connection left open would die without a word while the system lets the app sleep.
     */
    static void look(Context context, BooleanSupplier isStopped) {
        try {
            if (!Carrier.isWatching(context)) {
                plan(context, false);
                return;
            }
            Desk desk = Carrier.desk(context);
            desk.refresh();
            long begun = System.currentTimeMillis();
            while (!isStopped.getAsBoolean() && System.currentTimeMillis() - begun < longest) {
                Thread.sleep(200);
                boolean isBusy = System.currentTimeMillis() - begun < AT_LEAST;
                for (Collector one : desk.collectors()) {
                    Collector.Doing doing = one.state().doing();
                    isBusy |= doing == Collector.Doing.CONNECTING || doing == Collector.Doing.FETCHING || doing == Collector.Doing.READING_ANEW;
                }
                if (!isBusy) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            android.util.Log.w("Carrier", "could not look for letters", e); // the key may be gone: the app says so when opened
        } finally {
            Carrier.closeIfUnseen();
        }
    }
}
