package org.openbot.app.robot.objectNav;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageProxy;
import androidx.navigation.Navigation;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import java.io.IOException;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jetbrains.annotations.NotNull;
import org.openbot.app.robot.R;
import org.openbot.app.robot.common.CameraFragment;
import org.openbot.app.robot.databinding.FragmentObjectNavBinding;
import org.openbot.app.robot.env.BorderedText;
import org.openbot.app.robot.env.BotToControllerEventBus;
import org.openbot.app.robot.env.ImageUtils;
import org.openbot.app.robot.tflite.Detector;
import org.openbot.app.robot.tflite.Model;
import org.openbot.app.robot.tflite.Network;
import org.openbot.app.robot.tracking.MultiBoxTracker;
import org.openbot.app.robot.utils.CameraUtils;
import org.openbot.app.robot.utils.ConnectionUtils;
import org.openbot.app.robot.utils.Constants;
import org.openbot.app.robot.utils.Enums;
import org.openbot.app.robot.utils.MovingAverage;
import org.openbot.app.robot.utils.PermissionUtils;
import org.openbot.app.robot.vehicle.Control;
import timber.log.Timber;

public class ObjectNavFragment extends CameraFragment {
  private enum VisualDriveMode {
    STOP,
    STRAIGHT,
    TURN,
    GOAL
  }

  private enum GyroTurnFinishReason {
    TARGET_REACHED,
    COAST_STOP,
    OVERSHOOT,
    WRONG_DIRECTION,
    TIMEOUT,
    MODE_CHANGED,
    VISUAL_STOP
  }

  private FragmentObjectNavBinding binding;
  private Handler handler;
  private HandlerThread handlerThread;

  private static final long MIN_CONTROL_TIMEOUT_MS = 350;
  private static final long HEADING_CONTROL_INTERVAL_MS = 20;
  private static final long CONTROL_INFO_UPDATE_INTERVAL_MS = 100;
  private static final float GYRO_HEADING_DEADBAND_DEG = 0.7f;
  private static final float GYRO_HEADING_KP = 0.023f;
  private static final float GYRO_HEADING_KD = 0.0013f;
  private static final float GYRO_HEADING_KI = 0.005f;
  private static final float GYRO_HEADING_DERIVATIVE_FILTER = 0.25f;
  private static final float GYRO_HEADING_INTEGRAL_LIMIT = 10.0f;
  private static final float GYRO_HEADING_MAX_DIFF = 0.55f;
  private static final float GYRO_HEADING_STARTUP_MAX_DIFF = 0.22f;
  private static final long GYRO_HEADING_STARTUP_MS = 250;
  private static final float STRAIGHT_STOP_HOLD_DEADBAND_DEG = 1.5f;
  private static final long STRAIGHT_STOP_HOLD_SETTLE_MS = 250;
  private static final long STRAIGHT_STOP_HOLD_TIMEOUT_MS = 1200;
  private static final float STRAIGHT_STOP_HOLD_CONTROL = 0.55f;
  private static final long STRAIGHT_HEADING_INTERRUPT_GRACE_MS = 700;
  private static final float GYRO_TURN_MAX_BEARING_DEG = 15.0f;
  private static final float GYRO_TURN_MIN_BEARING_DEG = 2.0f;
  private static final float GYRO_TURN_DEADBAND_DEG = 1.2f;
  private static final float GYRO_TURN_WRONG_DIRECTION_MIN_DEG = 3.0f;
  private static final long GYRO_TURN_WRONG_DIRECTION_MIN_MS = 300;
  private static final float GYRO_TURN_CONTROL_SMOOTHING = 0.35f;
  private static final float GYRO_TURN_COAST_STOP_ZONE_DEG = 15.0f;
  private static final float GYRO_TURN_COAST_STOP_MIN_RATE_DPS = 5.0f;
  private static final float GYRO_TURN_MAX_OVERSHOOT_DEG = 5.0f;
  private static final long GYRO_TURN_BRAKE_LEAD_MS = 180;
  private static final float GYRO_TURN_MAX_BRAKE_LEAD_DEG = 6.0f;
  private static final float GYRO_TURN_YAW_RATE_FILTER = 0.25f;
  private static final float GYRO_STRAIGHT_YAW_SIGN = -1.0f;
  private static final float GYRO_TURN_TARGET_YAW_SIGN = 1.0f;
  private static final float GYRO_TURN_CENTER_SETTLED_ERROR = 0.10f;
  private static final float GYRO_TURN_RESTART_ERROR = 0.20f;
  private static final long GYRO_TURN_TIMEOUT_MS = 3000;
  private static final long GYRO_TURN_COOLDOWN_MS = 250;
  private static final long TARGET_VISIBILITY_GRACE_MS = 500;
  private final FinalHeadingController finalHeadingController =
      new FinalHeadingController(GYRO_TURN_TARGET_YAW_SIGN, GYRO_TURN_MAX_BEARING_DEG);

  private final AtomicBoolean computingNetwork = new AtomicBoolean(false);
  private final AtomicInteger inferenceGeneration = new AtomicInteger(0);
  private final Handler controlTimeoutHandler = new Handler(Looper.getMainLooper());
  private volatile boolean networkModeEnabled = false;
  private Runnable controlTimeoutRunnable;
  private volatile Handler headingControlHandler;
  private HandlerThread headingControlThread;
  private final Runnable headingControlRunnable =
      new Runnable() {
        @Override
        public void run() {
          Handler handler = headingControlHandler;
          if (handler == null) {
            return;
          }
          runHeadingControlTick();
          if (headingControlHandler == handler) {
            handler.postDelayed(this, HEADING_CONTROL_INTERVAL_MS);
          }
        }
      };
  public static float MINIMUM_CONFIDENCE_TF_OD_API = 0.5f;

  private SensorManager sensorManager;
  private Sensor headingSensor;
  private volatile boolean gyroHeadingValid;
  private volatile float currentYawDeg;
  private boolean straightHeadingActive;
  private float straightReferenceYawDeg;
  private float straightHeadingIntegral;
  private float lastStraightHeadingError;
  private float filteredStraightHeadingErrorRate;
  private long straightHeadingStartedAt;
  private long straightStopDetectedAt;
  private boolean straightStopHoldStarted;
  private long lastStraightCorrectionAt;
  private long lastStraightHeadingLogAt;
  private long lastStraightHeadingActiveAt;
  private volatile boolean gyroTurnActive;
  private float gyroTurnStartYawDeg;
  private float gyroTurnTargetDeltaDeg;
  private float smoothedGyroTurnControl;
  private float lastGyroTurnYawDeg;
  private long lastGyroTurnYawAt;
  private float filteredGyroTurnYawRateDps;
  private long gyroTurnStartedAt;
  private long gyroTurnCooldownUntil;
  private boolean gyroTurnRestartBlocked;
  private long gyroTurnCompletionVisionTimestamp;
  private volatile long lastTargetVisibleAt;
  private volatile long lastVisualUpdateAt;
  private volatile float visualCenterError;
  private volatile boolean visualGoalReached;
  private volatile VisualDriveMode visualDriveMode = VisualDriveMode.STOP;
  private volatile Control visualControl = new Control(0.0f, 0.0f);
  private Control lastAppliedControl;
  private long lastControlSentAt;
  private long lastControlInfoUpdateAt;
  private final float[] rotationMatrix = new float[9];

  private final SensorEventListener headingListener =
      new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
          SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values);
          float cameraHeadingDeg =
              HeadingMath.cameraHeadingDeg(
                  rotationMatrix, lensFacing == CameraSelector.LENS_FACING_FRONT);
          if (Float.isFinite(cameraHeadingDeg)) {
            currentYawDeg = cameraHeadingDeg;
            gyroHeadingValid = true;
          }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
      };

  private static final float TEXT_SIZE_DIP = 10;

  private Detector detector;

  private volatile boolean mirrorControl;
  private Matrix frameToCropTransform;
  private Bitmap croppedBitmap;
  private int sensorOrientation;
  private Bitmap cropCopyBitmap;
  private Matrix cropToFrameTransform;

  private MultiBoxTracker tracker;

  private Model model;
  private Network.Device device = Network.Device.CPU;
  private int numThreads = -1;
  private String classType = "person";

  private volatile long lastProcessingTimeMs = -1;
  private long frameNum = 0;

  private final boolean isBenchmarkMode = false;
  private long processedFrames = 0;
  private final int movingAvgSize = 100;
  private MovingAverage movingAvgProcessingTimeMs = new MovingAverage(movingAvgSize);

  @Override
  public void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
  }

  @Override
  public View onCreateView(
      @NotNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
    // Inflate the layout for this fragment
    binding = FragmentObjectNavBinding.inflate(inflater, container, false);

    return inflateFragment(binding, inflater, container);
  }

  @Override
  public void onDestroyView() {
    stopHeadingControlLoop();
    cancelControlTimeout();
    super.onDestroyView();
    BotToControllerEventBus.emitEvent(ConnectionUtils.createStatus("FRAGMENT_TYPE", "CLOSE"));
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    BotToControllerEventBus.emitEvent(
        ConnectionUtils.createStatus(
            "FRAGMENT_TYPE", Enums.FragmentType.OBJECTDETECTION.getFragment()));
    binding.confidenceValue.setText((int) (MINIMUM_CONFIDENCE_TF_OD_API * 100) + "%");
    binding.plusConfidence.setOnClickListener(
        v -> {
          String trimConfValue = binding.confidenceValue.getText().toString().trim();
          int confValue = Integer.parseInt(trimConfValue.substring(0, trimConfValue.length() - 1));
          if (confValue >= 95) return;
          confValue += 5;
          binding.confidenceValue.setText(confValue + "%");
          MINIMUM_CONFIDENCE_TF_OD_API = confValue / 100f;
        });
    binding.minusConfidence.setOnClickListener(
        v -> {
          String trimConfValue = binding.confidenceValue.getText().toString().trim();
          int confValue = Integer.parseInt(trimConfValue.substring(0, trimConfValue.length() - 1));
          if (confValue <= 5) return;
          confValue -= 5;
          binding.confidenceValue.setText(confValue + "%");
          MINIMUM_CONFIDENCE_TF_OD_API = confValue / 100f;
        });

    binding.controllerContainer.speedInfo.setText(getString(R.string.speedInfo, "---,---"));

    if (vehicle.getConnectionType().equals("USB")) {
      binding.usbToggle.setVisibility(View.VISIBLE);
      binding.bleToggle.setVisibility(View.GONE);
    } else if (vehicle.getConnectionType().equals("Bluetooth")) {
      binding.bleToggle.setVisibility(View.VISIBLE);
      binding.usbToggle.setVisibility(View.GONE);
    }

    classType = preferencesManager.getObjectType();
    binding.classType.setOnItemSelectedListener(
        new AdapterView.OnItemSelectedListener() {
          @Override
          public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            classType = parent.getItemAtPosition(position).toString();
            preferencesManager.setObjectType(classType);
          }

          @Override
          public void onNothingSelected(AdapterView<?> parent) {}
        });
    initDeviceSpinner(binding.deviceSpinner, preferencesManager.getDevice());
    setNumThreads(preferencesManager.getNumThreads());
    binding.threads.setText(String.valueOf(getNumThreads()));

    binding.cameraToggle.setOnClickListener(v -> toggleCamera());

    binding.mirrorControl.setOnClickListener(v -> mirrorControl());

    List<String> models =
        getModelNames(f -> f.type.equals(Model.TYPE.DETECTOR) && f.pathType != Model.PATH_TYPE.URL);
    initModelSpinner(binding.modelSpinner, models, preferencesManager.getObjectNavModel());

    setAnalyserResolution(Enums.Preview.HD.getValue());
    binding.deviceSpinner.setOnItemSelectedListener(
        new AdapterView.OnItemSelectedListener() {
          @Override
          public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            String selected = parent.getItemAtPosition(position).toString();
            setDevice(Network.Device.valueOf(selected.toUpperCase()));
          }

          @Override
          public void onNothingSelected(AdapterView<?> parent) {}
        });

    binding.plus.setOnClickListener(
        v -> {
          String threads = binding.threads.getText().toString().trim();
          int numThreads = Integer.parseInt(threads);
          if (numThreads >= 9) return;
          setNumThreads(++numThreads);
          binding.threads.setText(String.valueOf(numThreads));
        });
    binding.minus.setOnClickListener(
        v -> {
          String threads = binding.threads.getText().toString().trim();
          int numThreads = Integer.parseInt(threads);
          if (numThreads == 1) return;
          setNumThreads(--numThreads);
          binding.threads.setText(String.valueOf(numThreads));
        });
    BottomSheetBehavior.from(binding.aiBottomSheet).setState(BottomSheetBehavior.STATE_EXPANDED);

    mViewModel
        .getUsbStatus()
        .observe(getViewLifecycleOwner(), status -> binding.usbToggle.setChecked(status));

    binding.usbToggle.setChecked(vehicle.isUsbConnected());
    binding.bleToggle.setChecked(vehicle.bleConnected());

    binding.usbToggle.setOnClickListener(
        v -> {
          binding.usbToggle.setChecked(vehicle.isUsbConnected());
          Navigation.findNavController(requireView()).navigate(R.id.open_usb_fragment);
        });
    binding.bleToggle.setOnClickListener(
        v -> {
          binding.bleToggle.setChecked(vehicle.bleConnected());
          Navigation.findNavController(requireView()).navigate(R.id.open_bluetooth_fragment);
        });
    binding.bleToggle.setOnClickListener(
        v -> {
          binding.bleToggle.setChecked(vehicle.bleConnected());
          Navigation.findNavController(requireView()).navigate(R.id.open_bluetooth_fragment);
        });

    setSpeedMode(Enums.SpeedMode.getByID(preferencesManager.getSpeedMode()));
    setControlMode(Enums.ControlMode.getByID(preferencesManager.getControlMode()));
    setDriveMode(Enums.DriveMode.getByID(preferencesManager.getDriveMode()));

    binding.controllerContainer.controlMode.setOnClickListener(
        v -> {
          Enums.ControlMode controlMode =
              Enums.ControlMode.getByID(preferencesManager.getControlMode());
          if (controlMode != null) setControlMode(Enums.switchControlMode(controlMode));
        });
    binding.controllerContainer.driveMode.setOnClickListener(
        v -> setDriveMode(Enums.switchDriveMode(vehicle.getDriveMode())));

    binding.controllerContainer.speedMode.setOnClickListener(
        v ->
            setSpeedMode(
                Enums.toggleSpeed(
                    Enums.Direction.CYCLIC.getValue(),
                    Enums.SpeedMode.getByID(preferencesManager.getSpeedMode()))));

    binding.autoSwitch.setOnClickListener(v -> setNetworkEnabled(binding.autoSwitch.isChecked()));
    binding.dynamicSpeed.setChecked(preferencesManager.getDynamicSpeed());
    binding.dynamicSpeed.setOnClickListener(
        v -> {
          preferencesManager.setDynamicSpeed(binding.dynamicSpeed.isChecked());
          if (tracker != null) {
            tracker.setDynamicSpeed(preferencesManager.getDynamicSpeed());
          }
        });
  }

  private void mirrorControl() {
    mirrorControl = !mirrorControl;
  }

  private void updateCropImageInfo() {
    //    Timber.i("%s x %s",getPreviewSize().getWidth(), getPreviewSize().getHeight());
    //    Timber.i("%s x %s",getMaxAnalyseImageSize().getWidth(),
    //     getMaxAnalyseImageSize().getHeight());
    frameToCropTransform = null;

    sensorOrientation = getRotationDegrees();

    final float textSizePx =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, TEXT_SIZE_DIP, getResources().getDisplayMetrics());
    BorderedText borderedText = new BorderedText(textSizePx);
    borderedText.setTypeface(Typeface.MONOSPACE);

    tracker = new MultiBoxTracker(requireContext());
    tracker.setDynamicSpeed(preferencesManager.getDynamicSpeed());

    Timber.i("Camera orientation relative to screen canvas: %d", sensorOrientation);

    recreateNetwork(getModel(), getDevice(), getNumThreads());
    if (detector == null) {
      Timber.e("No network on preview!");
      return;
    }

    binding.trackingOverlay.addCallback(
        canvas -> {
          if (tracker != null) {
            tracker.draw(canvas);
          }
          // tracker.drawDebug(canvas);
        });
    tracker.setFrameConfiguration(
        getMaxAnalyseImageSize().getWidth(),
        getMaxAnalyseImageSize().getHeight(),
        sensorOrientation);
  }

  protected void onInferenceConfigurationChanged() {
    inferenceGeneration.incrementAndGet();
    computingNetwork.set(false);
    if (croppedBitmap == null) {
      // Defer creation until we're getting camera frames.
      return;
    }
    final Network.Device device = getDevice();
    final Model model = getModel();
    final int numThreads = getNumThreads();
    runInBackground(() -> recreateNetwork(model, device, numThreads));
  }

  private void recreateNetwork(Model model, Network.Device device, int numThreads) {
    resetFpsUi();
    if (model == null) return;
    tracker.clearTrackedObjects();
    if (detector != null) {
      Timber.d("Closing detector.");
      detector.close();
      detector = null;
    }

    try {
      Timber.d("Creating detector (model=%s, device=%s, numThreads=%d)", model, device, numThreads);
      detector = Detector.create(requireActivity(), model, device, numThreads);

      assert detector != null;
      croppedBitmap =
          Bitmap.createBitmap(
              detector.getImageSizeX(), detector.getImageSizeY(), Bitmap.Config.ARGB_8888);
      frameToCropTransform =
          ImageUtils.getTransformationMatrix(
              getMaxAnalyseImageSize().getWidth(),
              getMaxAnalyseImageSize().getHeight(),
              croppedBitmap.getWidth(),
              croppedBitmap.getHeight(),
              sensorOrientation,
              detector.getCropRect(),
              detector.getMaintainAspect());

      cropToFrameTransform = new Matrix();
      frameToCropTransform.invert(cropToFrameTransform);

      requireActivity()
          .runOnUiThread(
              () -> {
                ArrayAdapter<String> adapter =
                    new ArrayAdapter<>(getContext(), R.layout.spinner_item, detector.getLabels());
                adapter.setDropDownViewResource(android.R.layout.simple_dropdown_item_1line);
                binding.classType.setAdapter(adapter);
                binding.classType.setSelection(
                    detector.getLabels().indexOf(preferencesManager.getObjectType()));
                binding.inputResolution.setText(
                    String.format(
                        Locale.getDefault(),
                        "%dx%d",
                        detector.getImageSizeX(),
                        detector.getImageSizeY()));
              });

    } catch (IllegalArgumentException | IOException e) {
      String msg = "Failed to create network.";
      Timber.e(e, msg);
      requireActivity()
          .runOnUiThread(
              () ->
                  Toast.makeText(
                          requireContext().getApplicationContext(),
                          e.getMessage(),
                          Toast.LENGTH_LONG)
                      .show());
    }
  }

  @Override
  public synchronized void onResume() {
    croppedBitmap = null;
    tracker = null;
    setNetworkEnabled(false);
    sensorManager = (SensorManager) requireContext().getSystemService(Context.SENSOR_SERVICE);
    if (sensorManager != null) {
      headingSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
      if (headingSensor == null) {
        headingSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
      }
      if (headingSensor != null) {
        sensorManager.registerListener(
            headingListener, headingSensor, SensorManager.SENSOR_DELAY_GAME);
      }
    }
    handlerThread = new HandlerThread("inference");
    handlerThread.start();
    handler = new Handler(handlerThread.getLooper());
    binding.bleToggle.setChecked(vehicle.bleConnected());
    super.onResume();
  }

  @Override
  public synchronized void onPause() {
    if (sensorManager != null) {
      sensorManager.unregisterListener(headingListener);
      sensorManager = null;
      headingSensor = null;
    }
    gyroHeadingValid = false;
    setNetworkEnabled(false);
    handlerThread.quitSafely();
    try {
      handlerThread.join();
      handlerThread = null;
      handler = null;
    } catch (final InterruptedException e) {
      e.printStackTrace();
    }
    super.onPause();
  }

  protected synchronized void runInBackground(final Runnable r) {
    if (handler != null) {
      handler.post(r);
    }
  }

  @Override
  protected void processUSBData(String data) {
    binding.controllerContainer.speedInfo.setText(
        getString(
            R.string.speedInfo,
            String.format(
                Locale.US, "%3.0f,%3.0f", vehicle.getLeftWheelRpm(), vehicle.getRightWheelRpm())));
  }

  @Override
  protected void processControllerKeyData(String commandType) {
    switch (commandType) {
      case Constants.CMD_DRIVE:
        binding.controllerContainer.controlInfo.setText(
            String.format(Locale.US, "%.0f,%.0f", vehicle.getLeftSpeed(), vehicle.getRightSpeed()));
        break;
    }
  }

  @Override
  protected void handleNetworkCommand() {
    setNetworkEnabledWithAudio(!binding.autoSwitch.isChecked());
  }

  @Override
  protected boolean isNetworkModeEnabled() {
    return binding.autoSwitch.isChecked();
  }

  private void setNetworkEnabledWithAudio(boolean b) {
    setNetworkEnabled(b);

    if (b) audioPlayer.play(voice, "network_enabled.mp3");
    else audioPlayer.playDriveMode(voice, vehicle.getDriveMode());
  }

  private void setNetworkEnabled(boolean b) {
    binding.autoSwitch.setChecked(b);
    networkModeEnabled = b;
    inferenceGeneration.incrementAndGet();
    computingNetwork.set(false);
    resetGyroTurnState();
    resetStraightHeading();
    finalHeadingController.reset();
    resetVisualDriveState();
    emitNetworkStatus(b);

    binding.controllerContainer.controlMode.setEnabled(!b);
    binding.controllerContainer.driveMode.setEnabled(!b);
    binding.controllerContainer.speedMode.setEnabled(!b);

    binding.controllerContainer.controlMode.setAlpha(b ? 0.5f : 1f);
    binding.controllerContainer.driveMode.setAlpha(b ? 0.5f : 1f);
    binding.controllerContainer.speedMode.setAlpha(b ? 0.5f : 1f);

    resetFpsUi();
    if (b) {
      startHeadingControlLoop();
    } else {
      stopHeadingControlLoop();
      cancelControlTimeout();
      if (tracker != null) {
        tracker.clearTrackedObjects();
      }
      vehicle.stopBot();
      binding.trackingOverlay.postInvalidate();
    }
  }

  @Override
  protected void processFrame(Bitmap bitmap, ImageProxy image) {
    if (tracker == null) updateCropImageInfo();

    ++frameNum;
    if (binding != null && networkModeEnabled) {
      // Only one inference may be active, and its result must belong to this generation.
      if (!computingNetwork.compareAndSet(false, true)) {
        return;
      }
      final int generation = inferenceGeneration.get();
      Timber.i("Putting image " + frameNum + " for detection in bg thread.");

      runInBackground(
          () -> {
            try {
              if (!networkModeEnabled || generation != inferenceGeneration.get()) {
                return;
              }

              final Canvas canvas = new Canvas(croppedBitmap);
              if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                canvas.drawBitmap(
                    CameraUtils.flipBitmapHorizontal(bitmap), frameToCropTransform, null);
              } else {
                canvas.drawBitmap(bitmap, frameToCropTransform, null);
              }

              if (detector != null) {
                Timber.i("Running detection on image %s", frameNum);
                final long startTime = SystemClock.elapsedRealtime();
                final List<Detector.Recognition> results =
                    detector.recognizeImage(croppedBitmap, classType);
                lastProcessingTimeMs = SystemClock.elapsedRealtime() - startTime;

                if (!results.isEmpty())
                  Timber.i(
                      "Object: "
                          + results.get(0).getLocation().centerX()
                          + ", "
                          + results.get(0).getLocation().centerY()
                          + ", "
                          + results.get(0).getLocation().height()
                          + ", "
                          + results.get(0).getLocation().width());

                cropCopyBitmap = Bitmap.createBitmap(croppedBitmap);
                final Canvas canvas1 = new Canvas(cropCopyBitmap);
                final Paint paint = new Paint();
                paint.setColor(Color.RED);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.0f);

                final List<Detector.Recognition> mappedRecognitions = new LinkedList<>();

                for (final Detector.Recognition result : results) {
                  final RectF location = result.getLocation();
                  if (location != null && result.getConfidence() >= MINIMUM_CONFIDENCE_TF_OD_API) {
                    canvas1.drawRect(location, paint);
                    cropToFrameTransform.mapRect(location);
                    result.setLocation(location);
                    mappedRecognitions.add(result);
                  }
                }

                if (!networkModeEnabled || generation != inferenceGeneration.get()) {
                  return;
                }

                tracker.trackResults(mappedRecognitions, frameNum);
                Control target = tracker.updateTarget();
                Timber.i(
                    "Tracking target: center=%.3f area=%.3f left=%.2f right=%.2f goalStop=%s goalReached=%s",
                    tracker.getLastCenterErrorNormalized(),
                    tracker.getLastBoxAreaRatio(),
                    target.getLeft(),
                    target.getRight(),
                    tracker.isGoalStop(),
                    tracker.isGoalReached());
                if (mirrorControl) {
                  handleDriveCommand(target.mirror());
                } else {
                  handleDriveCommand(target);
                }
                armControlTimeout();
                binding.trackingOverlay.postInvalidate();
              }
            } catch (RuntimeException e) {
              Timber.e(e, "Inference failed");
              vehicle.stopBot();
            } finally {
              computingNetwork.set(false);
            }
          });
      if (lastProcessingTimeMs > 0) {
        if (isBenchmarkMode) {
          double avgProcessingTimeMs = movingAvgProcessingTimeMs.next(lastProcessingTimeMs);
          processedFrames += 1;
          if (processedFrames >= movingAvgSize) updateFpsUi(avgProcessingTimeMs);
        } else updateFpsUi(lastProcessingTimeMs);
      }
    }
  }

  private void armControlTimeout() {
    controlTimeoutHandler.post(
        () -> {
          cancelControlTimeout();
          long timeoutMs = Math.max(MIN_CONTROL_TIMEOUT_MS, (long) (lastProcessingTimeMs * 2.0f));
          controlTimeoutRunnable =
              () -> {
                if (networkModeEnabled) {
                  vehicle.stopBot();
                  if (tracker != null) {
                    tracker.clearTrackedObjects();
                  }
                  binding.trackingOverlay.postInvalidate();
                }
              };
          controlTimeoutHandler.postDelayed(controlTimeoutRunnable, timeoutMs);
        });
  }

  private void cancelControlTimeout() {
    if (controlTimeoutRunnable != null) {
      controlTimeoutHandler.removeCallbacks(controlTimeoutRunnable);
      controlTimeoutRunnable = null;
    }
  }

  private void updateFpsUi(double processingTimeMs) {
    requireActivity()
        .runOnUiThread(
            () ->
                binding.inferenceInfo.setText(
                    String.format(Locale.US, "%.1f fps", 1000.f / processingTimeMs)));
  }

  private void resetFpsUi() {
    processedFrames = 0;
    movingAvgProcessingTimeMs = new MovingAverage(movingAvgSize);
    requireActivity().runOnUiThread(() -> binding.inferenceInfo.setText(R.string.time_fps));
  }

  protected void handleDriveCommand(Control control) {
    long now = SystemClock.elapsedRealtime();
    boolean targetVisible = tracker != null && tracker.isTargetVisible();
    if (!targetVisible) {
      visualDriveMode = VisualDriveMode.STOP;
      visualControl = new Control(0.0f, 0.0f);
      visualGoalReached = false;
      visualCenterError = 0.0f;
      return;
    }

    visualControl = control;
    visualCenterError = tracker == null ? 0.0f : tracker.getLastCenterErrorNormalized();
    visualGoalReached = tracker != null && tracker.isGoalReached();
    lastTargetVisibleAt = now;
    lastVisualUpdateAt = now;

    boolean pivot =
        (control.getLeft() > 0.0f && control.getRight() == 0.0f)
            || (control.getLeft() == 0.0f && control.getRight() > 0.0f);
    if (visualGoalReached) {
      visualDriveMode = VisualDriveMode.GOAL;
    } else if (pivot) {
      visualDriveMode = VisualDriveMode.TURN;
    } else if (control.getLeft() > 0.0f && control.getRight() > 0.0f) {
      visualDriveMode = VisualDriveMode.STRAIGHT;
    } else {
      visualDriveMode = VisualDriveMode.STOP;
    }
  }

  private void startHeadingControlLoop() {
    if (headingControlThread != null) {
      Handler handler = headingControlHandler;
      if (handler != null) {
        handler.removeCallbacks(headingControlRunnable);
        handler.post(headingControlRunnable);
      }
      return;
    }

    headingControlThread = new HandlerThread("heading-control");
    headingControlThread.start();
    headingControlHandler = new Handler(headingControlThread.getLooper());
    lastAppliedControl = null;
    lastControlSentAt = 0;
    lastControlInfoUpdateAt = 0;
    headingControlHandler.post(headingControlRunnable);
  }

  private void stopHeadingControlLoop() {
    Handler handler = headingControlHandler;
    headingControlHandler = null;
    if (handler != null) {
      handler.removeCallbacks(headingControlRunnable);
    }

    HandlerThread thread = headingControlThread;
    headingControlThread = null;
    if (thread != null) {
      thread.quitSafely();
      try {
        thread.join(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    lastAppliedControl = null;
    lastControlSentAt = 0;
  }

  private void resetVisualDriveState() {
    visualDriveMode = VisualDriveMode.STOP;
    visualControl = new Control(0.0f, 0.0f);
    visualCenterError = 0.0f;
    visualGoalReached = false;
    lastVisualUpdateAt = 0;
  }

  private synchronized void runHeadingControlTick() {
    long now = SystemClock.elapsedRealtime();
    if (!networkModeEnabled) {
      applyHeadingControl(new Control(0.0f, 0.0f), now);
      return;
    }

    long staleTimeoutMs = Math.max(MIN_CONTROL_TIMEOUT_MS, (long) (lastProcessingTimeMs * 2.0f));
    boolean visualStale = lastVisualUpdateAt == 0 || now - lastVisualUpdateAt > staleTimeoutMs;
    if (visualDriveMode == VisualDriveMode.STOP || visualStale) {
      Control stopControl =
          visualStale ? new Control(0.0f, 0.0f) : computeStraightStopHeadingHold(now);
      applyHeadingControl(stopControl, now);
      if (gyroTurnActive) {
        finishGyroTurn(now, GyroTurnFinishReason.VISUAL_STOP);
      }
      if (now - lastTargetVisibleAt > TARGET_VISIBILITY_GRACE_MS) {
        finalHeadingController.reset();
        resetGyroTurnState();
        resetStraightHeading();
      }
      return;
    }

    Control output = computeHeadingControl(now);
    applyHeadingControl(output, now);
  }

  private Control computeHeadingControl(long now) {
    Control baseControl = visualControl;
    if (!gyroHeadingValid) {
      return visualGoalReached ? new Control(0.0f, 0.0f) : baseControl;
    }

    if (visualGoalReached) {
      if (gyroTurnActive) {
        finishGyroTurn(now, GyroTurnFinishReason.MODE_CHANGED);
      }
      FinalHeadingController.Update finalUpdate =
          finalHeadingController.update(
              true, visualCenterError, currentYawDeg, now, lastVisualUpdateAt, mirrorControl);
      if (finalUpdate.isStarted()) {
        Timber.i(
            "Final heading %s start: error=%.3f frozen=%.1f deg step=%.1f yaw=%.1f",
            finalUpdate.isHoldCorrection() ? "hold correction" : "align",
            finalUpdate.getCenterError(),
            finalUpdate.getFrozenTargetDeltaDeg(),
            finalUpdate.getTargetDeltaDeg(),
            currentYawDeg);
      }
      if (finalUpdate.isFinished()) {
        Timber.i(
            "Final heading align finish: reason=%s turned=%.1f target=%.1f deg",
            finalUpdate.getFinishReason(),
            finalUpdate.getTurnedDeg(),
            finalUpdate.getTargetDeltaDeg());
      }
      return finalUpdate.isHandled() ? finalUpdate.getControl() : new Control(0.0f, 0.0f);
    }

    finalHeadingController.reset();
    if (visualDriveMode == VisualDriveMode.TURN) {
      if (gyroTurnRestartBlocked) {
        if (lastVisualUpdateAt <= gyroTurnCompletionVisionTimestamp) {
          return new Control(0.0f, 0.0f);
        }
        float centerError = Math.abs(visualCenterError);
        if (centerError <= GYRO_TURN_CENTER_SETTLED_ERROR) {
          gyroTurnRestartBlocked = false;
          return new Control(0.0f, 0.0f);
        }
        if (centerError < GYRO_TURN_RESTART_ERROR) {
          return new Control(0.0f, 0.0f);
        }
        gyroTurnRestartBlocked = false;
      }
      if (now < gyroTurnCooldownUntil) {
        return new Control(0.0f, 0.0f);
      }
      if (!gyroTurnActive) {
        float centerError = visualCenterError;
        float bearingDeg =
            Math.max(
                GYRO_TURN_MIN_BEARING_DEG,
                Math.min(
                    GYRO_TURN_MAX_BEARING_DEG, Math.abs(centerError) * GYRO_TURN_MAX_BEARING_DEG));
        gyroTurnStartYawDeg = currentYawDeg;
        gyroTurnTargetDeltaDeg = Math.copySign(bearingDeg, centerError) * GYRO_TURN_TARGET_YAW_SIGN;
        smoothedGyroTurnControl = 0.0f;
        lastGyroTurnYawDeg = currentYawDeg;
        lastGyroTurnYawAt = now;
        filteredGyroTurnYawRateDps = 0.0f;
        gyroTurnStartedAt = now;
        gyroTurnActive = true;
        Timber.i(
            "Gyro turn start: error=%.3f target=%.1f deg", centerError, gyroTurnTargetDeltaDeg);
      }

      float turnedDeg = shortestAngle(currentYawDeg - gyroTurnStartYawDeg);
      float targetDeltaDeg = gyroTurnTargetDeltaDeg;
      float turnDt = Math.max(0.02f, Math.min(0.5f, (now - lastGyroTurnYawAt) / 1000.0f));
      float rawYawRate = shortestAngle(currentYawDeg - lastGyroTurnYawDeg) / turnDt;
      filteredGyroTurnYawRateDps +=
          (rawYawRate - filteredGyroTurnYawRateDps) * GYRO_TURN_YAW_RATE_FILTER;
      lastGyroTurnYawDeg = currentYawDeg;
      lastGyroTurnYawAt = now;
      float predictedCoastDeg =
          Math.min(
              GYRO_TURN_MAX_BRAKE_LEAD_DEG,
              Math.abs(filteredGyroTurnYawRateDps) * GYRO_TURN_BRAKE_LEAD_MS / 1000.0f);
      boolean sameDirection = Math.signum(turnedDeg) == Math.signum(targetDeltaDeg);
      float remainingTurnDeg = Math.max(0.0f, Math.abs(targetDeltaDeg) - Math.abs(turnedDeg));
      boolean coastStop =
          sameDirection
              && remainingTurnDeg > GYRO_TURN_DEADBAND_DEG
              && remainingTurnDeg <= GYRO_TURN_COAST_STOP_ZONE_DEG
              && Math.abs(filteredGyroTurnYawRateDps) >= GYRO_TURN_COAST_STOP_MIN_RATE_DPS;
      boolean targetReached =
          sameDirection
              && Math.abs(turnedDeg)
                  >= Math.max(
                      0.0f, Math.abs(targetDeltaDeg) - GYRO_TURN_DEADBAND_DEG - predictedCoastDeg);
      boolean overshot =
          sameDirection
              && Math.abs(turnedDeg) > Math.abs(targetDeltaDeg) + GYRO_TURN_MAX_OVERSHOOT_DEG;
      boolean wrongDirection =
          !sameDirection
              && Math.abs(turnedDeg)
                  > Math.max(GYRO_TURN_WRONG_DIRECTION_MIN_DEG, Math.abs(targetDeltaDeg) * 0.25f)
              && now - gyroTurnStartedAt >= GYRO_TURN_WRONG_DIRECTION_MIN_MS;
      boolean timedOut = now - gyroTurnStartedAt >= GYRO_TURN_TIMEOUT_MS;
      if (coastStop || targetReached || overshot || wrongDirection || timedOut) {
        GyroTurnFinishReason reason =
            coastStop
                ? GyroTurnFinishReason.COAST_STOP
                : (overshot
                    ? GyroTurnFinishReason.OVERSHOOT
                    : (targetReached
                        ? GyroTurnFinishReason.TARGET_REACHED
                        : (wrongDirection
                            ? GyroTurnFinishReason.WRONG_DIRECTION
                            : GyroTurnFinishReason.TIMEOUT)));
        finishGyroTurn(now, reason);
        return new Control(0.0f, 0.0f);
      }
      float requestedTurnControl = Math.max(baseControl.getLeft(), baseControl.getRight());
      smoothedGyroTurnControl +=
          (requestedTurnControl - smoothedGyroTurnControl) * GYRO_TURN_CONTROL_SMOOTHING;
      return baseControl.getLeft() > 0.0f
          ? new Control(smoothedGyroTurnControl, 0.0f)
          : new Control(0.0f, smoothedGyroTurnControl);
    }

    if (gyroTurnActive) {
      finishGyroTurn(now, GyroTurnFinishReason.MODE_CHANGED);
    }
    if (visualDriveMode == VisualDriveMode.STRAIGHT) {
      straightStopDetectedAt = 0;
      straightStopHoldStarted = false;
      return applyHeadingHold(baseControl, now);
    }
    resetStraightHeading();
    return baseControl;
  }

  private void applyHeadingControl(Control output, long now) {
    boolean changed =
        lastAppliedControl == null
            || Math.abs(lastAppliedControl.getLeft() - output.getLeft()) > 0.005f
            || Math.abs(lastAppliedControl.getRight() - output.getRight()) > 0.005f;
    if (changed || now - lastControlSentAt >= 200) {
      vehicle.setControl(output);
      lastAppliedControl = output;
      lastControlSentAt = now;
    }
    updateControlInfoThrottled(now);
  }

  private void updateControlInfoThrottled(long now) {
    if (now - lastControlInfoUpdateAt >= CONTROL_INFO_UPDATE_INTERVAL_MS) {
      lastControlInfoUpdateAt = now;
      updateControlInfo();
    }
  }

  private synchronized Control applyHeadingHold(Control control, long now) {
    if (control.getLeft() <= 0.0f || control.getRight() <= 0.0f) {
      if (straightHeadingActive
          && now - lastStraightHeadingActiveAt <= STRAIGHT_HEADING_INTERRUPT_GRACE_MS) {
        return control;
      }
      resetStraightHeading();
      return control;
    }
    if (!straightHeadingActive) {
      straightHeadingActive = true;
      straightReferenceYawDeg = currentYawDeg;
      straightHeadingIntegral = 0.0f;
      lastStraightHeadingError = 0.0f;
      filteredStraightHeadingErrorRate = 0.0f;
      straightHeadingStartedAt = now;
      lastStraightCorrectionAt = now;
      lastStraightHeadingLogAt = now;
      lastStraightHeadingActiveAt = now;
      Timber.i("Straight heading baseline: yaw=%.1f deg", straightReferenceYawDeg);
      return control;
    }
    lastStraightHeadingActiveAt = now;
    float dt = Math.max(0.02f, Math.min(0.5f, (now - lastStraightCorrectionAt) / 1000.0f));
    lastStraightCorrectionAt = now;
    float headingError =
        shortestAngle(currentYawDeg - straightReferenceYawDeg) * GYRO_STRAIGHT_YAW_SIGN;
    if (Math.abs(headingError) < GYRO_HEADING_DEADBAND_DEG) {
      straightHeadingIntegral *= 0.8f;
      filteredStraightHeadingErrorRate *= 0.5f;
      lastStraightHeadingError = headingError;
      return control;
    }
    float rawErrorRate = (headingError - lastStraightHeadingError) / dt;
    filteredStraightHeadingErrorRate +=
        (rawErrorRate - filteredStraightHeadingErrorRate) * GYRO_HEADING_DERIVATIVE_FILTER;
    lastStraightHeadingError = headingError;
    straightHeadingIntegral =
        Math.max(
            -GYRO_HEADING_INTEGRAL_LIMIT,
            Math.min(GYRO_HEADING_INTEGRAL_LIMIT, straightHeadingIntegral + headingError * dt));
    float maxCorrection =
        now - straightHeadingStartedAt < GYRO_HEADING_STARTUP_MS
            ? GYRO_HEADING_STARTUP_MAX_DIFF
            : GYRO_HEADING_MAX_DIFF;
    float correction =
        Math.max(
            -maxCorrection,
            Math.min(
                maxCorrection,
                GYRO_HEADING_KP * headingError
                    + GYRO_HEADING_KD * filteredStraightHeadingErrorRate
                    + GYRO_HEADING_KI * straightHeadingIntegral));
    if (now - lastStraightHeadingLogAt >= 500) {
      Timber.i(
          "Straight heading: yaw=%.1f ref=%.1f error=%.1f dt=%.3f correction=%.3f",
          currentYawDeg, straightReferenceYawDeg, headingError, dt, correction);
      lastStraightHeadingLogAt = now;
    }
    float left = Math.max(0.0f, Math.min(1.0f, control.getLeft() - correction));
    float right = Math.max(0.0f, Math.min(1.0f, control.getRight() + correction));
    return new Control(left, right);
  }

  private synchronized Control computeStraightStopHeadingHold(long now) {
    if (!straightHeadingActive) {
      return new Control(0.0f, 0.0f);
    }
    if (straightStopDetectedAt == 0) {
      straightStopDetectedAt = now;
    }
    if (now - straightStopDetectedAt < STRAIGHT_STOP_HOLD_SETTLE_MS) {
      return new Control(0.0f, 0.0f);
    }

    float headingError = shortestAngle(currentYawDeg - straightReferenceYawDeg);
    if (Math.abs(headingError) <= STRAIGHT_STOP_HOLD_DEADBAND_DEG
        || now - straightStopDetectedAt >= STRAIGHT_STOP_HOLD_TIMEOUT_MS) {
      return new Control(0.0f, 0.0f);
    }
    if (!straightStopHoldStarted) {
      straightStopHoldStarted = true;
      Timber.i(
          "Straight stop hold start: yaw=%.1f ref=%.1f error=%.1f",
          currentYawDeg, straightReferenceYawDeg, headingError);
    }
    return headingError > 0.0f
        ? new Control(STRAIGHT_STOP_HOLD_CONTROL, 0.0f)
        : new Control(0.0f, STRAIGHT_STOP_HOLD_CONTROL);
  }

  private synchronized void finishGyroTurn(long now, GyroTurnFinishReason reason) {
    Timber.i(
        "Gyro turn finish: reason=%s elapsed=%dms turned=%.1f deg target=%.1f deg",
        reason,
        now - gyroTurnStartedAt,
        shortestAngle(currentYawDeg - gyroTurnStartYawDeg),
        gyroTurnTargetDeltaDeg);
    gyroTurnActive = false;
    gyroTurnCooldownUntil = now + GYRO_TURN_COOLDOWN_MS;
    gyroTurnRestartBlocked = true;
    gyroTurnCompletionVisionTimestamp = lastVisualUpdateAt;
    smoothedGyroTurnControl = 0.0f;
    filteredGyroTurnYawRateDps = 0.0f;
    resetStraightHeading();
  }

  private synchronized void resetStraightHeading() {
    straightHeadingActive = false;
    straightHeadingIntegral = 0.0f;
    lastStraightHeadingError = 0.0f;
    filteredStraightHeadingErrorRate = 0.0f;
    straightHeadingStartedAt = 0;
    straightStopDetectedAt = 0;
    straightStopHoldStarted = false;
    lastStraightCorrectionAt = 0;
    lastStraightHeadingLogAt = 0;
    lastStraightHeadingActiveAt = 0;
  }

  private synchronized void resetGyroTurnState() {
    gyroTurnActive = false;
    gyroTurnStartYawDeg = 0.0f;
    gyroTurnTargetDeltaDeg = 0.0f;
    smoothedGyroTurnControl = 0.0f;
    lastGyroTurnYawDeg = 0.0f;
    lastGyroTurnYawAt = 0;
    filteredGyroTurnYawRateDps = 0.0f;
    gyroTurnStartedAt = 0;
    gyroTurnCooldownUntil = 0;
    gyroTurnRestartBlocked = false;
    gyroTurnCompletionVisionTimestamp = 0;
  }

  private static float shortestAngle(float angleDeg) {
    float angle = angleDeg % 360.0f;
    if (angle >= 180.0f) angle -= 360.0f;
    if (angle < -180.0f) angle += 360.0f;
    return angle;
  }

  private void updateControlInfo() {
    float left = vehicle.getLeftSpeed();
    float right = vehicle.getRightSpeed();
    requireActivity()
        .runOnUiThread(
            () ->
                binding.controllerContainer.controlInfo.setText(
                    String.format(Locale.US, "%.0f,%.0f", left, right)));
  }

  protected Model getModel() {
    return model;
  }

  @Override
  protected void setModel(Model model) {
    if (this.model != model) {
      Timber.d("Updating  model: %s", model);
      this.model = model;
      preferencesManager.setObjectNavModel(model.name);
      onInferenceConfigurationChanged();
    }
  }

  protected Network.Device getDevice() {
    return device;
  }

  private void setDevice(Network.Device device) {
    if (this.device != device) {
      Timber.d("Updating  device: %s", device);
      this.device = device;
      final boolean threadsEnabled = device == Network.Device.CPU;
      binding.plus.setEnabled(threadsEnabled);
      binding.minus.setEnabled(threadsEnabled);
      binding.threads.setText(threadsEnabled ? String.valueOf(numThreads) : "N/A");
      if (threadsEnabled) binding.threads.setTextColor(Color.BLACK);
      else binding.threads.setTextColor(Color.GRAY);
      preferencesManager.setDevice(device.ordinal());
      onInferenceConfigurationChanged();
    }
  }

  protected int getNumThreads() {
    return numThreads;
  }

  private void setNumThreads(int numThreads) {
    if (this.numThreads != numThreads) {
      Timber.d("Updating  numThreads: %s", numThreads);
      this.numThreads = numThreads;
      preferencesManager.setNumThreads(numThreads);
      onInferenceConfigurationChanged();
    }
  }

  private String[] getModelFiles() {
    return requireActivity().getFilesDir().list((dir1, name) -> name.endsWith(".tflite"));
  }

  private void setSpeedMode(Enums.SpeedMode speedMode) {
    if (speedMode != null) {
      switch (speedMode) {
        case SLOW:
          binding.controllerContainer.speedMode.setImageResource(R.drawable.ic_speed_low);
          break;
        case NORMAL:
          binding.controllerContainer.speedMode.setImageResource(R.drawable.ic_speed_medium);
          break;
        case FAST:
          binding.controllerContainer.speedMode.setImageResource(R.drawable.ic_speed_high);
          break;
      }

      Timber.d("Updating  controlSpeed: %s", speedMode);
      preferencesManager.setSpeedMode(speedMode.getValue());
      vehicle.setSpeedMultiplier(speedMode.getValue());
    }
  }

  private void setControlMode(Enums.ControlMode controlMode) {
    if (controlMode != null) {
      switch (controlMode) {
        case GAMEPAD:
          binding.controllerContainer.controlMode.setImageResource(R.drawable.ic_controller);
          disconnectPhoneController();
          break;
        case PHONE:
          binding.controllerContainer.controlMode.setImageResource(R.drawable.ic_phone);
          if (!PermissionUtils.hasControllerPermissions(requireActivity()))
            requestPermissionLauncher.launch(Constants.PERMISSIONS_CONTROLLER);
          else connectPhoneController();
          break;
        case WEBSERVER:
          binding.controllerContainer.controlMode.setImageResource(R.drawable.ic_server);
          if (!PermissionUtils.hasControllerPermissions(requireActivity()))
            requestPermissionLauncher.launch(Constants.PERMISSIONS_CONTROLLER);
          else connectWebController();
          break;
      }
      Timber.d("Updating  controlMode: %s", controlMode);
      preferencesManager.setControlMode(controlMode.getValue());
    }
  }

  protected void setDriveMode(Enums.DriveMode driveMode) {
    if (driveMode != null) {
      switch (driveMode) {
        case DUAL:
          binding.controllerContainer.driveMode.setImageResource(R.drawable.ic_dual);
          break;
        case GAME:
          binding.controllerContainer.driveMode.setImageResource(R.drawable.ic_game);
          break;
        case JOYSTICK:
          binding.controllerContainer.driveMode.setImageResource(R.drawable.ic_joystick);
          break;
      }

      Timber.d("Updating  driveMode: %s", driveMode);
      vehicle.setDriveMode(driveMode);
      preferencesManager.setDriveMode(driveMode.getValue());
    }
  }

  private void connectPhoneController() {
    phoneController.connect(requireContext());
    Enums.DriveMode savedDriveMode = Enums.DriveMode.getByID(preferencesManager.getDriveMode());
    // Currently only dual drive mode supported
    setDriveMode(Enums.DriveMode.DUAL);
    binding.controllerContainer.driveMode.setAlpha(0.5f);
    binding.controllerContainer.driveMode.setEnabled(false);
    preferencesManager.setDriveMode(savedDriveMode.getValue());
  }

  private void connectWebController() {
    phoneController.connectWebServer();
    Enums.DriveMode savedDriveMode = Enums.DriveMode.getByID(preferencesManager.getDriveMode());
    // Currently only dual drive mode supported
    setDriveMode(Enums.DriveMode.GAME);
    binding.controllerContainer.driveMode.setAlpha(0.5f);
    binding.controllerContainer.driveMode.setEnabled(false);
    preferencesManager.setDriveMode(savedDriveMode.getValue());
  }

  private void disconnectPhoneController() {
    phoneController.disconnect();
    setDriveMode(Enums.DriveMode.getByID(preferencesManager.getDriveMode()));
    binding.controllerContainer.driveMode.setEnabled(true);
    binding.controllerContainer.driveMode.setAlpha(1.0f);
  }
}
