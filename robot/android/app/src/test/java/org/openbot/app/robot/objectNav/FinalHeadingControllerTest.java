package org.openbot.app.robot.objectNav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FinalHeadingControllerTest {
  private static final float YAW_SIGN = 1.0f;
  private static final float MAX_BEARING_DEG = 30.0f;

  @Test
  public void startsOnGoalAndSettlesBeforeTurning() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);

    FinalHeadingController.Update start = controller.update(true, 0.09f, 10.0f, 1000L, false);

    assertTrue(start.isHandled());
    assertTrue(start.isStarted());
    assertEquals(2.7f, start.getTargetDeltaDeg(), 0.001f);
    assertEquals(0.0f, start.getControl().getLeft(), 0.0f);
    assertEquals(0.0f, start.getControl().getRight(), 0.0f);

    FinalHeadingController.Update settling = controller.update(true, 0.09f, 10.0f, 1100L, false);

    assertTrue(settling.isHandled());
    assertFalse(settling.isStarted());
    assertEquals(0.0f, settling.getControl().getRight(), 0.0f);
  }

  @Test
  public void turnsInFrozenDirectionUntilDeadbandIsReached() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);

    FinalHeadingController.Update turning = controller.update(true, 0.09f, 10.0f, 1300L, false);

    assertTrue(turning.isHandled());
    assertEquals(0.0f, turning.getControl().getLeft(), 0.0f);
    assertEquals(FinalHeadingController.MIN_ALIGN_CONTROL, turning.getControl().getRight(), 0.0f);

    FinalHeadingController.Update finished = controller.update(true, 0.09f, 12.0f, 1450L, false);

    assertTrue(finished.isFinished());
    assertEquals(FinalHeadingController.FinishReason.ALIGNED, finished.getFinishReason());
    assertEquals(0.0f, finished.getControl().getRight(), 0.0f);
  }

  @Test
  public void wrongDirectionStopsInsteadOfPulsing() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);
    controller.update(true, 0.09f, 10.0f, 1300L, false);

    FinalHeadingController.Update jitter = controller.update(true, 0.09f, 10.5f, 1400L, false);
    assertFalse(jitter.isFinished());

    FinalHeadingController.Update finished = controller.update(true, 0.09f, 6.0f, 1650L, false);

    assertTrue(finished.isFinished());
    assertEquals(FinalHeadingController.FinishReason.WRONG_DIRECTION, finished.getFinishReason());
    assertEquals(0.0f, finished.getControl().getLeft(), 0.0f);
    assertEquals(0.0f, finished.getControl().getRight(), 0.0f);
  }

  @Test
  public void excessiveSameDirectionOvershootStops() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);
    controller.update(true, 0.09f, 10.0f, 1300L, false);

    FinalHeadingController.Update finished = controller.update(true, 0.09f, 18.0f, 1500L, false);

    assertTrue(finished.isFinished());
    assertEquals(FinalHeadingController.FinishReason.OVERSHOOT, finished.getFinishReason());
    assertEquals(0.0f, finished.getControl().getLeft(), 0.0f);
    assertEquals(0.0f, finished.getControl().getRight(), 0.0f);
  }

  @Test
  public void stopsBeforeFinalSixDegreesAndCoastsIntoDeadband() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.20f, 10.0f, 1000L, false);
    controller.update(true, 0.20f, 10.0f, 1300L, false);

    FinalHeadingController.Update coast = controller.update(true, 0.20f, 14.0f, 1450L, false);

    assertTrue(coast.isFinished());
    assertEquals(FinalHeadingController.FinishReason.COAST_STOP, coast.getFinishReason());
    assertEquals(0.0f, coast.getControl().getLeft(), 0.0f);
    assertEquals(0.0f, coast.getControl().getRight(), 0.0f);
  }

  @Test
  public void stableHoldCanRetargetWhenVisualCenterIsStillFarOff() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.20f, 10.0f, 1000L, 1000L, false);
    controller.update(true, 0.20f, 10.0f, 1300L, 1300L, false);
    controller.update(true, 0.20f, 16.0f, 1450L, 1400L, false);

    FinalHeadingController.Update staleVisual =
        controller.update(true, 0.20f, 16.0f, 1550L, 1400L, false);
    assertFalse(staleVisual.isStarted());

    FinalHeadingController.Update retarget =
        controller.update(true, 0.20f, 16.0f, 1600L, 1600L, false);
    assertTrue(retarget.isStarted());
    assertEquals(FinalHeadingController.State.SETTLING, controller.getState());
  }

  @Test
  public void settlingWaitsForYawToStopAndRecalculatesRemainingAngle() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);
    controller.update(true, 0.09f, 12.0f, 1100L, false);
    controller.update(true, 0.09f, 14.0f, 1300L, false);

    FinalHeadingController.Update unstable = controller.update(true, 0.09f, 14.0f, 1400L, false);
    assertFalse(unstable.isFinished());
    assertEquals(0.0f, unstable.getControl().getRight(), 0.0f);

    FinalHeadingController.Update stable = controller.update(true, 0.09f, 14.0f, 1600L, false);
    assertEquals(FinalHeadingController.State.HOLDING, controller.getState());
    assertEquals(0.0f, stable.getControl().getRight(), 0.0f);
  }

  @Test
  public void timeoutStopsTheCorrection() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);
    controller.update(true, 0.09f, 10.0f, 1300L, false);

    FinalHeadingController.Update finished = controller.update(true, 0.09f, 10.1f, 2400L, false);

    assertTrue(finished.isFinished());
    assertEquals(FinalHeadingController.FinishReason.TIMEOUT, finished.getFinishReason());
  }

  @Test
  public void largeErrorUsesOneContinuousFrozenCorrection() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    FinalHeadingController.Update start = controller.update(true, 0.20f, 0.0f, 1000L, false);

    assertEquals(6.0f, start.getFrozenTargetDeltaDeg(), 0.001f);
    assertEquals(6.0f, start.getTargetDeltaDeg(), 0.001f);

    FinalHeadingController.Update firstStep = controller.update(true, -0.05f, 0.0f, 1300L, false);
    assertEquals(FinalHeadingController.MIN_ALIGN_CONTROL, firstStep.getControl().getRight(), 0.0f);

    FinalHeadingController.Update halfway = controller.update(true, -0.05f, -3.0f, 1450L, false);
    assertFalse(halfway.isFinished());
    assertTrue(halfway.getControl().getRight() > FinalHeadingController.MIN_ALIGN_CONTROL);

    FinalHeadingController.Update done = controller.update(true, 0.15f, 6.0f, 1750L, false);
    assertTrue(done.isFinished());
    assertEquals(FinalHeadingController.FinishReason.ALIGNED, done.getFinishReason());
  }

  @Test
  public void detectionJitterDoesNotRewriteFrozenTarget() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);

    FinalHeadingController.Update turning = controller.update(true, -0.03f, 10.0f, 1300L, false);

    assertEquals(2.7f, turning.getFrozenTargetDeltaDeg(), 0.001f);
    assertEquals(FinalHeadingController.MIN_ALIGN_CONTROL, turning.getControl().getRight(), 0.0f);
  }

  @Test
  public void mirrorControlSwapsTheWheels() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, true);

    FinalHeadingController.Update turning = controller.update(true, 0.09f, 10.0f, 1300L, true);

    assertEquals(FinalHeadingController.MIN_ALIGN_CONTROL, turning.getControl().getLeft(), 0.0f);
    assertEquals(0.0f, turning.getControl().getRight(), 0.0f);
  }

  @Test
  public void holdingCorrectsLargeDriftButStaysStoppedInsideDeadband() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);
    controller.update(true, 0.09f, 10.0f, 1300L, false);
    controller.update(true, 0.09f, 12.0f, 1450L, false);

    FinalHeadingController.Update stable = controller.update(true, 0.09f, 12.4f, 1550L, false);
    assertFalse(stable.isStarted());
    assertEquals(0.0f, stable.getControl().getRight(), 0.0f);

    FinalHeadingController.Update drift = controller.update(true, 0.09f, 9.5f, 1700L, false);
    assertFalse(drift.isStarted());
    controller.update(true, 0.09f, 9.5f, 1800L, false);
    controller.update(true, 0.09f, 9.5f, 1900L, false);

    FinalHeadingController.Update correcting = controller.update(true, 0.09f, 9.5f, 1960L, false);
    assertTrue(correcting.isStarted());
    assertTrue(correcting.isHoldCorrection());
    assertEquals(
        FinalHeadingController.MIN_ALIGN_CONTROL, correcting.getControl().getRight(), 0.0f);
  }

  @Test
  public void losingAndRegainingGoalStartsANewEpisode() {
    FinalHeadingController controller = new FinalHeadingController(YAW_SIGN, MAX_BEARING_DEG);
    controller.update(true, 0.09f, 10.0f, 1000L, false);

    FinalHeadingController.Update lost = controller.update(false, 0.25f, 10.0f, 1100L, false);
    assertFalse(lost.isHandled());
    assertEquals(FinalHeadingController.State.IDLE, controller.getState());

    FinalHeadingController.Update restarted = controller.update(true, 0.08f, 20.0f, 1200L, false);
    assertTrue(restarted.isStarted());
  }
}
