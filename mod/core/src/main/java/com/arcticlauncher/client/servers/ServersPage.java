package com.arcticlauncher.client.servers;

import com.arcticlauncher.client.ArcticClient;
import com.arcticlauncher.client.Keys;
import com.arcticlauncher.client.Platform;
import com.arcticlauncher.client.gfx.Draw;
import com.arcticlauncher.client.gfx.Gfx;
import com.arcticlauncher.client.style.Skin;
import com.arcticlauncher.client.style.Style;
import com.arcticlauncher.client.ui.Button;
import com.arcticlauncher.client.ui.Hints;
import com.arcticlauncher.client.ui.Page;
import com.arcticlauncher.client.ui.TextField;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.arcticlauncher.client.Lang;
/**
 * Arctic's multiplayer list, in place of the game's: your servers with their icons, messages
 * and pings; pick one up and drag it to reorder (the others make room as it moves); LAN worlds
 * below. Add, edit, delete and direct connect work as in the game, in the same servers.dat.
 * The Discover tab lists Arctic's public servers (the launcher's list), to join or add.
 */
public final class ServersPage extends Page {
	private static final int LIST_W = 340;
	private static final int ROW_H = 36;
	private static final int ROW_GAP = 3;
	private static final int ICON = 32;
	private static final int TOP = 34;
	private static final int BUTTONS_H = 52;
	private static final int BUTTON_H = 20;
	private static final int GAP = 4;
	private static final int FORM_PADDING = 10;
	private static final int FORM_MARGIN = 6;
	private static final int FORM_TITLE_H = 14;
	private static final int COPY_W = 44;
	private static final int ADD_TO_LIST_W = 120;
	private static final int MIN_ADDRESS_W = 96;
	/** Pixels the mouse moves before a press becomes a drag. */
	private static final int DRAG_START = 4;
	private static final long DOUBLE_CLICK_NS = 350_000_000L;
	/** How fast rows slide into their places (per second, a share of the way). */
	private static final float SLIDE = 18f;
	/** While dragging near the list's top or bottom edge, it scrolls this fast (pixels per second). */
	private static final float EDGE_SCROLL = 240f;
	private static final int EDGE = 18;

	private enum Mode { LIST, ADD, EDIT, DIRECT }

	private final Platform platform = ArcticClient.platform();
	private final Servers servers;
	private final Runnable vanillaList;
	private final LanScan lan = new LanScan();
	private List<Servers.Entry> entries;
	/** Where each row is drawn now (it slides toward its place), by entry. */
	private final Map<Servers.Entry, Float> shownAt = new HashMap<Servers.Entry, Float>();
	private int selected = -1;
	/** The selected LAN world (its address), when one is. */
	private String selectedLan;
	private float scroll;
	private Mode mode = Mode.LIST;
	private TextField nameField;
	private TextField addressField;
	private int formX;
	private int formY;
	private int formWidth;
	private int formHeight;
	private int formTitleY;

	// The row being pressed or dragged.
	private int pressed = -1;
	private double pressX;
	private double pressY;
	private double grabDy;
	private boolean dragging;
	private double mouseY;
	private long lastClickAt;
	private int lastClickRow = -1;
	private long lastFrame;
	/** On the Discover tab: Arctic's public servers (null while loading). */
	private boolean discover;
	private volatile List<Servers.Entry> publicList;
	/** The list in the server's own new random order, and each server's players as listed (-1: not answering). */
	private volatile List<Servers.Entry> publicRandom;
	private final java.util.Map<String, Integer> publicPlayers = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
	/** How Discover is ordered (see {@link #SORTS}); random is the point of it and the default. */
	private int sort;
	private static final String[] SORTS = {"servers.sort.random", "servers.sort.most_players", "servers.sort.fewest_players", "servers.sort.name"};
	private volatile String publicError;
	private int selectedPublic = -1;
	/** Height of the abuse note under the Discover list, set while it's drawn. */
	private int discoverNoteH;
	private static final String ABUSE_LINE = "servers.see_a_misleading_listing_or_own_this_server";

	public ServersPage() {
		this(null);
	}

	/** The original multiplayer screen stays available with every mod's controls. */
	public ServersPage(Runnable vanillaList) {
		this.vanillaList = vanillaList;
		servers = new Servers(platform, platform.configDir().getAbsoluteFile().getParentFile());
		entries = servers.load();
		servers.pingStale(entries);
		lan.start();
	}


	private static String tr(String key, String english) {
		return ArcticClient.platform().translate(key, english);
	}

	/** Buttons look like the rest of the Arctic menu's. */
	private static Button button(String label, Runnable action) {
		return new Button(label, action).menuStyle();
	}

	@Override
	public boolean ownBackground() {
		return !platform.inWorld();
	}

	@Override
	public void removed() {
		lan.stop();
		super.removed();
	}

	private int listLeft() {
		return width / 2 - LIST_W / 2;
	}

	private int listTop() {
		return TOP;
	}

	private int listBottom() {
		return height - BUTTONS_H - 6;
	}

	@Override
	protected void build() {
		if (mode != Mode.LIST) {
			buildForm();
			return;
		}
		int tab = Math.min(96, (width - (vanillaList == null ? 20 : 122) - GAP) / 2);
		int tabsLeft = (width - tab * 2 - GAP) / 2;
		if (vanillaList != null) {
			tabsLeft = Math.max(118, tabsLeft);
			add(button(Lang.t("servers.vanilla_server_list"), vanillaList)).bounds(4, 8, 110, 18);
		}
		add(button(Lang.t("servers.my_servers"), () -> tab(false)).selected(!discover)).bounds(tabsLeft, 8, tab, 18);
		add(button(Lang.t("servers.discover"), () -> tab(true)).selected(discover)).bounds(tabsLeft + tab + GAP, 8, tab, 18);
		if (discover) {
			buildDiscover();
			return;
		}
		int bw = (LIST_W - GAP * 2) / 3;
		int left = listLeft();
		int y = height - BUTTONS_H;
		boolean any = selected >= 0 || selectedLan != null;
		add(button(tr("selectServer.select", Lang.t("servers.join_server")), this::joinSelected).primary().enabled(any)).bounds(left, y, bw, BUTTON_H);
		add(button(tr("selectServer.direct", Lang.t("servers.direct_connection")), () -> open(Mode.DIRECT))).bounds(left + bw + GAP, y, bw, BUTTON_H);
		add(button(tr("selectServer.add", Lang.t("servers.add_server")), () -> open(Mode.ADD))).bounds(left + (bw + GAP) * 2, y, LIST_W - (bw + GAP) * 2, BUTTON_H);
		y += BUTTON_H + GAP;
		int qw = (LIST_W - GAP * 3) / 4;
		add(button(tr("selectServer.edit", Lang.t("servers.edit")), () -> open(Mode.EDIT)).enabled(selected >= 0)).bounds(left, y, qw, BUTTON_H);
		add(button(tr("selectServer.delete", Lang.t("servers.delete")), this::deleteSelected).confirm(Lang.t("servers.delete_it")).enabled(selected >= 0))
				.bounds(left + qw + GAP, y, qw, BUTTON_H);
		add(button(tr("selectServer.refresh", Lang.t("servers.refresh")), () -> servers.pingAll(entries))).bounds(left + (qw + GAP) * 2, y, qw, BUTTON_H);
		add(button(tr("gui.back", Lang.t("servers.back")), () -> platform.openPage(ArcticClient.titleMenu())))
				.bounds(left + (qw + GAP) * 3, y, LIST_W - (qw + GAP) * 3, BUTTON_H);
	}

	private void buildDiscover() {
		int left = listLeft();
		int y = height - BUTTONS_H;
		int bw = (LIST_W - GAP) / 2;
		boolean any = selectedPublic >= 0 && publicList != null && selectedPublic < publicList.size();
		add(button(tr("selectServer.select", Lang.t("servers.join_server")), () -> {
			if (publicList != null && selectedPublic >= 0) {
				platform.connectTo(publicList.get(selectedPublic).address);
			}
		}).primary().enabled(any)).bounds(left, y, bw, BUTTON_H);
		add(button(Lang.t("servers.add_to_my_servers"), () -> {
			Servers.Entry e = publicList.get(selectedPublic);
			if (servers.add(e.name, e.address)) {
				reload();
				servers.ping(e.address);
			}
		}).enabled(any)).bounds(left + bw + GAP, y, LIST_W - bw - GAP, BUTTON_H);
		y += BUTTON_H + GAP;
		int tw = (LIST_W - GAP * 2) / 3;
		add(button(tr("selectServer.refresh", Lang.t("servers.refresh")), () -> loadPublic(true))).bounds(left, y, tw, BUTTON_H);
		add(button(Lang.t("servers.sort") + Lang.t(SORTS[sort]), () -> {
			sort = (sort + 1) % SORTS.length;
			publicList = sorted(publicRandom);
			selectedPublic = -1;
			rebuild();
		})).bounds(left + tw + GAP, y, tw, BUTTON_H);
		add(button(tr("gui.back", Lang.t("servers.back")), () -> platform.openPage(ArcticClient.titleMenu())))
				.bounds(left + (tw + GAP) * 2, y, LIST_W - (tw + GAP) * 2, BUTTON_H);
	}

	/** {@code list} in the chosen order; servers not answering go last when sorting by players. */
	private List<Servers.Entry> sorted(List<Servers.Entry> list) {
		if (list == null || sort == 0) {
			return list;
		}
		List<Servers.Entry> out = new java.util.ArrayList<Servers.Entry>(list);
		java.util.Comparator<Servers.Entry> order;
		if (sort == 3) {
			order = (a, b) -> a.name.compareToIgnoreCase(b.name);
		} else {
			final boolean most = sort == 1;
			order = (a, b) -> {
				int pa = playersOf(a);
				int pb = playersOf(b);
				if ((pa < 0) != (pb < 0)) {
					return pa < 0 ? 1 : -1;
				}
				return most ? Integer.compare(pb, pa) : Integer.compare(pa, pb);
			};
		}
		java.util.Collections.sort(out, order);
		return out;
	}

	private int playersOf(Servers.Entry e) {
		Integer n = publicPlayers.get(e.address);
		return n == null ? -1 : n;
	}

	private void tab(boolean toDiscover) {
		if (discover == toDiscover) {
			return;
		}
		discover = toDiscover;
		scroll = 0;
		if (discover && publicList == null) {
			loadPublic(false);
		}
		rebuild();
	}

	/** Arctic's public list, in the background; each server is asked how it is, too ({@code again}: even if it just answered). */
	private void loadPublic(final boolean again) {
		publicList = null;
		publicRandom = null;
		publicError = null;
		selectedPublic = -1;
		Thread t = new Thread(() -> {
			try {
				String json = com.arcticlauncher.client.looks.Http.getText(ArcticClient.looks().baseUrl() + "/v1/servers", null);
				List<Servers.Entry> list = new java.util.ArrayList<Servers.Entry>();
				for (com.google.gson.JsonElement e : new com.google.gson.JsonParser().parse(json).getAsJsonObject().getAsJsonArray("servers")) {
					com.google.gson.JsonObject o = e.getAsJsonObject();
					String address = o.get("address").getAsString();
					list.add(new Servers.Entry(o.get("name").getAsString(), address));
					boolean online = !o.has("online") || o.get("online").getAsBoolean();
					publicPlayers.put(address, online && o.has("players") ? o.get("players").getAsInt() : -1);
				}
				if (again) {
					servers.pingAll(list);
				} else {
					servers.pingStale(list);
				}
				publicRandom = list;
				publicList = sorted(list);
			} catch (Exception e) {
				publicError = Lang.t("servers.couldnt_load_the_server_list");
			}
		}, "arctic-public-servers");
		t.setDaemon(true);
		t.start();
	}

	/** Add, edit or direct connect: a small form over the list. */
	private void buildForm() {
		boolean direct = mode == Mode.DIRECT;
		int inset = Math.min(FORM_MARGIN + FORM_PADDING, width / 4);
		int w = Math.min(direct ? 340 : 240, width - 2 * inset);
		int x = (width - w) / 2;
		int padding = Math.min(FORM_PADDING, inset);
		int colGap = Math.min(GAP, w / 4);
		boolean stack = direct && w < MIN_ADDRESS_W + ADD_TO_LIST_W + COPY_W + 2 * GAP;
		// Add/Edit have a name row. Compact Direct has a separate row for address actions.
		int rows = !direct || stack ? 3 : 2;
		int verticalPadding = Math.min(FORM_PADDING, height / 12);
		int titleH = Math.min(FORM_TITLE_H, height / 4);
		int rowGap = Math.min(GAP, height / 16);
		int buttonH = Math.min(BUTTON_H, (height - 2 * verticalPadding - titleH - rows * rowGap) / rows);
		formWidth = w + 2 * padding;
		formHeight = 2 * verticalPadding + titleH + rows * (buttonH + rowGap);
		formX = x - padding;
		formY = (height - formHeight) / 2;
		formTitleY = formY + verticalPadding;
		int y = formTitleY + titleH;
		Servers.Entry editing = mode == Mode.EDIT && selected >= 0 ? entries.get(selected) : null;
		if (!direct) {
			nameField = add(new TextField(tr("addServer.enterName", Lang.t("servers.server_name_2")), 64, TextField.ANY));
			nameField.bounds(x, y, w, buttonH);
			if (editing != null) {
				nameField.text(editing.name);
			}
			y += buttonH + rowGap;
		}
		addressField = add(new TextField(tr("addServer.enterIp", Lang.t("servers.server_address")), 256, TextField.ANY));
		int copyW = Math.min(COPY_W, (w - colGap) / 2);
		int addW = direct ? (stack ? w - colGap - copyW : ADD_TO_LIST_W) : 0;
		int addressW = stack ? w : w - copyW - colGap - (direct ? addW + colGap : 0);
		addressField.bounds(x, y, addressW, buttonH);
		if (stack) {
			y += buttonH + rowGap;
		}
		addressField.onEnter(this::submit);
		add(button(Lang.t("servers.copy"), () -> {
			String a = addressField.text().trim();
			if (!a.isEmpty()) {
				platform.setClipboard(a);
			}
		})).bounds(x + w - copyW, y, copyW, buttonH);
		if (direct) {
			add(button(Lang.t("servers.add_to_list"), () -> {
				String address = addressField.text().trim();
				if (!address.isEmpty() && servers.add(address, address)) {
					reload();
					servers.ping(address);
					open(Mode.LIST);
				}
			})).bounds(x + w - copyW - colGap - addW, y, addW, buttonH);
		}
		if (editing != null) {
			addressField.text(editing.address);
		} else if (direct && ArcticClient.config().lastDirect != null) {
			addressField.text(ArcticClient.config().lastDirect);
		}
		focus(direct ? addressField : nameField);
		y += buttonH + rowGap;
		int bw = (w - colGap) / 2;
		String ok = direct ? tr("selectServer.select", Lang.t("servers.join_server")) : tr("gui.done", Lang.t("servers.done"));
		add(button(ok, this::submit).primary()).bounds(x, y, bw, buttonH);
		add(button(tr("gui.cancel", Lang.t("servers.cancel")), () -> open(Mode.LIST))).bounds(x + bw + colGap, y, w - bw - colGap, buttonH);
	}

	private void open(Mode m) {
		mode = m;
		rebuild();
	}

	private void submit() {
		String address = addressField.text().trim();
		if (address.isEmpty()) {
			return;
		}
		if (mode == Mode.DIRECT) {
			ArcticClient.config().lastDirect = address;
			ArcticClient.saveConfig();
			platform.connectTo(address);
			return;
		}
		String name = nameField.text().trim().isEmpty() ? tr("selectServer.defaultName", "Minecraft Server") : nameField.text().trim();
		if (mode == Mode.EDIT && selected >= 0) {
			servers.edit(selected, name, address);
		} else {
			servers.add(name, address);
		}
		reload();
		servers.ping(address);
		open(Mode.LIST);
	}

	private void reload() {
		entries = servers.load();
		if (selected >= entries.size()) {
			selected = entries.size() - 1;
		}
	}

	private void deleteSelected() {
		if (selected < 0) {
			return;
		}
		servers.remove(selected);
		selected = -1;
		reload();
		rebuild();
	}

	private void joinSelected() {
		if (selectedLan != null) {
			platform.connectTo(selectedLan);
		} else if (selected >= 0) {
			servers.join(selected);
		}
	}

	private void select(int row, String lanAddress) {
		boolean changed = row != selected || (lanAddress == null ? selectedLan != null : !lanAddress.equals(selectedLan));
		selected = row;
		selectedLan = lanAddress;
		if (changed) {
			rebuild();
		}
	}

	// ---- Layout --------------------------------------------------------------------------

	/** Where saved row {@code i} belongs (top edge, unscrolled), with the dragged one's gap. */
	private float slotTop(int i) {
		return i * (ROW_H + ROW_GAP);
	}

	/** The index the dragged row would take if let go now. */
	private int dropIndex() {
		float top = (float) (mouseY - grabDy - listTop() + scroll);
		int index = Math.round(top / (ROW_H + ROW_GAP));
		return Math.max(0, Math.min(entries.size() - 1, index));
	}

	/** Each row's place, the dragged one's taken out and its gap moved to where it'd drop. */
	private float targetTop(int i) {
		if (!dragging) {
			return slotTop(i);
		}
		int drop = dropIndex();
		int order = i;
		if (i > pressed && i <= drop) {
			order = i - 1;
		} else if (i < pressed && i >= drop) {
			order = i + 1;
		}
		return slotTop(order);
	}

	private float contentHeight() {
		int lanRows = lan.worlds().size();
		float h = entries.size() * (ROW_H + ROW_GAP);
		return lanRows == 0 ? h : h + 14 + lanRows * (ROW_H + ROW_GAP);
	}

	private void clampScroll() {
		float max = Math.max(0, contentHeight() - (listBottom() - listTop()));
		scroll = Math.max(0, Math.min(max, scroll));
	}

	// ---- Drawing -------------------------------------------------------------------------

	@Override
	protected void drawAbove(Gfx g, Style s, int mx, int my) {
		drawTip(g, s);
	}

	@Override
	protected void drawBehind(Gfx g, Style s, int mx, int my) {
		tip = null;
		tipX = mx;
		tipY = my;
		long now = System.nanoTime();
		float dt = lastFrame == 0 ? 0f : Math.min(0.1f, (now - lastFrame) / 1e9f);
		lastFrame = now;
		int left = listLeft();
		int top = listTop();
		int bottom = listBottom();
		if (discover) {
			drawDiscover(g, s, left, top, bottom, mx, my);
			return;
		}
		if (dragging) {
			mouseY = my;
			// Near an edge: the list scrolls so the row can go anywhere.
			if (my < top + EDGE) {
				scroll -= EDGE_SCROLL * dt;
			} else if (my > bottom - EDGE) {
				scroll += EDGE_SCROLL * dt;
			}
		}
		clampScroll();
		Skin.panel(g, s, left - 4, top - 4, left + LIST_W + 4, bottom + 4);
		g.scissor(left - 3, top - 3, left + LIST_W + 3, bottom + 3);
		for (int i = 0; i < entries.size(); i++) {
			Servers.Entry e = entries.get(i);
			float target = targetTop(i);
			Float at = shownAt.get(e);
			float y = at == null ? target : at + (target - at) * Math.min(1f, dt * SLIDE);
			shownAt.put(e, y);
			if (dragging && i == pressed) {
				continue;
			}
			int ry = Math.round(top + y - scroll);
			if (ry + ROW_H < top - 4 || ry > bottom + 4) {
				continue;
			}
			boolean over = mode == Mode.LIST && !dragging && mx >= left && mx < left + LIST_W && my >= ry && my < ry + ROW_H
					&& my >= top && my < bottom;
			playHint = true;
			row(g, s, left, ry, e.name, e.address, i == selected, over);
		}
		drawLan(g, s, left, top, bottom, mx, my);
		g.endScissor();
		if (dragging && pressed >= 0 && pressed < entries.size()) {
			// The row in your hand, a little lifted.
			Servers.Entry e = entries.get(pressed);
			int ry = (int) Math.round(mouseY - grabDy);
			Draw.round(g, left + 2, ry + 3, left + LIST_W + 2, ry + ROW_H + 3, 4, 0x55000000);
			playHint = false;
			row(g, s, left, ry, e.name, e.address, true, true);
			playHint = true;
			Draw.outline(g, left, ry, left + LIST_W, ry + ROW_H, 4, s.accent);
		}
		if (entries.isEmpty() && lan.worlds().isEmpty()) {
			Draw.centered(g, Lang.t("servers.no_servers_yet_add_server_or_direct"), width / 2, (top + bottom) / 2 - 4, s.muted, false);
		}
		if (mode != Mode.LIST) {
			g.fill(0, 0, width, height, 0x88000000);
			Skin.panel(g, s, formX, formY, formX + formWidth, formY + formHeight);
			String title = mode == Mode.DIRECT ? tr("selectServer.direct", Lang.t("servers.direct_connection"))
					: mode == Mode.EDIT ? tr("selectServer.edit", Lang.t("servers.edit")) : tr("selectServer.add", Lang.t("servers.add_server"));
			int titleX = formX + formWidth / 2;
			Draw.centered(g, Draw.fitCentered(g, title, formWidth - 8, titleX, formTitleY), titleX, formTitleY, s.text, false);
		}
	}

	private void drawDiscover(Gfx g, Style s, int left, int top, int bottom, int mx, int my) {
		List<Servers.Entry> list = publicList;
		List<String> note = Hints.wrap(g, Lang.t(ABUSE_LINE), LIST_W - 8);
		discoverNoteH = note.isEmpty() ? 0 : note.size() * 10 + 6;
		int rowsBottom = bottom - discoverNoteH;
		float max = list == null ? 0 : Math.max(0, list.size() * (ROW_H + ROW_GAP) - (rowsBottom - top));
		scroll = Math.max(0, Math.min(max, scroll));
		Skin.panel(g, s, left - 4, top - 4, left + LIST_W + 4, bottom + 4);
		if (list == null) {
			Draw.centered(g, publicError != null ? publicError : Lang.t("servers.loading"), width / 2, (top + rowsBottom) / 2 - 4, s.muted, false);
		} else {
			g.scissor(left - 3, top - 3, left + LIST_W + 3, rowsBottom + 3);
			for (int i = 0; i < list.size(); i++) {
				int ry = Math.round(top + slotTop(i) - scroll);
				if (ry + ROW_H < top - 4 || ry > rowsBottom + 4) {
					continue;
				}
				boolean over = mx >= left && mx < left + LIST_W && my >= ry && my < ry + ROW_H && my >= top && my < rowsBottom;
				row(g, s, left, ry, list.get(i).name, list.get(i).address, i == selectedPublic, over);
			}
			g.endScissor();
		}
		int ny = rowsBottom + 2;
		for (String line : note) {
			g.text(line, left, ny, s.muted, false);
			ny += 10;
		}
	}

	private void drawLan(Gfx g, Style s, int left, int top, int bottom, int mx, int my) {
		List<LanScan.World> worlds = lan.worlds();
		if (worlds.isEmpty()) {
			return;
		}
		float y = entries.size() * (ROW_H + ROW_GAP);
		g.text(tr("lanServer.title", Lang.t("servers.lan_world")), left + 2, Math.round(top + y - scroll + 2), s.muted, false);
		y += 14;
		for (LanScan.World w : worlds) {
			int ry = Math.round(top + y - scroll);
			boolean over = mode == Mode.LIST && !dragging && mx >= left && mx < left + LIST_W && my >= ry && my < ry + ROW_H;
			lanRow(g, s, left, ry, w, w.address.equals(selectedLan), over);
			y += ROW_H + ROW_GAP;
		}
	}

	private void background(Gfx g, Style s, int x, int y, boolean selectedRow, boolean over) {
		int fill = selectedRow ? Draw.alpha(s.accent, 0.22f) : over ? s.buttonHover : Draw.alpha(s.button, 0.6f);
		Draw.round(g, x, y, x + LIST_W, y + ROW_H, 4, fill);
		if (selectedRow) {
			Draw.outline(g, x, y, x + LIST_W, y + ROW_H, 4, Draw.alpha(s.accent, 0.8f));
		}
	}

	/** What the mouse is over in a row (the ping bars, the player count, the version), shown above it all. */
	private List<String> tip;
	private int tipX;
	private int tipY;

	private void row(Gfx g, Style s, int x, int y, String name, String address, boolean selectedRow, boolean over) {
		background(g, s, x, y, selectedRow, over);
		// Read once: a pinger thread may fill it in while the row is drawn.
		Servers.Answer a = Servers.Answer.copy(servers.answer(address));
		int ix = x + 2;
		int iy = y + 2;
		if (a != null && a.icon != null) {
			g.texture(a.icon, ix, iy, ICON, ICON, 0, 0, 64, 64, 64, 64);
		} else {
			Draw.round(g, ix, iy, ix + ICON, iy + ICON, 3, s.field);
			Draw.centered(g, "?", ix + ICON / 2, iy + ICON / 2 - 4, s.muted, false);
		}
		// As in the game's own list: over a row the icon dims and shows a play arrow; clicking the icon joins.
		if (over && playHint) {
			boolean onIcon = tipX >= ix && tipX < ix + ICON && tipY >= iy && tipY < iy + ICON;
			g.fill(ix, iy, ix + ICON, iy + ICON, onIcon ? 0xB0000000 : 0x78000000);
			playArrow(g, ix + ICON / 2, iy + ICON / 2, onIcon ? 0xFFFFFFFF : 0xFFC8D2DC);
		}
		int tx = x + ICON + 8;
		int right = x + LIST_W - 6;
		boolean up = a != null && a.status != null;
		boolean down = a != null && a.error != null;
		// Top right: how fast it answered (or that it didn't), always shown, then the bars.
		String speed = up ? (a.status.ping < 0 ? "?" : a.status.ping + " ms") : down ? Lang.t("servers.offline") : "...";
		int speedColor = up ? pingColor(a.status.ping) : down ? RED : s.muted;
		int barsX = right - BARS_W;
		int speedW = g.textWidth(speed);
		g.text(speed, barsX - 4 - speedW, y + 4, speedColor, false);
		pingBars(g, s, barsX, y + 3, a);
		// Under it: who's on, then the version it advertises (red when it isn't this game's).
		String players = up ? (a.status.online > 0 ? "§a" : "§7") + group(a.status.online) + "§8/§7" + group(a.status.max) : "";
		String version = up ? a.status.version : "";
		boolean incompatible = up && a.status.protocol > 0 && platform.protocol() > 0 && a.status.protocol != platform.protocol();
		int playersW = g.textWidth(players);
		int versionW = Math.min(g.textWidth(version), 90);
		g.text(players, right - playersW, y + 14, s.text, false);
		if (!version.isEmpty()) {
			g.text(Draw.fit(g, version, versionW), right - versionW, y + 24, incompatible ? RED : 0xFF7D93AE, false);
		}
		int column = Math.max(playersW, versionW) + 8;
		g.text(Draw.fit(g, name, barsX - 8 - speedW - tx), tx, y + 4, s.text, false);
		if (over && tipY >= y + 2 && tipY <= y + 13) {
			if (tipX >= barsX - 4 - speedW && tipX <= right) {
				tip = speedTip(a, incompatible);
			}
		} else if (over && up && tipY > y + 13 && tipY <= y + 23 && tipX >= right - playersW && tipX <= right) {
			tip = playersTip(a);
		}
		if (a == null || !a.done()) {
			g.text(Lang.t("servers.pinging"), tx, y + 15, s.muted, false);
			return;
		}
		if (down) {
			g.text("§c" + a.error, tx, y + 15, s.muted, false);
			return;
		}
		String[] lines = a.status.motd.split("\n", -1);
		for (int i = 0; i < Math.min(2, lines.length); i++) {
			g.text(Draw.fit(g, lines[i].replace("\r", ""), right - column - tx), tx, y + 15 + i * 10, 0xFFAAAAAA, false);
		}
	}

	/** The rows are drawn as normal rows (not the one lifted in the hand), so they show the play arrow. */
	private boolean playHint = true;

	/** A play triangle pointing right, centred on (cx, cy). */
	private static void playArrow(Gfx g, int cx, int cy, int color) {
		// Drawn in screen pixels (not whole GUI pixels, which made stair steps), with the slanted edges
		// blended: 11 x 15 GUI pixels, its middle on (cx, cy).
		float ps = Math.max(1f, g.pixelScale());
		float w = 11 * ps;
		float h = 15 * ps;
		float left = cx * ps - w / 3;
		float mid = cy * ps;
		g.push();
		g.scale(1f / ps);
		int columns = (int) Math.ceil(w);
		for (int c = 0; c < columns; c++) {
			float half = h / 2 * (1 - (c + 0.5f) / w);
			float top = mid - half;
			float bottom = mid + half;
			int x = Math.round(left) + c;
			int t = (int) Math.ceil(top);
			int b = (int) Math.floor(bottom);
			g.fill(x, t, x + 1, b, color);
			float topCover = t - top;
			if (topCover > 0.05f) {
				g.fill(x, t - 1, x + 1, t, withCoverage(color, topCover));
			}
			float bottomCover = bottom - b;
			if (bottomCover > 0.05f) {
				g.fill(x, b, x + 1, b + 1, withCoverage(color, bottomCover));
			}
		}
		g.pop();
	}

	/** {@code color} with its alpha scaled by {@code cover} (0 to 1). */
	private static int withCoverage(int color, float cover) {
		return ((int) ((color >>> 24) * cover) << 24) | (color & 0xFFFFFF);
	}

	/** Whether the mouse is on the icon of a row (a click there joins at once). */
	private boolean onRowIcon(double mx, double my, int row) {
		float y = (float) (my - listTop() + scroll) - slotTop(row);
		return mx >= listLeft() + 2 && mx < listLeft() + 2 + ICON && y >= 2 && y < 2 + ICON;
	}

	private static final int RED = 0xFFF87171;
	/** Five bars, two wide with a gap: 14 across. */
	private static final int BARS_W = 14;

	/** Green when quick, through yellow and orange, to red. */
	private static int pingColor(long ms) {
		if (ms < 0) {
			return 0xFFAAAAAA;
		}
		return ms < 80 ? 0xFF4ADE80 : ms < 150 ? 0xFFA3E635 : ms < 300 ? 0xFFFACC15 : ms < 600 ? 0xFFFB923C : RED;
	}

	/** 12,345: thousands grouped, so big servers read at a glance. */
	private static String group(int n) {
		return String.format(java.util.Locale.ROOT, "%,d", n);
	}

	private List<String> speedTip(Servers.Answer a, boolean incompatible) {
		if (a == null || !a.done()) {
			return java.util.Collections.singletonList(tr("multiplayer.status.pinging", Lang.t("servers.pinging_2")));
		}
		if (a.error != null) {
			return java.util.Collections.singletonList("§c" + tr("multiplayer.status.no_connection", Lang.t("servers.no_connection")));
		}
		List<String> lines = new java.util.ArrayList<String>();
		lines.add(a.status.ping < 0 ? "?" : a.status.ping + " ms");
		if (incompatible) {
			lines.add("§c" + tr("multiplayer.status.incompatible", "Incompatible version!") + " (" + a.status.version + ")");
		}
		return lines;
	}

	private static List<String> playersTip(Servers.Answer a) {
		List<String> lines = new java.util.ArrayList<String>(a.status.sample);
		if (lines.isEmpty()) {
			lines.add(a.status.online + " / " + a.status.max);
		} else if (a.status.online > lines.size()) {
			lines.add("§7" + Lang.t("servers.and_more", a.status.online - lines.size()));
		}
		return lines;
	}

	private void lanRow(Gfx g, Style s, int x, int y, LanScan.World w, boolean selectedRow, boolean over) {
		background(g, s, x, y, selectedRow, over);
		Draw.round(g, x + 2, y + 2, x + 2 + ICON, y + 2 + ICON, 3, s.field);
		Draw.centered(g, "LAN", x + 2 + ICON / 2, y + 14, s.accent, false);
		int tx = x + ICON + 8;
		g.text(Draw.fit(g, w.motd, LIST_W - ICON - 14), tx, y + 4, s.text, false);
		g.text(w.address, tx, y + 15, s.muted, false);
	}

	private void drawTip(Gfx g, Style s) {
		List<String> lines = tip;
		if (lines == null || lines.isEmpty()) {
			return;
		}
		int w = 0;
		for (String l : lines) {
			w = Math.max(w, g.textWidth(l));
		}
		int h = lines.size() * 10 + 6;
		int x = Math.min(tipX + 10, width - w - 10);
		int y = Math.max(4, Math.min(tipY - h - 4, height - h - 4));
		Draw.round(g, x - 4, y, x + w + 4, y + h, 3, 0xF0101828);
		Draw.outline(g, x - 4, y, x + w + 4, y + h, 3, Draw.alpha(s.accent, 0.5f));
		for (int i = 0; i < lines.size(); i++) {
			g.text(lines.get(i), x, y + 4 + i * 10, s.text, false);
		}
	}

	/** Five bars like the game's, by how fast the server answered: short and two wide. */
	private static void pingBars(Gfx g, Style s, int x, int y, Servers.Answer a) {
		int lit;
		int color;
		if (a == null || !a.done()) {
			lit = (int) (System.currentTimeMillis() / 150 % 5) + 1;
			color = s.muted;
		} else if (a.error != null) {
			lit = 0;
			color = RED;
		} else {
			long ms = a.status.ping;
			lit = ms < 0 ? 3 : ms < 150 ? 5 : ms < 300 ? 4 : ms < 600 ? 3 : ms < 1000 ? 2 : 1;
			color = pingColor(ms);
		}
		int bottom = y + 7;
		for (int i = 0; i < 5; i++) {
			int h = 3 + i;
			int bx = x + i * 3;
			g.fill(bx, bottom - h, bx + 2, bottom, i < lit ? color : 0x40FFFFFF);
		}
	}

	// ---- Input ---------------------------------------------------------------------------

	/** The saved row at the mouse (-1 for none). */
	private int rowAt(double mx, double my) {
		if (mx < listLeft() || mx >= listLeft() + LIST_W || my < listTop() || my >= listBottom()) {
			return -1;
		}
		float y = (float) (my - listTop() + scroll);
		for (int i = 0; i < entries.size(); i++) {
			float top = slotTop(i);
			if (y >= top && y < top + ROW_H) {
				return i;
			}
		}
		return -1;
	}

	/** The LAN world at the mouse, or null. */
	private String lanAt(double mx, double my) {
		if (mx < listLeft() || mx >= listLeft() + LIST_W || my < listTop() || my >= listBottom()) {
			return null;
		}
		float y = (float) (my - listTop() + scroll) - entries.size() * (ROW_H + ROW_GAP) - 14;
		List<LanScan.World> worlds = lan.worlds();
		for (int i = 0; i < worlds.size(); i++) {
			float top = i * (ROW_H + ROW_GAP);
			if (y >= top && y < top + ROW_H) {
				return worlds.get(i).address;
			}
		}
		return null;
	}

	@Override
	public boolean mouseClicked(double mx, double my, int button) {
		if (super.mouseClicked(mx, my, button) || mode != Mode.LIST || button != Keys.MOUSE_LEFT) {
			return true;
		}
		if (discover) {
			return clickPublic(mx, my);
		}
		int row = rowAt(mx, my);
		String lanWorld = row < 0 ? lanAt(mx, my) : null;
		if (row < 0 && lanWorld == null) {
			return false;
		}
		if (row >= 0 && onRowIcon(mx, my, row)) {
			// The play arrow: one click joins.
			select(row, null);
			joinSelected();
			return true;
		}
		long now = System.nanoTime();
		boolean twice = row == lastClickRow && now - lastClickAt < DOUBLE_CLICK_NS;
		lastClickAt = now;
		lastClickRow = row;
		select(row, lanWorld);
		if (twice) {
			joinSelected();
			return true;
		}
		if (row >= 0) {
			pressed = row;
			pressX = mx;
			pressY = my;
			grabDy = my - (listTop() + slotTop(row) - scroll);
		}
		return true;
	}

	private boolean clickPublic(double mx, double my) {
		List<Servers.Entry> list = publicList;
		int bottom = listBottom() - discoverNoteH;
		if (list == null || mx < listLeft() || mx >= listLeft() + LIST_W || my < listTop() || my >= bottom) {
			return false;
		}
		int row = (int) ((my - listTop() + scroll) / (ROW_H + ROW_GAP));
		if (row < 0 || row >= list.size() || (my - listTop() + scroll) - slotTop(row) >= ROW_H) {
			return false;
		}
		long now = System.nanoTime();
		boolean twice = row == lastClickRow && now - lastClickAt < DOUBLE_CLICK_NS;
		lastClickAt = now;
		lastClickRow = row;
		if (row != selectedPublic) {
			selectedPublic = row;
			rebuild();
		}
		if (twice) {
			platform.connectTo(list.get(row).address);
		}
		return true;
	}

	@Override
	public boolean mouseDragged(double mx, double my, int button) {
		if (pressed < 0) {
			return super.mouseDragged(mx, my, button);
		}
		mouseY = my;
		if (!dragging && (Math.abs(my - pressY) > DRAG_START || Math.abs(mx - pressX) > DRAG_START)) {
			dragging = entries.size() > 1;
		}
		return true;
	}

	@Override
	public boolean mouseReleased(double mx, double my, int button) {
		if (pressed < 0) {
			return super.mouseReleased(mx, my, button);
		}
		if (dragging) {
			int to = dropIndex();
			if (to != pressed) {
				if (servers.move(pressed, to)) {
					Servers.Entry moved = entries.remove(pressed);
					entries.add(to, moved);
					selected = to;
					// It settles into its new place from where it was let go.
					shownAt.put(moved, (float) (mouseY - grabDy - listTop() + scroll));
				}
				rebuild();
			}
		}
		pressed = -1;
		dragging = false;
		return true;
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double amount) {
		if (mode != Mode.LIST) {
			return false;
		}
		scroll -= (float) amount * (ROW_H + ROW_GAP);
		if (!discover) {
			clampScroll();
		}
		return true;
	}

	@Override
	public boolean keyPressed(int key, int nativeKey) {
		if (mode != Mode.LIST && key == Keys.ESCAPE) {
			open(Mode.LIST);
			return true;
		}
		if (mode == Mode.LIST && key == Keys.ENTER && (selected >= 0 || selectedLan != null)) {
			joinSelected();
			return true;
		}
		if (mode == Mode.LIST && selected >= 0 && (key == Keys.UP || key == Keys.DOWN) && entries.size() > 1) {
			select(Math.max(0, Math.min(entries.size() - 1, selected + (key == Keys.UP ? -1 : 1))), null);
			return true;
		}
		return super.keyPressed(key, nativeKey);
	}

	@Override
	protected Page escapeTo() {
		return platform.inWorld() ? null : ArcticClient.titleMenu();
	}
}
