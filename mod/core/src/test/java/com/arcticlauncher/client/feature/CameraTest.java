package com.arcticlauncher.client.feature;

import com.arcticlauncher.client.CapsLock;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.config.ClientConfig;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

/** Models the loaders' input ordering and shared third-person perspective save slot. */
abstract class CameraTest {
	static final String MAIN = "key.keyboard.g";
	static final String BACK = "key.keyboard.h";
	enum TickOrder { FABRIC, LEGACY }

	final Set<String> keys = new HashSet<>();
	final ClientConfig config = new ClientConfig();
	final Features features;
	int perspective = 2;
	int previousPerspective = -1;
	boolean typing;
	boolean screenOpen;
	boolean dead;
	boolean snaplookWorks = true;
	Object player = new Object();
	Object world = new Object();
	boolean emotePlaying;

	CameraTest() {
		Platform platform = (Platform) Proxy.newProxyInstance(Platform.class.getClassLoader(), new Class<?>[] {Platform.class},
				(proxy, method, args) -> {
					String name = method.getName();
					if (name.equals("hasFeatures") || name.equals("freelookWorks")) return true;
					if (name.equals("snaplookWorks")) return snaplookWorks;
					if (name.equals("isKeyDown")) return keys.contains(args[0]) && !(typing && CapsLock.KEY.equals(args[0]));
					if (name.equals("physicalKeyDown")) return keys.contains(args[0]);
					if (name.equals("position") || name.equals("freelookPosition")) return new double[] {0, 0, 0, 35, -20};
					if (name.equals("noScreen")) return !screenOpen;
					if (name.equals("dead")) return dead;
					if (name.equals("cameraPlayer")) return player;
					if (name.equals("cameraWorld")) return world;
					if (name.equals("cameraPerspective")) return perspective;
					if (name.equals("holdThirdPerson")) {
						if (previousPerspective < 0) {
							previousPerspective = (int) args[0];
						}
						perspective = 1;
					}
					if (name.equals("setThirdPerson")) {
						if ((boolean) args[0]) {
							previousPerspective = perspective;
							perspective = 1;
						} else if (previousPerspective >= 0) {
							perspective = previousPerspective;
							previousPerspective = -1;
						}
					}
					if (method.getReturnType() == boolean.class) return false;
					if (method.getReturnType() == int.class) return 0;
					return null;
				});
		config.snaplookEnabled = true;
		config.snaplookKey = MAIN;
		config.snaplookBackKey = BACK;
		features = new Features(platform, config, () -> emotePlaying);
	}

	void key(String key, boolean down) {
		if (down) keys.add(key);
		else keys.remove(key);
		tick(false);
	}

	void tick(boolean screenOpen) {
		this.screenOpen = screenOpen;
		features.beginCameraTick();
		features.tick(screenOpen);
		features.finishCameraTick(true);
	}

	void tickWithVanillaPerspectiveChange(TickOrder order) {
		features.beginCameraTick();
		if (order == TickOrder.FABRIC) {
			features.tick(false);
		}
		perspective = (perspective + 1) % 3;
		if (order == TickOrder.LEGACY) {
			features.tick(false);
		}
		features.finishCameraTick(true);
	}
}
