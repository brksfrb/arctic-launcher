//#if MC >= 26.4
// i18n-ignore-file: string comparisons use vanilla F3 fact labels, not translated UI text.
package com.arcticlauncher.mod;

import com.arcticlauncher.client.config.ClientConfig;
import com.arcticlauncher.client.feature.DebugStyle;
import com.arcticlauncher.client.feature.DebugStyle.Group;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.components.debug.DebugGroup;
import net.minecraft.client.gui.components.debug.DebugGroupContents;
import net.minecraft.client.gui.components.debug.DebugGroups;

/** Match structured F3 entries before coloring them. A hidden group must not leave a title or a gap. */
public final class DebugGroupStyle {
	private DebugGroupStyle() {}

	public static DebugGroupContents apply(DebugGroupContents contents, ClientConfig config) {
		if (config == null || !config.debugStyle) return contents;
		DebugGroup group = contents.group();
		Group category = category(group);
		if (category != null && category.hidden(config)) return null;

		List<String> lines = new ArrayList<>();
		if (group == DebugGroups.PRIORITY) {
			// The version and FPS are still free-form lines.
			lines.addAll(DebugStyle.apply(contents.lines(), config));
		} else {
			for (String line : contents.lines()) lines.add(DebugStyle.color(line, config));
		}
		for (var fact : contents.facts()) {
			String label = fact.getFirst();
			Group field = factCategory(group, label);
			if (field == null || !field.hidden(config)) {
				lines.add(DebugStyle.color(label + ": " + fact.getSecond().getString(), config));
			}
		}
		if (lines.isEmpty() && contents.customRenderers().isEmpty()) return null;
		return new DebugGroupContents(group, lines, List.of(), contents.customRenderers());
	}

	private static Group category(DebugGroup group) {
		if (group == DebugGroups.LOOKING_AT_BLOCK || group == DebugGroups.LOOKING_AT_FLUID
				|| group == DebugGroups.LOOKING_AT_ENTITY) return Group.TARGETED_BLOCK;
		if (group == DebugGroups.MEMORY || group == DebugGroups.SYSTEM_SPECS) return Group.SYSTEM;
		if (group == DebugGroups.LIGHT || group == DebugGroups.HEIGHTMAP) return Group.LIGHT;
		if (group == DebugGroups.CHUNK_RENDERING || group == DebugGroups.CHUNK_GENERATION) return Group.CHUNKS;
		if (group == DebugGroups.SPAWN_COUNTS) return Group.ENTITIES_AND_PARTICLES;
		if (group == DebugGroups.HELP) return Group.HELP;
		return null;
	}

	// Mixed groups have independent facts. An unknown label never inherits a preceding fact's filter.
	private static Group factCategory(DebugGroup group, String label) {
		if (group != DebugGroups.POSITION && group != DebugGroups.MISC && group != DebugGroups.PERFORMANCE_IMPACTORS) return null;
		return switch (label) {
			case "XYZ", "Block", "Chunk", "Section-Relative", "Dimension" -> Group.COORDINATES;
			case "Facing" -> Group.FACING;
			case "Biome", "Client Biome", "Server Biome", "Local Difficulty", "Day" -> Group.BIOME_AND_DIFFICULTY;
			case "Light" -> Group.LIGHT;
			case "Entities", "Client Entities", "Server Entities", "Particles" -> Group.ENTITIES_AND_PARTICLES;
			case "Client Chunks", "Server Chunks", "Forced Chunks" -> Group.CHUNKS;
			case "Sound Cache", "Sounds", "Mood" -> Group.SOUNDS;
			case "Server", "Packets" -> Group.SERVER_AND_NETWORK;
			case "GPU Utilization" -> Group.SYSTEM;
			default -> null;
		};
	}
}
//#endif
