package com.arcticlauncher.client.replay;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CameraPathInterpTest {
	@Test
	void holdKeepsStationaryShotUntilNextKeyframe() {
		Keyframe a = new Keyframe(0, new double[] {10, 64, 20, 90, 15, 70}, Keyframe.HOLD);
		Keyframe b = new Keyframe(2000, new double[] {50, 80, 60, 180, -10, 90}, Keyframe.SMOOTH);
		CameraPath path = new CameraPath(Arrays.asList(a, b));
		double[] mid = path.at(1000);
		assertEquals(10.0, mid[0], 1e-6);
		assertEquals(64.0, mid[1], 1e-6);
		assertEquals(20.0, mid[2], 1e-6);
		assertEquals(90.0, mid[3], 1e-6);
		assertEquals(15.0, mid[4], 1e-6);
		assertEquals(70.0, mid[5], 1e-6);
	}

	@Test
	void linearInterpolatesStraightBetweenKeyframes() {
		Keyframe a = new Keyframe(0, new double[] {0, 10, 0, 0, 0, 70}, Keyframe.LINEAR);
		Keyframe b = new Keyframe(1000, new double[] {10, 20, 30, 90, 30, 90}, Keyframe.LINEAR);
		CameraPath path = new CameraPath(Arrays.asList(a, b));
		double[] mid = path.at(500);
		assertEquals(5.0, mid[0], 1e-6);
		assertEquals(15.0, mid[1], 1e-6);
		assertEquals(15.0, mid[2], 1e-6);
		assertEquals(45.0, mid[3], 1e-6);
		assertEquals(15.0, mid[4], 1e-6);
		assertEquals(80.0, mid[5], 1e-6);
	}
}
