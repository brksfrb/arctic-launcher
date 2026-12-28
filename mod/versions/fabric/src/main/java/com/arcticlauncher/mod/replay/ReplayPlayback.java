//#if MC >= 1.13
package com.arcticlauncher.mod.replay;

import com.arcticlauncher.client.replay.Category;
import com.arcticlauncher.client.replay.PacketSorter;
import com.arcticlauncher.client.replay.ReplayBackend;
import com.arcticlauncher.client.replay.ReplayData;
import com.arcticlauncher.client.replay.Replays;
import com.arcticlauncher.client.replay.SelfSample;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
//#if MC >= 1.19
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
//#endif
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.server.RunningOnDifferentThreadException;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
//#if MC >= 1.14
import net.minecraft.world.entity.Pose;
//#endif
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;

import com.arcticlauncher.client.Lang;
/**
 * Plays a replay back on this version: a connection that goes nowhere,
 * fed the recorded packets. You watch as a spectator camera with its own id
 * and name; the recording player gets a body of their own, moved from the
 * recorded samples. Popping-up screens, your old health and teleports are
 * left out.
 */
public final class ReplayPlayback implements ReplayBackend {
	/** The camera's entity id (no server uses it). */
	static final int CAMERA_ID = -1_789_435;
	private static final GameProfile CAMERA = new GameProfile(
			UUID.nameUUIDFromBytes("arctic:replay-camera".getBytes(StandardCharsets.UTF_8)), "Replay"); // i18n-ignore: a game profile name
	/** A new target for the body at most this often (ms of replay): like a server's updates. */
	private static final int BODY_STEP_MS = 50;
	/** Further than this between two samples is a jump, not a move. */
	private static final int BODY_JUMP_MS = 1000;
	private static final int HEAD_STEPS = 3;

	/** The one playback (registered with the core at startup). */
	public static final ReplayPlayback INSTANCE = new ReplayPlayback();

	private Connection connection;
	private EmbeddedChannel channel;
	/** Packets handed to the game on this connection, and the last phase switch among them. */
	private int applied;
	private String lastSwitch = "none";
	/** The last successfully installed playback protocol, independent of a failed listener handover. */
	private Object phase;
	/** The recording player's entity id in this login (-1 until the login). */
	private int selfId = -1;
	/** The first placement after each login or respawn is kept (it puts the camera in the world). */
	private boolean placed;
	private RemotePlayer body;
	private int bodyTime = Integer.MIN_VALUE;
	private boolean bodyHidden;
	private Entity following;
	private boolean firstPerson;
	private boolean seeking;
	private boolean exportSeek;
	private net.minecraft.client.gui.screens.Screen seekScreen;

	@Override
	public int protocol() {
		return ReplayCodec.protocolVersion();
	}

	@Override
	public Classifier classifier(ReplayData data) {
		return ReplayCodec.sorter();
	}

	@Override
	public String start(ReplayData data) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null) {
			ReplayCompat.disconnect(ReplayCompat.message(Lang.t("platform.opening_replay")));
		}
		return connect(mc);
	}

	@Override
	public String restart(ReplayData data) {
		Minecraft mc = Minecraft.getInstance();
		retire();
		// The recorded login replaces the world. A full disconnect also reloads
		// resources, clears queued work and renders a menu in the middle of a seek.
		return connect(mc);
	}

	@Override
	public void beginSeek(boolean exporting) {
		seekScreen = loading() ? null : com.arcticlauncher.mod.Compat.screen();
		exportSeek = exporting;
		seeking = true;
	}

	@Override
	public void endSeek() {
		seeking = false;
		if (!exportSeek && ready() && (loading() || ReplayCompat.messageShowing())) ReplayCompat.setScreen(seekScreen);
		seekScreen = null;
		exportSeek = false;
	}

	/** Suppress only the seek's loading/close transitions, never normal joins or error screens. */
	public boolean suppressSeekScreen(net.minecraft.client.gui.screens.Screen screen) {
		return seeking && !exportSeek && (screen == null || loadingScreen(screen) || ReplayCompat.messageScreen(screen));
	}

	/** Exports keep the terrain-ready screen, but never render halfway through a packet batch. */
	public boolean deferSeekFrame(net.minecraft.client.gui.screens.Screen screen) {
		if (!seeking || !(screen == null || loadingScreen(screen) || ReplayCompat.messageScreen(screen))) return false;
		if (exportSeek) ReplayCompat.setScreen(screen);
		return true;
	}

	private String connect(Minecraft mc) {
		try {
			selfId = -1;
			placed = false;
			body = null;
			bodyTime = Integer.MIN_VALUE;
			following = null;
			ReplayView.fov = 0;
			Connection conn = new Connection(PacketFlow.CLIENTBOUND);
			((ReplayConnection) conn).arctic$markReplay();
			channel = ReplayTransport.open(conn);
			connection = conn;
			ClientHandshakePacketListenerImpl login = ReplayCompat.loginListener(conn);
			phase = ReplayCodec.loginProtocol();
			applied = 0;
			lastSwitch = "none";
			ReplayCompat.startLogin(conn, login);
			return null;
		} catch (RuntimeException e) {
			return Lang.t("platform.couldnt_start_the_replay") + e;
		}
	}

	/** The old connection goes quietly (its closing mustn't end the replay). */
	private void retire() {
		if (connection != null) {
			((ReplayConnection) connection).arctic$retire();
		}
		if (channel != null) {
			channel.finishAndReleaseAll();
		}
	}

	@Override
	@SuppressWarnings({"unchecked", "rawtypes"})
	public void apply(ByteBuffer bytes, boolean jumping) {
		if (connection == null) {
			return;
		}
		drainOutgoing();
		Object protocol = phase;
		Packet<?> packet;
		try {
			packet = ReplayCodec.decode(protocol, bytes);
		} catch (RuntimeException e) {
			throw new IllegalStateException("replay decode " + ReplayCodec.context(protocol, bytes), e);
		}
		String name = ReplayCodec.name(packet);
		try {
			ReplayCodec.beforeHandle(channel, packet);
		} catch (RuntimeException e) {
			throw new ReplayBackend.ProtocolFailure("Replay protocol barrier failed (" + ReplayCodec.context(protocol, bytes) + ")", e); // i18n-ignore: internal log/exception text, never shown
		}
		if (skipped(name, jumping)) {
			return;
		}
		packet = rewrite(packet, name);
		if (packet == null) {
			return;
		}
		PacketListener listener = connection.getPacketListener();
		if (listener == null) {
			throw new ReplayBackend.ProtocolFailure("Replay has no packet listener (" + ReplayCodec.context(protocol, bytes) + ")", null); // i18n-ignore: internal log/exception text, never shown
		}
		String context = ReplayCodec.context(protocol, bytes);
		if (!deliver(packet, name, listener, context)) return;
		phase = ReplayCodec.afterHandle(protocol, packet, ((ReplayConnection) connection).arctic$inbound());
		applied++;
		if (ReplayCodec.changesPhase(name)) lastSwitch = name + " after " + applied + " packets, now " + ReplayCodec.phaseName(phase);
	}

	/** Packets playback never feeds to a handler (bundle delimiters; transient ones while jumping). */
	static boolean skipped(String name, boolean jumping) {
		return PacketSorter.dropped(name) || (jumping && PacketSorter.category(name) == Category.TRANSIENT);
	}

	/**
	 * Hand one packet to the game's handler. False: the game queued it for its own thread, so the
	 * caller must not advance the phase. A ProtocolFailure passes through unwrapped (the viewer
	 * closes the replay on it); other handler exceptions are wrapped with the packet context.
	 */
	static boolean deliver(Packet<?> packet, String name, PacketListener listener, String context) {
		try {
			handleGuarded(packet, listener, context);
			return true;
		} catch (ReplayBackend.ProtocolFailure e) {
			throw e;
		} catch (RunningOnDifferentThreadException e) {
			// Queued for the game thread by the game itself, except a handover: feeding the
			// next phase before that handler runs would lose it.
			if (!ReplayCodec.changesPhase(name)) return false;
			throw new ReplayBackend.ProtocolFailure("Replay packet handler left the game thread (" + context + ")", e); // i18n-ignore: internal log/exception text, never shown
		} catch (RuntimeException e) {
			if (ReplayCodec.changesPhase(name)) {
				throw new ReplayBackend.ProtocolFailure("Replay protocol handover failed (" + context + "): " + e, e); // i18n-ignore: internal log/exception text, never shown
			}
			throw new IllegalStateException("replay handler " + context + " " + name, e);
		}
	}

	/**
	 * Run the game's handler, turning the Errors vanilla uses for "this packet must never get
	 * here" (AssertionError, e.g. a bundle delimiter that skipped the pipeline; LinkageError from
	 * a mod clashing with a handler) into a ProtocolFailure, so the replay closes with a message
	 * rather than crashing the game. OutOfMemoryError and other VirtualMachineErrors pass through.
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	static void handleGuarded(Packet<?> packet, PacketListener listener, String context) {
		try {
			((Packet) packet).handle(listener);
		} catch (AssertionError | LinkageError e) {
			throw new ReplayBackend.ProtocolFailure("Replay packet " + ReplayCodec.name(packet) + " cannot be handled (" + context + "): " + e, e); // i18n-ignore: internal log/exception text, never shown
		}
	}

	@Override
	public String diagnostics() {
		return "phase=" + ReplayCodec.phaseName(phase) + " lastSwitch=" + lastSwitch + " applied=" + applied;
	}

	/** Whatever the game "sent" to the replay: nobody's listening. */
	private void drainOutgoing() {
		if (channel != null) {
			channel.releaseOutbound();
		}
	}

	/** Change or leave out a packet so it suits a spectator watching (null: leave out). */
	private Packet<?> rewrite(Packet<?> packet, String name) {
		switch (name) {
			case "login_finished":
			case "game_profile":
				return ReplayCompat.loginFinished(packet, CAMERA);
			case "login": {
				ClientboundLoginPacket p = (ClientboundLoginPacket) packet;
				// Login otherwise reuses the old camera, including its world and connection.
				if (seeking) Minecraft.getInstance().player = null;
				selfId = ReplayCompat.playerId(p);
				placed = false;
				return ReplayCompat.login(p, CAMERA_ID);
			}
			case "respawn":
				placed = false;
				// Same-dimension respawns keep the client world, so the old stand-in would otherwise
				// keep its death animation and metadata even after the real player is alive again.
				if (body != null) hideBody((ClientLevel) ReplayCompat.level(body));
				body = null;
				return ReplayCompat.respawn((ClientboundRespawnPacket) packet);
			case "player_position":
				if (placed) {
					return null;
				}
				placed = true;
				return packet;
			case "game_event": {
				//#if MC >= 1.16
				ClientboundGameEventPacket.Type type = ((ClientboundGameEventPacket) packet).getEvent();
				boolean bad = type == ClientboundGameEventPacket.CHANGE_GAME_MODE || type == ClientboundGameEventPacket.WIN_GAME
						|| type == ClientboundGameEventPacket.DEMO_EVENT;
				//#else
				// 1.15: events are numbers (3 game mode, 4 the credits, 5 the demo screen).
				int type = ((ClientboundGameEventPacket) packet).getEvent();
				boolean bad = type == 3 || type == 4 || type == 5;
				//#endif
				return bad ? null : packet;
			}
			//#if MC >= 1.19
			case "player_chat":
				ReplayCompat.systemChat(ReplayCompat.chatText((ClientboundPlayerChatPacket) packet));
				return null;
			//#endif
			case "add_entity":
				return ((ClientboundAddEntityPacket) packet).getId() == selfId ? null : packet;
			//#if MC < 1.20.2
			case "add_player":
				return ((net.minecraft.network.protocol.game.ClientboundAddPlayerPacket) packet).getEntityId() == selfId ? null : packet;
			//#endif
			default:
				return packet;
		}
	}

	@Override
	public boolean ready() {
		Minecraft mc = Minecraft.getInstance();
		return selfId != -1 && connection != null && mc.level != null && mc.player != null
				&& mc.getConnection() == connection.getPacketListener();
	}

	@Override
	public boolean loading() {
		return loadingScreen(com.arcticlauncher.mod.Compat.screen()) || hasOverlay();
	}

	private static boolean hasOverlay() {
		//#if MC >= 26.2
		Minecraft mc = Minecraft.getInstance();
		return mc.gui != null && mc.gui.overlay() != null;
		//#elif MC >= 1.14
		return Minecraft.getInstance().getOverlay() != null;
		//#else
		return false;
		//#endif
	}

	private static boolean loadingScreen(net.minecraft.client.gui.screens.Screen s) {
		//#if MC >= 1.21.9
		return s instanceof net.minecraft.client.gui.screens.LevelLoadingScreen;
		//#elif MC >= 1.14
		return s instanceof net.minecraft.client.gui.screens.LevelLoadingScreen
				|| s instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen;
		//#else
		return s instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen;
		//#endif
	}

	@Override
	public void stop() {
		Minecraft mc = Minecraft.getInstance();
		seeking = false;
		seekScreen = null;
		retire();
		connection = null;
		channel = null;
		ReplayView.fov = 0;
		cleanView(false);
		ReplayCompat.disconnect(new TitleScreen());
	}

	// ---- The recording player's body -------------------------------------------------

	@Override
	public void showSelf(SelfSample s, boolean swing, UUID uuid, String name, boolean firstPerson) {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		LocalPlayer camera = mc.player;
		this.firstPerson = firstPerson;
		if (s == null || level == null || camera == null || selfId == -1) {
			return;
		}
		ReplayCompat.selectSlot(com.arcticlauncher.mod.Compat.inventory(camera), s.slot);
		if (firstPerson) {
			hideBody(level);
			camera.setHealth(Math.max(1, s.health));
			camera.deathTime = 0;
			camera.getFoodData().setFoodLevel(s.food);
			if (swing) {
				ReplayCompat.swing(camera);
			}
			return;
		}
		if (body == null || ReplayCompat.level(body) != level || com.arcticlauncher.mod.Compat.removed(body) || bodyHidden) {
			GameProfile profile = new GameProfile(uuid != null ? uuid : UUID.randomUUID(), name != null ? name : "Player"); // i18n-ignore: a game profile name
			//#if MC >= 1.19 && MC < 1.19.3
			body = new RemotePlayer(level, profile, null);
			//#else
			body = new RemotePlayer(level, profile);
			//#endif
			body.setId(selfId);
			ReplayCompat.snap(body, s.x, s.y, s.z, s.yaw, s.pitch);
			body.setYHeadRot(s.headYaw);
			body.yBodyRot = s.bodyYaw;
			ReplayCompat.addEntity(level, body);
			bodyTime = s.time;
			bodyHidden = false;
		}
		if (Math.abs(s.time - bodyTime) > BODY_JUMP_MS) {
			ReplayCompat.snap(body, s.x, s.y, s.z, s.yaw, s.pitch);
			com.arcticlauncher.mod.Compat.settle(body);
			body.setYHeadRot(s.headYaw);
			bodyTime = s.time;
		} else if (s.time - bodyTime >= BODY_STEP_MS) {
			ReplayCompat.glide(body, s.x, s.y, s.z, s.yaw, s.pitch);
			//#if MC >= 26.4
			body.lerpHeadTo(s.headYaw);
			//#else
			body.lerpHeadTo(s.headYaw, HEAD_STEPS);
			//#endif
			bodyTime = s.time;
		}
		pose(body, s);
		body.setHealth(Math.max(0, s.health));
		if (s.health > 0) body.deathTime = 0;
		equip(body, camera, s.slot);
		if (swing) {
			ReplayCompat.swing(body);
		}
	}

	private void hideBody(ClientLevel level) {
		if (body != null && !bodyHidden) {
			//#if MC >= 1.17
			level.removeEntity(body.getId(), Entity.RemovalReason.DISCARDED);
			//#else
			level.removeEntity(body.getId());
			//#endif
			bodyHidden = true;
		}
	}

	private static void pose(RemotePlayer body, SelfSample s) {
		boolean sneaking = s.has(SelfSample.SNEAKING);
		boolean swimming = s.has(SelfSample.SWIMMING);
		boolean gliding = s.has(SelfSample.FLYING_ELYTRA);
		body.setShiftKeyDown(sneaking);
		body.setSprinting(s.has(SelfSample.SPRINTING));
		body.setSwimming(swimming);
		//#if MC >= 1.16
		body.setPose(gliding ? Pose.FALL_FLYING : swimming ? Pose.SWIMMING : sneaking ? Pose.CROUCHING : Pose.STANDING);
		//#endif
	}

	/** What the recording player held and wore: the camera carries their inventory (recorded). */
	private static void equip(RemotePlayer body, LocalPlayer camera, int slot) {
		set(body, EquipmentSlot.MAINHAND, com.arcticlauncher.mod.Compat.inventory(camera).getItem(slot));
		set(body, EquipmentSlot.OFFHAND, camera.getItemBySlot(EquipmentSlot.OFFHAND));
		set(body, EquipmentSlot.HEAD, camera.getItemBySlot(EquipmentSlot.HEAD));
		set(body, EquipmentSlot.CHEST, camera.getItemBySlot(EquipmentSlot.CHEST));
		set(body, EquipmentSlot.LEGS, camera.getItemBySlot(EquipmentSlot.LEGS));
		set(body, EquipmentSlot.FEET, camera.getItemBySlot(EquipmentSlot.FEET));
	}

	private static void set(RemotePlayer body, EquipmentSlot slot, ItemStack stack) {
		if (!ItemStack.matches(body.getItemBySlot(slot), stack)) {
			body.setItemSlot(slot, stack.copy());
		}
	}

	// ---- The camera ------------------------------------------------------------

	@Override
	public void camera(double x, double y, double z, float yaw, float pitch, float fov, boolean firstPerson) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (p == null || mc.gameMode == null) {
			return;
		}
		GameType mode = firstPerson ? GameType.SURVIVAL : GameType.SPECTATOR;
		if (mc.gameMode.getPlayerMode() != mode) {
			mc.gameMode.setLocalMode(mode);
		}
		ReplayView.fov = fov;
		if (following != null) {
			if (com.arcticlauncher.mod.Compat.removed(following) || ReplayCompat.level(following) != mc.level) {
				follow(-1);
			} else {
				return;
			}
		}
		if (!Float.isNaN(yaw)) {
			com.arcticlauncher.mod.Compat.setYRot(p, yaw);
			com.arcticlauncher.mod.Compat.setXRot(p, pitch);
			p.setYHeadRot(yaw);
			p.yBodyRot = yaw;
		}
		p.setPos(x, y - p.getEyeHeight(), z);
		com.arcticlauncher.mod.Compat.settle(p);
		//#if MC >= 1.14
		p.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
		//#else
		p.lerpMotion(0, 0, 0);
		//#endif
	}

	@Override
	public float[] look() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p == null ? new float[] {0, 0} : new float[] {com.arcticlauncher.mod.Compat.yRot(p), com.arcticlauncher.mod.Compat.xRot(p)};
	}

	@Override
	public void follow(int entityId) {
		Minecraft mc = Minecraft.getInstance();
		Entity target = entityId < 0 || mc.level == null ? null : mc.level.getEntity(entityId);
		following = target;
		mc.setCameraEntity(target != null ? target : mc.player);
	}

	@Override
	public List<Object[]> followable() {
		Minecraft mc = Minecraft.getInstance();
		List<Object[]> out = new ArrayList<Object[]>();
		if (mc.level == null) {
			return out;
		}
		//#if MC >= 1.14
		for (AbstractClientPlayer p : mc.level.players()) {
		//#else
		for (net.minecraft.world.entity.player.Player other : mc.level.playerEntities) {
			if (!(other instanceof AbstractClientPlayer)) {
				continue;
			}
			AbstractClientPlayer p = (AbstractClientPlayer) other;
		//#endif
			if (p != mc.player) {
				out.add(new Object[] {p.getId(), ReplayCompat.name(p.getGameProfile()),
						com.arcticlauncher.mod.Compat.x(p), com.arcticlauncher.mod.Compat.y(p), com.arcticlauncher.mod.Compat.z(p)});
			}
		}
		return out;
	}

	@Override
	public void cleanView(boolean clean) {
		ReplayCompat.setHudHidden(clean);
	}

	@Override
	public void capture(FrameSink sink) {
		ReplayFrames.capture(sink);
	}
	@Override
	public void captureLive(FrameSink sink, int height) {
		//#if MC < 1.21.5
		com.mojang.blaze3d.pipeline.RenderTarget target = ReplayCompat.mainTarget();
		if (LiveFrames.capture(target.width, target.height, height, sink)) return;
		//#endif
		ReplayFrames.capture(sink);
	}

	@Override
	public java.io.InputStream audioResource(String resource) throws java.io.IOException {
		String[] parts = resource.split(":", 2);
		net.minecraft.resources.Identifier id = com.arcticlauncher.mod.Compat.id(parts.length == 2 ? parts[0] : "minecraft", parts[parts.length - 1]);
		//#if MC >= 1.19
		return Minecraft.getInstance().getResourceManager().open(id);
		//#else
		return Minecraft.getInstance().getResourceManager().getResource(id).getInputStream();
		//#endif
	}

	@Override
	public String exportBlocked() {
		//#if MC < 26.3
		// Frames are read back with OpenGL, which VulkanMod doesn't draw with.
		if (com.arcticlauncher.mod.VulkanCompat.ACTIVE) {
			return Lang.t("platform.videos_cant_be_made_while_vulkanmod_draws");
		}
		//#endif
		return null;
	}

	/** This replay's connection closed by itself (not by jumping or leaving). */
	public void closed(Connection c) {
		if (c == connection) {
			connection = null;
			Replays.connectionClosed();
		}
	}

	private boolean appliedServerPacks;

	@Override
	public void applyServerPacks(java.util.List<com.arcticlauncher.client.replay.ReplayMeta.ServerPack> packs) {
		if (packs == null || packs.isEmpty()) return;
		//#if MC >= 1.20.3
		try {
			net.minecraft.client.resources.server.DownloadedPackSource src = Minecraft.getInstance().getDownloadedPackSource();
			src.allowServerPacks();
			for (com.arcticlauncher.client.replay.ReplayMeta.ServerPack pack : packs) {
				if (pack == null || pack.url == null || (!pack.url.startsWith("http://") && !pack.url.startsWith("https://"))) continue;
				java.util.UUID id;
				try {
					id = pack.id != null && !pack.id.isEmpty() ? java.util.UUID.fromString(pack.id)
							: java.util.UUID.nameUUIDFromBytes(pack.url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				} catch (IllegalArgumentException e) {
					id = java.util.UUID.nameUUIDFromBytes(pack.url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				}
				src.pushPack(id, new java.net.URL(pack.url), pack.hash == null ? "" : pack.hash);
				appliedServerPacks = true;
			}
		} catch (Exception ignored) {}
		//#elif MC >= 1.19.3
		try {
			com.arcticlauncher.client.replay.ReplayMeta.ServerPack last = packs.get(packs.size() - 1);
			if (last != null && last.url != null && (last.url.startsWith("http://") || last.url.startsWith("https://"))) {
				Minecraft.getInstance().getDownloadedPackSource().downloadAndSelectResourcePack(
						new java.net.URL(last.url), last.hash == null ? "" : last.hash, true);
				appliedServerPacks = true;
			}
		} catch (Exception ignored) {}
		//#elif MC >= 1.19
		try {
			com.arcticlauncher.client.replay.ReplayMeta.ServerPack last = packs.get(packs.size() - 1);
			if (last != null && last.url != null && (last.url.startsWith("http://") || last.url.startsWith("https://"))) {
				Minecraft.getInstance().getClientPackSource().downloadAndSelectResourcePack(
						new java.net.URL(last.url), last.hash == null ? "" : last.hash, true);
				appliedServerPacks = true;
			}
		} catch (Exception ignored) {}
		//#elif MC >= 1.17
		try {
			com.arcticlauncher.client.replay.ReplayMeta.ServerPack last = packs.get(packs.size() - 1);
			if (last != null && last.url != null && (last.url.startsWith("http://") || last.url.startsWith("https://"))) {
				Minecraft.getInstance().getClientPackSource().downloadAndSelectResourcePack(
						last.url, last.hash == null ? "" : last.hash, true);
				appliedServerPacks = true;
			}
		} catch (Exception ignored) {}
		//#elif MC >= 1.14
		try {
			com.arcticlauncher.client.replay.ReplayMeta.ServerPack last = packs.get(packs.size() - 1);
			if (last != null && last.url != null && (last.url.startsWith("http://") || last.url.startsWith("https://"))) {
				Minecraft.getInstance().getClientPackSource().downloadAndSelectResourcePack(
						last.url, last.hash == null ? "" : last.hash);
				appliedServerPacks = true;
			}
		} catch (Exception ignored) {}
		//#endif
	}

	@Override
	public void clearServerPacks() {
		if (!appliedServerPacks) return;
		appliedServerPacks = false;
		//#if MC >= 1.20.3
		try { Minecraft.getInstance().getDownloadedPackSource().popAll(); } catch (Exception ignored) {}
		//#elif MC >= 1.19.3
		try { Minecraft.getInstance().getDownloadedPackSource().clearServerPack(); } catch (Exception ignored) {}
		//#elif MC >= 1.14
		try { Minecraft.getInstance().getClientPackSource().clearServerPack(); } catch (Exception ignored) {}
		//#endif
	}
}
//#endif
