//#if MC >= 1.14
package com.arcticlauncher.mod;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;

/**
 * TNT Timer: a lit TNT's name tag shows the seconds left on its fuse (the game draws custom names above
 * entities, near enough to read). Only on this client; labels are cleared immediately once a TNT's fuse
 * expires, the entity is removed, it moves out of range, or the feature is switched off.
 */
final class TntLabels {
	private static final double MAX_RANGE_SQ = 48.0 * 48.0;
	private static final int MAX_LABELED = 64;
	/** Entity id -> last label text we applied (also tracks which entities we named so we can clear them). */
	private static final Map<Integer, String> NAMED = new HashMap<Integer, String>();
	/** Cached Component per formatted label text so we don't allocate new Components every tick. */
	private static final Map<String, Component> COMPONENTS = new HashMap<String, Component>();

	private TntLabels() {}

	static void update(boolean on) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) {
			NAMED.clear();
			return;
		}
		if (!on) {
			if (!NAMED.isEmpty()) {
				for (Integer id : NAMED.keySet()) {
					Entity e = mc.level.getEntity(id);
					if (e != null) {
						e.setCustomName(null);
						e.setCustomNameVisible(false);
					}
				}
				NAMED.clear();
			}
			return;
		}
		Entity viewer = mc.player;
		double px = viewer != null ? Compat.x(viewer) : 0.0;
		double py = viewer != null ? Compat.y(viewer) : 0.0;
		double pz = viewer != null ? Compat.z(viewer) : 0.0;
		Map<Integer, String> nextNamed = new HashMap<Integer, String>(Math.min(NAMED.size() + 8, MAX_LABELED * 2));
		int labeled = 0;
		//#if MC >= 1.14
		for (Entity e : mc.level.entitiesForRendering()) {
		//#else
		for (Entity e : mc.level.loadedEntities) {
		//#endif
			if (!(e instanceof net.minecraft.world.entity.item.PrimedTnt)) {
				continue;
			}
			int fuse = ((net.minecraft.world.entity.item.PrimedTnt) e).getFuse();
			boolean removed;
			//#if MC >= 1.17
			removed = e.isRemoved();
			//#else
			removed = e.removed;
			//#endif
			if (removed || fuse <= 0) {
				continue;
			}
			if (viewer != null) {
				double dx = Compat.x(e) - px;
				double dy = Compat.y(e) - py;
				double dz = Compat.z(e) - pz;
				if (dx * dx + dy * dy + dz * dz > MAX_RANGE_SQ) {
					continue;
				}
			}
			int id = e.getId();
			String text = (fuse <= 20 ? "\u00a7c" : "\u00a7e") + (Math.round(fuse / 2.0) / 10.0) + "s";
			String prev = NAMED.remove(id);
			if (!text.equals(prev) || !e.isCustomNameVisible()) {
				Component comp = COMPONENTS.get(text);
				if (comp == null) {
					comp = Compat.literal(text);
					if (COMPONENTS.size() < 256) {
						COMPONENTS.put(text, comp);
					}
				}
				e.setCustomName(comp);
				e.setCustomNameVisible(true);
			}
			nextNamed.put(id, text);
			if (++labeled >= MAX_LABELED) {
				break;
			}
		}
		// Clear any previously named TNT that expired, moved out of range, or fell past the cap.
		if (!NAMED.isEmpty()) {
			for (Integer id : NAMED.keySet()) {
				Entity e = mc.level.getEntity(id);
				if (e != null) {
					e.setCustomName(null);
					e.setCustomNameVisible(false);
				}
			}
			NAMED.clear();
		}
		NAMED.putAll(nextNamed);
	}
}
//#endif
