package org.openbot.app.robot.objectNav;

/** Calculates robot heading from the horizontal projection of the camera optical axis. */
final class HeadingMath {
  private static final float MIN_HORIZONTAL_COMPONENT_SQUARED = 1.0e-4f;

  private HeadingMath() {}

  /**
   * Returns the camera-axis heading in [-180, 180] degrees. Right turns decrease the angle, which
   * matches the existing {@code GYRO_YAW_SIGN = -1} calibration.
   */
  static float cameraHeadingDeg(float[] rotationMatrix, boolean frontCamera) {
    if (rotationMatrix == null || rotationMatrix.length < 9) {
      throw new IllegalArgumentException("A 3x3 rotation matrix is required.");
    }

    // Android's rotation matrix maps device coordinates to world coordinates. The back camera
    // points along device -Z and the front camera along device +Z.
    float cameraAxisSign = frontCamera ? 1.0f : -1.0f;
    float forwardEast = cameraAxisSign * rotationMatrix[2];
    float forwardNorth = cameraAxisSign * rotationMatrix[5];
    float horizontalSquared = forwardEast * forwardEast + forwardNorth * forwardNorth;
    if (horizontalSquared < MIN_HORIZONTAL_COMPONENT_SQUARED) {
      return Float.NaN;
    }

    return (float) Math.toDegrees(Math.atan2(-forwardEast, forwardNorth));
  }
}
