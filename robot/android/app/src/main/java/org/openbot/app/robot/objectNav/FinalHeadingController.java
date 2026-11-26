package org.openbot.app.robot.objectNav;

import org.openbot.app.robot.vehicle.Control;

/**
 * Turns the small visual error left at the goal into a frozen heading target and then holds that
 * heading with short, low-speed single-wheel corrections.
 */
final class FinalHeadingController {
  static final float VISUAL_START_DEADBAND = 0.05f;
  static final float VISUAL_RETARGET_DEADBAND = 0.12f;
  static final int MAX_VISUAL_RETARGETS = 4;
  static final float GYRO_DEADBAND_DEG = 1.5f;
  static final float WRONG_DIRECTION_MIN_DEG = 3.0f;
  static final float MAX_OVERSHOOT_DEG = 5.0f;
  static final float COAST_STOP_REMAINING_DEG = 15.0f;
  static final float COAST_STOP_MIN_RATE_DPS = 5.0f;
  static final long SETTLE_MS = 300;
  static final long HOLD_SETTLE_MS = 150;
  static final long YAW_STABLE_MS = 150;
  static final long SETTLE_TIMEOUT_MS = 1500;
  static final long HOLD_SETTLE_TIMEOUT_MS = 1000;
  static final float MAX_SETTLE_YAW_RATE_DPS = 4.0f;
  static final long ALIGN_TIMEOUT_MS = 1000;
  static final long ALIGN_BRAKE_LEAD_MS = 150;
  static final long WRONG_DIRECTION_MIN_MS = 300;
  static final float MAX_ALIGN_BRAKE_LEAD_DEG = 4.0f;
  static final float ALIGN_YAW_RATE_FILTER = 0.25f;
  static final float ALIGN_CONTROL = 0.68f;
  static final float MIN_ALIGN_CONTROL = 0.60f;
  static final float ALIGN_CONTROL_SMOOTHING = 0.25f;

  enum State {
    IDLE,
    SETTLING,
    ALIGNING,
    HOLDING
  }

  enum FinishReason {
    ALIGNED,
    COAST_STOP,
    OVERSHOOT,
    WRONG_DIRECTION,
    TIMEOUT
  }

  static final class Update {
    private final boolean handled;
    private final boolean started;
    private final boolean finished;
    private final boolean holdCorrection;
    private final Control control;
    private final float centerError;
    private final float frozenTargetDeltaDeg;
    private final float targetDeltaDeg;
    private final float turnedDeg;
    private final FinishReason finishReason;

    private Update(
        boolean handled,
        boolean started,
        boolean finished,
        boolean holdCorrection,
        Control control,
        float centerError,
        float frozenTargetDeltaDeg,
        float targetDeltaDeg,
        float turnedDeg,
        FinishReason finishReason) {
      this.handled = handled;
      this.started = started;
      this.finished = finished;
      this.holdCorrection = holdCorrection;
      this.control = control;
      this.centerError = centerError;
      this.frozenTargetDeltaDeg = frozenTargetDeltaDeg;
      this.targetDeltaDeg = targetDeltaDeg;
      this.turnedDeg = turnedDeg;
      this.finishReason = finishReason;
    }

    static Update notHandled() {
      return new Update(false, false, false, false, null, 0.0f, 0.0f, 0.0f, 0.0f, null);
    }

    boolean isHandled() {
      return handled;
    }

    boolean isStarted() {
      return started;
    }

    boolean isFinished() {
      return finished;
    }

    boolean isHoldCorrection() {
      return holdCorrection;
    }

    Control getControl() {
      return control;
    }

    float getCenterError() {
      return centerError;
    }

    float getFrozenTargetDeltaDeg() {
      return frozenTargetDeltaDeg;
    }

    float getTargetDeltaDeg() {
      return targetDeltaDeg;
    }

    float getTurnedDeg() {
      return turnedDeg;
    }

    FinishReason getFinishReason() {
      return finishReason;
    }
  }

  private final float yawSign;
  private final float maxBearingDeg;
  private State state = State.IDLE;
  private float startYawDeg;
  private float frozenTargetDeltaDeg;
  private float frozenTargetYawDeg;
  private float targetDeltaDeg;
  private long phaseStartedAt;
  private float lastSettleYawDeg;
  private long lastSettleYawAt;
  private long stableYawSince;
  private long holdStartedAt;
  private float lastAlignYawDeg;
  private long lastAlignYawAt;
  private float filteredAlignYawRateDps;
  private float smoothedAlignControl;
  private boolean goalEpisodeCompleted;
  private int visualRetargetCount;
  private long lastVisualRetargetTimestamp;

  FinalHeadingController(float yawSign, float maxBearingDeg) {
    this.yawSign = yawSign;
    this.maxBearingDeg = maxBearingDeg;
  }

  synchronized Update update(
      boolean atGoal, float centerError, float currentYawDeg, long now, boolean mirrorControl) {
    return update(atGoal, centerError, currentYawDeg, now, now, mirrorControl);
  }

  synchronized Update update(
      boolean atGoal,
      float centerError,
      float currentYawDeg,
      long now,
      long visualUpdatedAt,
      boolean mirrorControl) {
    if (!atGoal) {
      reset();
      return Update.notHandled();
    }

    switch (state) {
      case IDLE:
        if (goalEpisodeCompleted || Math.abs(centerError) <= VISUAL_START_DEADBAND) {
          goalEpisodeCompleted = true;
          frozenTargetYawDeg = currentYawDeg;
          lastVisualRetargetTimestamp = visualUpdatedAt;
          enterHolding(currentYawDeg, now);
          return handledStop(centerError);
        }
        startAlignment(centerError, currentYawDeg, now, visualUpdatedAt);
        return new Update(
            true,
            true,
            false,
            false,
            zeroControl(),
            centerError,
            frozenTargetDeltaDeg,
            targetDeltaDeg,
            0.0f,
            null);

      case SETTLING:
        if (!yawSettled(currentYawDeg, now, phaseStartedAt, SETTLE_MS, SETTLE_TIMEOUT_MS)) {
          return handledStop(centerError);
        }
        startYawDeg = currentYawDeg;
        targetDeltaDeg = shortestAngle(frozenTargetYawDeg - currentYawDeg);
        if (Math.abs(targetDeltaDeg) <= GYRO_DEADBAND_DEG) {
          goalEpisodeCompleted = true;
          lastVisualRetargetTimestamp = visualUpdatedAt;
          enterHolding(currentYawDeg, now);
          return handledStop(centerError);
        }
        state = State.ALIGNING;
        smoothedAlignControl = MIN_ALIGN_CONTROL;
        phaseStartedAt = now;
        lastAlignYawDeg = currentYawDeg;
        lastAlignYawAt = now;
        filteredAlignYawRateDps = 0.0f;
        return handledPivot(centerError, 0.0f, mirrorControl);

      case ALIGNING:
        float turnedDeg = shortestAngle(currentYawDeg - startYawDeg);
        float absTurned = Math.abs(turnedDeg);
        float absTarget = Math.abs(targetDeltaDeg);
        float alignDt = Math.max(0.02f, Math.min(0.5f, (now - lastAlignYawAt) / 1000.0f));
        float rawYawRate = shortestAngle(currentYawDeg - lastAlignYawDeg) / alignDt;
        filteredAlignYawRateDps += (rawYawRate - filteredAlignYawRateDps) * ALIGN_YAW_RATE_FILTER;
        lastAlignYawDeg = currentYawDeg;
        lastAlignYawAt = now;
        float predictedCoastDeg =
            Math.min(
                MAX_ALIGN_BRAKE_LEAD_DEG,
                Math.abs(filteredAlignYawRateDps) * ALIGN_BRAKE_LEAD_MS / 1000.0f);
        boolean sameDirection =
            targetDeltaDeg != 0.0f && Math.signum(turnedDeg) == Math.signum(targetDeltaDeg);
        float remainingDeg = Math.max(0.0f, absTarget - absTurned);
        boolean coastStop =
            sameDirection
                && remainingDeg > GYRO_DEADBAND_DEG
                && remainingDeg <= COAST_STOP_REMAINING_DEG
                && Math.abs(filteredAlignYawRateDps) >= COAST_STOP_MIN_RATE_DPS;
        boolean reached =
            sameDirection
                && absTurned >= Math.max(0.0f, absTarget - GYRO_DEADBAND_DEG - predictedCoastDeg);
        boolean overshot = sameDirection && absTurned > absTarget + MAX_OVERSHOOT_DEG;
        boolean wrongDirection =
            !sameDirection
                && absTurned > WRONG_DIRECTION_MIN_DEG
                && now - phaseStartedAt >= WRONG_DIRECTION_MIN_MS;
        boolean timedOut = now - phaseStartedAt >= ALIGN_TIMEOUT_MS;

        if (coastStop || reached || overshot || wrongDirection || timedOut) {
          FinishReason reason =
              coastStop
                  ? FinishReason.COAST_STOP
                  : (overshot
                      ? FinishReason.OVERSHOOT
                      : (reached
                          ? FinishReason.ALIGNED
                          : (wrongDirection
                              ? FinishReason.WRONG_DIRECTION
                              : FinishReason.TIMEOUT)));
          if (reason != FinishReason.ALIGNED && reason != FinishReason.COAST_STOP) {
            frozenTargetYawDeg = currentYawDeg;
          }
          float residualDeg = shortestAngle(currentYawDeg - frozenTargetYawDeg);
          goalEpisodeCompleted =
              reason == FinishReason.ALIGNED && Math.abs(residualDeg) <= GYRO_DEADBAND_DEG;
          lastVisualRetargetTimestamp = visualUpdatedAt;
          smoothedAlignControl = 0.0f;
          filteredAlignYawRateDps = 0.0f;
          enterHolding(currentYawDeg, now);
          return new Update(
              true,
              false,
              true,
              false,
              zeroControl(),
              centerError,
              frozenTargetDeltaDeg,
              targetDeltaDeg,
              turnedDeg,
              reason);
        }
        smoothedAlignControl += (ALIGN_CONTROL - smoothedAlignControl) * ALIGN_CONTROL_SMOOTHING;
        return handledPivot(centerError, turnedDeg, mirrorControl);

      case HOLDING:
        if (!yawSettled(
            currentYawDeg, now, holdStartedAt, HOLD_SETTLE_MS, HOLD_SETTLE_TIMEOUT_MS)) {
          return handledStop(centerError);
        }
        float holdErrorDeg = shortestAngle(currentYawDeg - frozenTargetYawDeg);
        if (Math.abs(holdErrorDeg) <= GYRO_DEADBAND_DEG) {
          if (Math.abs(centerError) > VISUAL_RETARGET_DEADBAND
              && visualUpdatedAt > lastVisualRetargetTimestamp
              && visualRetargetCount < MAX_VISUAL_RETARGETS) {
            visualRetargetCount++;
            lastVisualRetargetTimestamp = visualUpdatedAt;
            goalEpisodeCompleted = false;
            startAlignment(centerError, currentYawDeg, now, visualUpdatedAt);
            return new Update(
                true,
                true,
                false,
                false,
                zeroControl(),
                centerError,
                frozenTargetDeltaDeg,
                targetDeltaDeg,
                0.0f,
                null);
          }
          goalEpisodeCompleted = true;
          return handledStop(centerError);
        }
        startStep(currentYawDeg, -holdErrorDeg, now);
        return new Update(
            true,
            true,
            false,
            true,
            pivotForYawDelta(targetDeltaDeg, mirrorControl, smoothedAlignControl),
            centerError,
            frozenTargetDeltaDeg,
            targetDeltaDeg,
            0.0f,
            null);
    }

    return Update.notHandled();
  }

  synchronized void reset() {
    state = State.IDLE;
    startYawDeg = 0.0f;
    frozenTargetDeltaDeg = 0.0f;
    frozenTargetYawDeg = 0.0f;
    targetDeltaDeg = 0.0f;
    phaseStartedAt = 0;
    lastSettleYawDeg = 0.0f;
    lastSettleYawAt = 0;
    stableYawSince = 0;
    holdStartedAt = 0;
    lastAlignYawDeg = 0.0f;
    lastAlignYawAt = 0;
    filteredAlignYawRateDps = 0.0f;
    smoothedAlignControl = 0.0f;
    goalEpisodeCompleted = false;
    visualRetargetCount = 0;
    lastVisualRetargetTimestamp = 0;
  }

  synchronized State getState() {
    return state;
  }

  private void enterHolding(float currentYawDeg, long now) {
    state = State.HOLDING;
    holdStartedAt = now;
    lastSettleYawDeg = currentYawDeg;
    lastSettleYawAt = now;
    stableYawSince = now;
  }

  private boolean yawSettled(
      float currentYawDeg, long now, long startedAt, long minimumDurationMs, long timeoutMs) {
    float settleDt = Math.max(0.02f, Math.min(0.5f, (now - lastSettleYawAt) / 1000.0f));
    float yawRate = Math.abs(shortestAngle(currentYawDeg - lastSettleYawDeg)) / settleDt;
    lastSettleYawDeg = currentYawDeg;
    lastSettleYawAt = now;
    if (yawRate <= MAX_SETTLE_YAW_RATE_DPS) {
      if (stableYawSince == 0) {
        stableYawSince = now;
      }
    } else {
      stableYawSince = 0;
    }
    boolean minimumElapsed = now - startedAt >= minimumDurationMs;
    boolean stable = stableYawSince > 0 && now - stableYawSince >= YAW_STABLE_MS;
    boolean timedOut = now - startedAt >= timeoutMs;
    return (minimumElapsed && stable) || timedOut;
  }

  private void startAlignment(
      float centerError, float currentYawDeg, long now, long visualUpdatedAt) {
    float boundedError = Math.max(-1.0f, Math.min(1.0f, centerError));
    float bearingDeg = Math.abs(boundedError) * maxBearingDeg;
    startYawDeg = currentYawDeg;
    frozenTargetDeltaDeg = Math.copySign(bearingDeg, boundedError) * yawSign;
    frozenTargetYawDeg = normalizeAngle(startYawDeg + frozenTargetDeltaDeg);
    targetDeltaDeg = frozenTargetDeltaDeg;
    smoothedAlignControl = MIN_ALIGN_CONTROL;
    phaseStartedAt = now;
    lastSettleYawDeg = currentYawDeg;
    lastSettleYawAt = now;
    stableYawSince = now;
    lastVisualRetargetTimestamp = visualUpdatedAt;
    state = State.SETTLING;
  }

  private void startStep(float currentYawDeg, float remainingDeg, long now) {
    startYawDeg = currentYawDeg;
    targetDeltaDeg = remainingDeg;
    smoothedAlignControl = MIN_ALIGN_CONTROL;
    lastAlignYawDeg = currentYawDeg;
    lastAlignYawAt = now;
    filteredAlignYawRateDps = 0.0f;
    phaseStartedAt = now;
    state = State.ALIGNING;
  }

  private Update handledStop(float centerError) {
    return new Update(
        true,
        false,
        false,
        false,
        zeroControl(),
        centerError,
        frozenTargetDeltaDeg,
        targetDeltaDeg,
        0.0f,
        null);
  }

  private Update handledPivot(float centerError, float turnedDeg, boolean mirrorControl) {
    return new Update(
        true,
        false,
        false,
        false,
        pivotForYawDelta(targetDeltaDeg, mirrorControl, smoothedAlignControl),
        centerError,
        frozenTargetDeltaDeg,
        targetDeltaDeg,
        turnedDeg,
        null);
  }

  private static Control pivotForYawDelta(
      float yawDeltaDeg, boolean mirrorControl, float magnitude) {
    Control pivot;
    if (yawDeltaDeg < 0.0f) {
      pivot = new Control(magnitude, 0.0f);
    } else if (yawDeltaDeg > 0.0f) {
      pivot = new Control(0.0f, magnitude);
    } else {
      pivot = zeroControl();
    }
    return mirrorControl ? pivot.mirror() : pivot;
  }

  private static Control zeroControl() {
    return new Control(0.0f, 0.0f);
  }

  private static float shortestAngle(float angleDeg) {
    float angle = angleDeg % 360.0f;
    if (angle >= 180.0f) angle -= 360.0f;
    if (angle < -180.0f) angle += 360.0f;
    return angle;
  }

  private static float normalizeAngle(float angleDeg) {
    return shortestAngle(angleDeg);
  }
}
