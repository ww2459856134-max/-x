package top.bogey.touch_tool.ui.setting;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/** Background update check; never shows a dialog, only posts a notification when a new version exists. */
public class UpdateCheckWorker extends Worker {
    public UpdateCheckWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        try {
            AppUpdater.backgroundCheck(getApplicationContext());
        } catch (Throwable ignored) {
        }
        return Result.success();
    }
}
