package org.openbot.app.robot;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.preference.PreferenceManager;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import org.jetbrains.annotations.NotNull;
import org.openbot.app.robot.vehicle.Vehicle;
import timber.log.Timber;

public class OpenBotApplication extends Application {

  static Context context;
  public static Vehicle vehicle;

  public static Context getContext() {
    return context;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    context = getApplicationContext();
    File runLog = new File(getFilesDir(), "openbot_run.log");
    try {
      new FileWriter(runLog, false).close();
    } catch (IOException ignored) {
    }
    if (BuildConfig.DEBUG) {
      Timber.plant(new RunLogTree(runLog));
    }
    Timber.i("==== OpenBot run log started ====");

    SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this);
    int baudRate = Integer.parseInt(sharedPreferences.getString("baud_rate", "115200"));
    vehicle = new Vehicle(this, baudRate);
    vehicle.initBle();
    vehicle.connectUsb();
  }

  private static final class RunLogTree extends Timber.DebugTree {
    private static final Object LOCK = new Object();
    private final File logFile;
    private final SimpleDateFormat timeFormat =
        new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    RunLogTree(File logFile) {
      this.logFile = logFile;
    }

    @NonNull
    @Override
    protected String createStackElementTag(@NotNull StackTraceElement element) {
      return super.createStackElementTag(element) + ":" + element.getLineNumber();
    }

    @Override
    protected void log(int priority, String tag, @NonNull String message, Throwable throwable) {
      super.log(priority, tag, message, throwable);
      synchronized (LOCK) {
        try (FileWriter writer = new FileWriter(logFile, true)) {
          writer.write(timeFormat.format(new Date()));
          writer.write(" ");
          writer.write(tag == null ? "OpenBot" : tag);
          writer.write(": ");
          writer.write(message);
          writer.write("\n");
        } catch (IOException ignored) {
        }
      }
    }
  }

  @Override
  public void onTerminate() {
    super.onTerminate();
  }
}
