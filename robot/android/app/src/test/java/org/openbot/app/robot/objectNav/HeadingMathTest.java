package org.openbot.app.robot.objectNav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HeadingMathTest {
  @Test
  public void backCameraFacingNorthHasZeroHeading() {
    float[] rotationMatrix = {
      1.0f, 0.0f, 0.0f,
      0.0f, 0.0f, -1.0f,
      0.0f, 1.0f, 0.0f
    };

    assertEquals(0.0f, HeadingMath.cameraHeadingDeg(rotationMatrix, false), 0.001f);
  }

  @Test
  public void rightTurnDecreasesHeadingForBackCamera() {
    float[] rotationMatrix = {0.0f, 0.0f, -1.0f, -1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f};

    assertEquals(-90.0f, HeadingMath.cameraHeadingDeg(rotationMatrix, false), 0.001f);
  }

  @Test
  public void frontCameraUsesOppositeDeviceAxis() {
    float[] rotationMatrix = {
      1.0f, 0.0f, 0.0f,
      0.0f, 0.0f, -1.0f,
      0.0f, 1.0f, 0.0f
    };

    assertEquals(90.0f, HeadingMath.cameraHeadingDeg(rotationMatrix, true), 0.001f);
  }

  @Test
  public void verticalCameraIsReportedAsInvalid() {
    float[] rotationMatrix = {
      1.0f, 0.0f, 0.0f,
      0.0f, 1.0f, 0.0f,
      0.0f, 0.0f, 1.0f
    };

    assertTrue(Float.isNaN(HeadingMath.cameraHeadingDeg(rotationMatrix, false)));
  }
}
