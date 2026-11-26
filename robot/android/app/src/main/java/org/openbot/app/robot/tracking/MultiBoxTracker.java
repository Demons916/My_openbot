/* Copyright 2019 The TensorFlow Authors. All Rights Reserved.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
==============================================================================*/

// Modified by Matthias Mueller - Intel Intelligent Systems Lab - 2020

package org.openbot.app.robot.tracking;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Paint.Cap;
import android.graphics.Paint.Join;
import android.graphics.Paint.Style;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Pair;
import android.util.TypedValue;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import org.openbot.app.robot.env.BorderedText;
import org.openbot.app.robot.env.ImageUtils;
import org.openbot.app.robot.env.Logger;
import org.openbot.app.robot.tflite.Detector.Recognition;
import org.openbot.app.robot.vehicle.Control;

/** A tracker that handles non-max suppression and matches existing objects to new detections. */
public class MultiBoxTracker {
  private static final float TEXT_SIZE_DIP = 18;
  private static final float MIN_SIZE = 6.0f;
  private static final int[] COLORS = {
    Color.BLUE,
    Color.RED,
    Color.GREEN,
    Color.YELLOW,
    Color.CYAN,
    Color.MAGENTA,
    Color.WHITE,
    Color.parseColor("#55FF55"),
    Color.parseColor("#FFA500"),
    Color.parseColor("#FF8888"),
    Color.parseColor("#AAAAFF"),
    Color.parseColor("#FFFFAA"),
    Color.parseColor("#55AAAA"),
    Color.parseColor("#AA33AA"),
    Color.parseColor("#0D0068")
  };
  final List<Pair<Float, RectF>> screenRects = new LinkedList<Pair<Float, RectF>>();
  private final Logger logger = new Logger();
  private final Queue<Integer> availableColors = new LinkedList<Integer>();
  private final List<TrackedRecognition> trackedObjects = new LinkedList<TrackedRecognition>();
  private final Paint boxPaint = new Paint();
  private final float textSizePx;
  private final BorderedText borderedText;
  private Matrix frameToCanvasMatrix;
  private int frameWidth;
  private int frameHeight;
  private int sensorOrientation;
  private float leftControl;
  private float rightControl;
  private boolean useDynamicSpeed = false;

  // Person-following steering tuning.
  // Reduce STEERING_GAIN if the robot still turns too aggressively.
  private static final float STEERING_GAIN = 0.35f;
  // Start turning only after leaving the center 42% band.
  private static final float TURN_TRIGGER_THRESHOLD = 0.20f;
  // Once turning, keep correcting until the target is close to the center.
  private static final float TURN_TARGET_DEADBAND = 0.12f;
  // Close to the target, avoid large realignment turns for small center errors.
  private static final float GOAL_ALIGN_DEADBAND = 0.10f;
  // Stop approaching once the detected object fills this much of the frame.
  private static final float TARGET_BOX_AREA_RATIO = 0.85f;
  private static final float TARGET_BOX_RELEASE_AREA_RATIO = 0.75f;
  private static final float STEERING_SMOOTHING = 0.30f;
  private static final float AUTO_SPEED_LIMIT = 0.85f;
  private static final float AUTO_TURN_LIMIT = 0.65f;
  private static final float TURN_MIN_LIMIT = 0.72f;
  private static final float TURN_START_LIMIT = 0.55f;
  private static final float TURN_THROTTLE_SMOOTHING = 0.22f;
  private static final float MIN_AUTO_CONTROL = 0.68f;
  private static final long TURN_STOP_SETTLE_MS = 300;
  private static final float CENTER_BRAKE_LOOKAHEAD_SECONDS = 0.35f;
  private static final long CENTER_BRAKE_HOLD_MS = 250;
  private static final long TARGET_LOSS_GRACE_MS = 500;
  private static final long TURN_TRIGGER_CONFIRM_MS = 250;
  private float smoothedSteering;
  private float smoothedTurnControl;
  private boolean turnActive;
  private boolean turnStopPending;
  private long turnStopStartedAt;
  private int lastTurnDirection;
  private float lastCenterError = Float.NaN;
  private long lastCenterSampleAt;
  private boolean centerBrakeLatched;
  private long centerBrakeStartedAt;
  private long turnCandidateSince;
  private int turnCandidateDirection;
  private volatile float lastCenterErrorNormalized;
  private volatile float lastBoxAreaRatio;
  private volatile boolean targetVisible;
  private volatile boolean goalStop;
  private volatile boolean goalReached;
  private boolean goalLatched;
  private long lastTargetSeenAt;

  public MultiBoxTracker(final Context context) {
    for (final int color : COLORS) {
      availableColors.add(color);
    }

    boxPaint.setColor(Color.RED);
    boxPaint.setStyle(Style.STROKE);
    boxPaint.setStrokeWidth(10.0f);
    boxPaint.setStrokeCap(Cap.ROUND);
    boxPaint.setStrokeJoin(Join.ROUND);
    boxPaint.setStrokeMiter(100);

    textSizePx =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, TEXT_SIZE_DIP, context.getResources().getDisplayMetrics());
    borderedText = new BorderedText(textSizePx);
  }

  public synchronized void setFrameConfiguration(
      final int width, final int height, final int sensorOrientation) {
    frameWidth = width;
    frameHeight = height;
    this.sensorOrientation = sensorOrientation;
  }

  public synchronized void drawDebug(final Canvas canvas) {
    final Paint textPaint = new Paint();
    textPaint.setColor(Color.WHITE);
    textPaint.setTextSize(60.0f);

    final Paint boxPaint = new Paint();
    boxPaint.setColor(Color.RED);
    boxPaint.setAlpha(200);
    boxPaint.setStyle(Style.STROKE);

    for (final Pair<Float, RectF> detection : screenRects) {
      final RectF rect = detection.second;
      canvas.drawRect(rect, boxPaint);
      canvas.drawText("" + detection.first, rect.left, rect.top, textPaint);
      borderedText.drawText(canvas, rect.centerX(), rect.centerY(), "" + detection.first);
    }
  }

  public synchronized void trackResults(final List<Recognition> results, final long timestamp) {
    logger.i("Processing %d results from %d", results.size(), timestamp);
    processResults(results);
  }

  private Matrix getFrameToCanvasMatrix() {
    return frameToCanvasMatrix;
  }

  private void updateFrameToCanvasMatrix(int canvasHeight, int canvasWidth) {
    final boolean rotated = sensorOrientation % 180 == 90;
    final float multiplier =
        Math.min(
            canvasHeight / (float) (rotated ? frameWidth : frameHeight),
            canvasWidth / (float) (rotated ? frameHeight : frameWidth));
    frameToCanvasMatrix =
        ImageUtils.getTransformationMatrix(
            frameWidth,
            frameHeight,
            (int) (multiplier * (rotated ? frameHeight : frameWidth)),
            (int) (multiplier * (rotated ? frameWidth : frameHeight)),
            sensorOrientation,
            new RectF(0, 0, 0, 0),
            false);
  }

  /**
   * Determine the robot controls/steering from the position of the tracked object/person on screen.
   * The follow speed is adjusted based on the area of the bounding box of the tracked object.
   * Assumption: large object box --> close to object --> slow down
   *
   * @return the adjusted speed control for left and right wheels in the range -1.0 ... 1.0
   */
  public synchronized Control updateTarget() {
    long updateNow = SystemClock.elapsedRealtime();
    goalStop = false;
    goalReached = goalLatched;
    if (!trackedObjects.isEmpty()) {
      targetVisible = true;
      lastTargetSeenAt = updateNow;
      // Pick detection with highest probability
      final RectF trackedPos = new RectF(trackedObjects.get(0).location);
      final boolean rotated = sensorOrientation % 180 == 90;
      float imgWidth = (float) (rotated ? frameHeight : frameWidth);
      // calculate track box area for distance estimate
      float boxArea = trackedPos.height() * trackedPos.width();
      final float boxAreaRatio = boxArea / (frameWidth * frameHeight);
      lastBoxAreaRatio = boxAreaRatio;
      float centerX = (rotated ? trackedPos.centerY() : trackedPos.centerX());
      // Make sure object center is in frame
      centerX = Math.max(0.0f, Math.min(centerX, imgWidth));
      // Scale relative position along x-axis between -1 and 1
      float x_pos_norm = 1.0f - 2.0f * centerX / imgWidth;
      // Scale for steering signal and account for rotation,
      float x_pos_scaled = rotated ? -x_pos_norm * 1.0f : x_pos_norm * 1.0f;
      lastCenterErrorNormalized = x_pos_scaled;
      //// Scale by "exponential" function: y = x / sqrt(1-x^2)
      // Math.max (Math.min(x_pos_norm / Math.sqrt(1 - x_pos_norm * x_pos_norm),2),-2);

      final float centerError = Math.abs(x_pos_scaled);
      int centerDirection = x_pos_scaled >= 0.0f ? 1 : -1;
      long now = updateNow;
      float centerErrorRate = 0.0f;
      if (!Float.isNaN(lastCenterError) && lastCenterSampleAt > 0 && now > lastCenterSampleAt) {
        float dt = (now - lastCenterSampleAt) / 1000.0f;
        centerErrorRate = (lastCenterError - centerError) / dt;
      }
      lastCenterError = centerError;
      lastCenterSampleAt = now;

      boolean predictedCenterCrossing =
          centerBrakeLatched
              || (centerErrorRate > 0.0f
                  && centerError - centerErrorRate * CENTER_BRAKE_LOOKAHEAD_SECONDS
                      <= TURN_TARGET_DEADBAND);
      if (predictedCenterCrossing && !centerBrakeLatched) {
        centerBrakeLatched = true;
        centerBrakeStartedAt = now;
      } else if (centerBrakeLatched && now - centerBrakeStartedAt >= CENTER_BRAKE_HOLD_MS) {
        centerBrakeLatched = false;
      }

      boolean crossedCenter =
          turnActive && lastTurnDirection != 0 && centerDirection != lastTurnDirection;
      boolean goalStop =
          boxAreaRatio >= TARGET_BOX_AREA_RATIO && centerError <= GOAL_ALIGN_DEADBAND;
      this.goalStop = goalStop;
      if (boxAreaRatio >= TARGET_BOX_AREA_RATIO) {
        goalLatched = true;
      } else if (boxAreaRatio < TARGET_BOX_RELEASE_AREA_RATIO) {
        goalLatched = false;
      }
      goalReached = goalLatched;
      boolean goalAlignmentRequired =
          boxAreaRatio >= TARGET_BOX_AREA_RATIO && centerError > GOAL_ALIGN_DEADBAND;
      boolean turnCandidate = goalAlignmentRequired || centerError > TURN_TRIGGER_THRESHOLD;
      if (!turnActive && turnCandidate) {
        if (turnCandidateDirection != centerDirection) {
          turnCandidateDirection = centerDirection;
          turnCandidateSince = now;
        }
      } else {
        turnCandidateDirection = 0;
        turnCandidateSince = 0;
      }
      boolean turnConfirmed =
          !turnActive
              && turnCandidateSince > 0
              && now - turnCandidateSince >= TURN_TRIGGER_CONFIRM_MS;
      boolean turnRequired =
          !crossedCenter
              && !goalStop
              && !centerBrakeLatched
              && (turnActive ? centerError > TURN_TARGET_DEADBAND : turnConfirmed);
      if (!turnRequired) {
        // Stop turning at the goal or as soon as center is crossed.
        turnActive = false;
        turnStopPending = false;
        lastTurnDirection = 0;
        centerBrakeLatched = false;
        turnCandidateSince = 0;
        turnCandidateDirection = 0;
        smoothedSteering = 0.0f;
        smoothedTurnControl = 0.0f;
        if (!goalStop && !crossedCenter && boxAreaRatio < TARGET_BOX_AREA_RATIO) {
          leftControl = AUTO_SPEED_LIMIT;
          rightControl = AUTO_SPEED_LIMIT;
        } else {
          leftControl = 0.0f;
          rightControl = 0.0f;
        }
      } else {
        turnActive = true;
        if (!turnStopPending) {
          turnStopPending = true;
          turnStopStartedAt = now;
          smoothedSteering = 0.0f;
          smoothedTurnControl = 0.0f;
          lastTurnDirection = centerDirection;
        }

        if (now - turnStopStartedAt < TURN_STOP_SETTLE_MS) {
          // Brake first and keep both wheels at zero before starting the pivot.
          leftControl = 0.0f;
          rightControl = 0.0f;
        } else {
          final float turnRange = 1.0f - TURN_TARGET_DEADBAND;
          final float normalizedError = (centerError - TURN_TARGET_DEADBAND) / turnRange;
          float steering = Math.copySign(normalizedError * STEERING_GAIN, x_pos_scaled);
          steering = Math.max(-1.0f, Math.min(1.0f, steering));
          smoothedSteering += (steering - smoothedSteering) * STEERING_SMOOTHING;
          steering = smoothedSteering;
          float targetTurnControl = AUTO_TURN_LIMIT;
          if (smoothedTurnControl <= 0.0f) {
            smoothedTurnControl = TURN_START_LIMIT;
          }
          smoothedTurnControl +=
              (targetTurnControl - smoothedTurnControl) * TURN_THROTTLE_SMOOTHING;
          float turnControl = Math.max(TURN_START_LIMIT, smoothedTurnControl);

          if (steering < 0) {
            leftControl = turnControl;
            rightControl = 0.0f;
          } else {
            leftControl = 0.0f;
            rightControl = turnControl;
          }
        }
      }

      // Avoid PWM values that make the motors buzz without enough torque to move.
      if (!turnActive && leftControl > 0.0f) {
        leftControl = Math.max(leftControl, MIN_AUTO_CONTROL);
      }
      if (!turnActive && rightControl > 0.0f) {
        rightControl = Math.max(rightControl, MIN_AUTO_CONTROL);
      }

    } else {
      targetVisible = false;
      leftControl = 0.0f;
      rightControl = 0.0f;
      lastCenterErrorNormalized = 0.0f;
      lastBoxAreaRatio = 0.0f;
      if (updateNow - lastTargetSeenAt > TARGET_LOSS_GRACE_MS) {
        goalLatched = false;
        goalReached = false;
        smoothedSteering = 0.0f;
        smoothedTurnControl = 0.0f;
        turnActive = false;
        turnStopPending = false;
        lastTurnDirection = 0;
        lastCenterError = Float.NaN;
        lastCenterSampleAt = 0;
        centerBrakeLatched = false;
        turnCandidateSince = 0;
        turnCandidateDirection = 0;
      }
    }

    return new Control(
        (0 > sensorOrientation) ? rightControl : leftControl,
        (0 > sensorOrientation) ? leftControl : rightControl);
  }

  public synchronized void draw(final Canvas canvas) {
    updateFrameToCanvasMatrix(canvas.getHeight(), canvas.getWidth());

    for (final TrackedRecognition recognition : trackedObjects) {
      final RectF trackedPos = new RectF(recognition.location);

      getFrameToCanvasMatrix().mapRect(trackedPos);
      boxPaint.setColor(recognition.color);

      float cornerSize = Math.min(trackedPos.width(), trackedPos.height()) / 8.0f;
      canvas.drawRoundRect(trackedPos, cornerSize, cornerSize, boxPaint);

      final String labelString =
          !TextUtils.isEmpty(recognition.title)
              ? String.format(
                  Locale.US, "%s %.2f", recognition.title, (100 * recognition.detectionConfidence))
              : String.format(Locale.US, "%.2f", 100 * recognition.detectionConfidence);
      borderedText.drawText(
          canvas, trackedPos.left + cornerSize, trackedPos.top, labelString + "%", boxPaint);

      //      if (recognition == trackedObjects.get(0)) {
      //        borderedText.drawText(
      //                canvas,
      //                trackedPos.left + cornerSize,
      //                trackedPos.top + 40.0f,
      //                String.format(Locale.US, "%.2f", leftControl) + "," + String.format("%.2f",
      // rightControl),
      //                boxPaint);
      //      }
    }
  }

  public synchronized void clearTrackedObjects() {
    trackedObjects.clear();
    targetVisible = false;
    goalStop = false;
    goalReached = false;
    goalLatched = false;
    smoothedSteering = 0.0f;
    smoothedTurnControl = 0.0f;
    turnActive = false;
    lastTurnDirection = 0;
    lastCenterErrorNormalized = 0.0f;
    lastBoxAreaRatio = 0.0f;
    lastCenterError = Float.NaN;
    lastCenterSampleAt = 0;
    centerBrakeLatched = false;
    turnCandidateSince = 0;
    turnCandidateDirection = 0;
    leftControl = 0.0f;
    rightControl = 0.0f;
    turnStopPending = false;
  }

  private void processResults(final List<Recognition> results) {
    final List<Pair<Float, Recognition>> rectsToTrack = new LinkedList<Pair<Float, Recognition>>();

    screenRects.clear();
    final Matrix rgbFrameToScreen = new Matrix(getFrameToCanvasMatrix());

    for (final Recognition result : results) {
      if (result.getLocation() == null) {
        continue;
      }
      final RectF detectionFrameRect = new RectF(result.getLocation());

      final RectF detectionScreenRect = new RectF();
      rgbFrameToScreen.mapRect(detectionScreenRect, detectionFrameRect);

      logger.v(
          "Result! Frame: " + result.getLocation() + " mapped to screen:" + detectionScreenRect);

      screenRects.add(new Pair<Float, RectF>(result.getConfidence(), detectionScreenRect));

      if (detectionFrameRect.width() < MIN_SIZE || detectionFrameRect.height() < MIN_SIZE) {
        logger.w("Degenerate rectangle! " + detectionFrameRect);
        continue;
      }

      rectsToTrack.add(new Pair<Float, Recognition>(result.getConfidence(), result));
    }

    // Clear so objects don't stay if nothing detected.
    trackedObjects.clear();

    if (rectsToTrack.isEmpty()) {
      logger.v("Nothing to track, aborting.");
      return;
    }

    // trackedObjects.clear();
    for (final Pair<Float, Recognition> potential : rectsToTrack) {
      final TrackedRecognition trackedRecognition = new TrackedRecognition();
      trackedRecognition.detectionConfidence = potential.first;
      trackedRecognition.location = new RectF(potential.second.getLocation());
      trackedRecognition.title = potential.second.getTitle();
      trackedRecognition.color = COLORS[trackedObjects.size()];
      trackedObjects.add(trackedRecognition);

      if (trackedObjects.size() >= COLORS.length) {
        break;
      }
    }
  }

  /**
   * Set use of dynamic speed on or off (used in updateTarget())
   *
   * @param isEnabled
   */
  public void setDynamicSpeed(boolean isEnabled) {
    useDynamicSpeed = isEnabled;
  }

  public float getLastCenterErrorNormalized() {
    return lastCenterErrorNormalized;
  }

  public float getLastBoxAreaRatio() {
    return lastBoxAreaRatio;
  }

  public boolean isTargetVisible() {
    return targetVisible;
  }

  public boolean isGoalStop() {
    return goalStop;
  }

  public boolean isGoalReached() {
    return goalReached;
  }

  private static class TrackedRecognition {
    RectF location;
    float detectionConfidence;
    int color;
    String title;
  }
}
