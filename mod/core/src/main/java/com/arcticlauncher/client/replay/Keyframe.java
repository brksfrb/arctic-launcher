package com.arcticlauncher.client.replay;

/** A camera path point: where the camera is at a replay time. */
public final class Keyframe {
	public static final String SMOOTH = "smooth";
	public static final String LINEAR = "linear";
	public static final String HOLD = "hold";

	/** Replay time (ms). */
	public int time;
	public double x;
	public double y;
	public double z;
	public float yaw;
	public float pitch;
	public float fov;
	/** How the camera moves from this keyframe to the next: smooth (spline), linear, or hold (fixed shot). */
	public String interp = SMOOTH;

	public Keyframe() {}

	public Keyframe(int time, double[] camera) {
		this(time, camera, SMOOTH);
	}

	public Keyframe(int time, double[] camera, String interp) {
		this.time = time;
		this.x = camera[0];
		this.y = camera[1];
		this.z = camera[2];
		this.yaw = (float) camera[3];
		this.pitch = (float) camera[4];
		this.fov = (float) camera[5];
		this.interp = normalizeInterp(interp);
	}

	public static String normalizeInterp(String value) {
		if (LINEAR.equals(value)) return LINEAR;
		if (HOLD.equals(value)) return HOLD;
		return SMOOTH;
	}

	public Keyframe copy() {
		Keyframe k = new Keyframe();
		k.time = time;
		k.x = x;
		k.y = y;
		k.z = z;
		k.yaw = yaw;
		k.pitch = pitch;
		k.fov = fov;
		k.interp = normalizeInterp(interp);
		return k;
	}
}
