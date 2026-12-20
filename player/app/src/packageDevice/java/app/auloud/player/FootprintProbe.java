package app.auloud.player;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.storage.StorageManager;
import org.json.JSONObject;

// A minified target may have removed the Kotlin runtime expected by AndroidJUnitRunner.
public final class FootprintProbe extends Instrumentation {
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (Build.VERSION.SDK_INT < 26 ||
                    !"app.auloud.player.packbench".equals(getTargetContext().getPackageName())) {
                throw new IllegalStateException("Requires the isolated release on API 26+");
            }
            StorageStats stats = getTargetContext().getSystemService(StorageStatsManager.class)
                    .queryStatsForUid(StorageManager.UUID_DEFAULT, Process.myUid());
            if (stats.getAppBytes() <= 0) throw new IllegalStateException("No installed size");
            JSONObject row = new JSONObject()
                    .put("app_bytes", stats.getAppBytes())
                    .put("data_bytes", stats.getDataBytes())
                    .put("cache_bytes", stats.getCacheBytes())
                    .put("arm64", Process.is64Bit());
            result.putString(REPORT_KEY_STREAMRESULT, "P9_STORAGE " + row + "\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception e) {
            result.putString(REPORT_KEY_STREAMRESULT, e.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
