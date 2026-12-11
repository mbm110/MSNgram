package tw.nekomimi.nekogram.helpers;

import android.app.Application;

import org.telegram.messenger.FileLog;

public class AnalyticsHelper {
    // MSNgram: crash reporting is local only. The upstream build ships a Sentry DSN
    // that uploads crashes to the Nagram project; that is removed here so nothing
    // leaves the device. Call sites stay unchanged.
    public static void start(Application application) {
    }

    public static void captureException(Throwable e) {
        FileLog.e(e);
    }
}
