package dev.take;

import java.nio.file.*;
import java.util.*;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.*;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

public final class TakeScreen extends Screen {
    private enum Page {
        HOME("take.page.home"),
        RECORD("take.page.record"),
        VOICE("take.page.voice"),
        EVENTS("take.page.events"),
        REGION("take.page.region"),
        STORAGE("take.page.storage"),
        LIBRARY("take.page.library"),
        HEALTH("take.page.health"),
        RECOVERY("take.page.recovery");
        final String key;
        Page(String key) { this.key = key; }
        String title() { return tr(key); }
    }
    private record Label(int x, int y, String text, int color, int width) {}
    private record Band(int y, int height, int controlWidth, Text help) {}
    private static final String[] EVENT_FILTERS = {"", "death", "combat", "manual", "rare"};
    private static final String[] EVENT_FILTER_KEYS = {
            "take.ui.filter.all", "take.ui.filter.death", "take.ui.filter.combat",
            "take.ui.filter.manual", "take.ui.filter.rare"
    };

    private static String tr(String key, Object... args) {
        return Text.translatable(key, args).getString();
    }

    private final List<Label> labels = new ArrayList<>();
    private final List<Band> bands = new ArrayList<>();
    private final Screen parent;
    private final Properties settings, original;
    private final ClientPlayNetworkHandler admin;
    private final EnumSet<Page> pages;
    private Page page;
    private TakeButton apply;
    private TextFieldWidget searchField;
    private int x, w, contentTop, bottom, rowY, scroll, maxScroll, listPage;
    private int eventFilterIndex, healthTick;
    private String message = "", query = "", focusedFieldKey, bindingTarget;
    private int focusedCursor = -1;
    private List<Catalog.Entry> entries = List.of();
    private Set<UUID> exportedIds = Set.of();
    private UUID deleteConfirmId;
    private boolean loading, loaded, verify, sync = true, checking, confirming, draggingScrollbar;
    private long disk;
    private FlashbackBridge.Cursor cursor;
    private Catalog.Entry current;

    private TakeScreen(Screen parent, Properties settings, ClientPlayNetworkHandler admin) {
        super(Text.literal("Take"));
        this.parent = parent;
        this.admin = admin;
        this.settings = settings;
        this.original = settings == null ? null : (Properties) settings.clone();
        pages = admin != null && MinecraftClient.getInstance().getServer() != null ? EnumSet.allOf(Page.class) :
                admin != null ? EnumSet.range(Page.HOME, Page.STORAGE) :
                EnumSet.of(Page.LIBRARY, Page.HEALTH, Page.RECOVERY);
        page = admin == null ? Page.LIBRARY : Page.HOME;
    }

    private static boolean localLibrary(MinecraftClient client) {
        return client.world == null || FlashbackBridge.current() != null;
    }

    private static boolean permitted(ClientPlayNetworkHandler handler) {
        if (handler == null) return false;
        var root = handler.getCommandDispatcher().getRoot().getChild("take");
        return root != null && root.getChild("config") != null;
    }

    public static boolean available(MinecraftClient client) {
        return localLibrary(client) || permitted(client.getNetworkHandler());
    }

    public static void open(MinecraftClient client, Screen parent) {
        if (localLibrary(client)) client.setScreen(new TakeScreen(parent, null, null));
        else if (permitted(client.getNetworkHandler())) client.getNetworkHandler().sendChatCommand("take config");
    }

    public static void receive(MinecraftClient client, AdminPayload options) {
        var handler = client.getNetworkHandler();
        if (!permitted(handler) || localLibrary(client)) return;
        Screen base = client.currentScreen instanceof TakeScreen existing ? existing.parent : client.currentScreen;
        try {
            client.setScreen(new TakeScreen(base, options.decode(), handler));
        } catch (Exception ex) {
            Take.LOG.warn("Cannot open Take settings", ex);
            if (client.player != null) client.player.sendMessage(Text.translatable("take.settings.open_error"), false);
        }
    }

    private boolean dirty() { return settings != null && !settings.equals(original); }

    @Override public void tick() {
        if (admin != null && (client.getNetworkHandler() != admin || !permitted(admin))) {
            client.setScreen(null);
            return;
        }
        if (page == Page.HEALTH && ++healthTick >= 20) {
            healthTick = 0;
            clearAndInit();
        }
    }

    @Override public void close() {
        if (bindingTarget != null) {
            bindingTarget = null;
            clearAndInit();
            return;
        }
        if (dirty()) {
            confirming = !confirming;
            clearAndInit();
            return;
        }
        client.setScreen(parent);
    }
    @Override public boolean shouldPause() { return false; }

    private TakeButton button(int x, int y, int width, int height, String title, Runnable task) {
        return addDrawableChild(new TakeButton(x, y, width, height, title, task));
    }

    private void label(int x, int y, String text, int color) {
        label(x, y, text, color, this.x + w - x);
    }

    private void label(int x, int y, String text, int color, int width) {
        if (y >= contentTop && y + 9 <= bottom) labels.add(new Label(x, y, text, color, width));
    }

    private void settingLabels(int at, String title, String help, int controlWidth, int height) {
        bands.add(new Band(at, height, controlWidth, help.isEmpty() ? null : Text.literal(help)));
        int available = w - controlWidth - 12;
        label(x + 4, at + (height - 8) / 2, title, 0xffffffff, available);
    }

    private int row(int height) {
        int at = rowY - scroll;
        rowY += height;
        return at;
    }

    private boolean visible(int at, int height) { return at >= contentTop && at + height <= bottom; }

    private void heading(String title, String description) {
        int at = row(27);
        if (!visible(at, 25)) return;
        bands.add(new Band(at, 25, 0, null));
        label(x + 4, at + 2, title, 0xffffffff);
        label(x + 4, at + 14, description, 0xffcccccc);
    }

    private void toggle(String label, String help, String key) {
        int at = row(23);
        if (!visible(at, 21)) return;
        boolean on = Boolean.parseBoolean(settings.getProperty(key));
        checkbox(at, label, help, on, () -> {
            settings.setProperty(key, Boolean.toString(!on));
            clearAndInit();
        });
    }

    private void checkbox(int at, String title, String help, boolean checked, Runnable action) {
        settingLabels(at, title, help, 26, 21);
        var control = button(x + w - 26, at, 26, 21, title + tr(checked ? "take.ui.on" : "take.ui.off"), action);
        control.checked = checked;
        control.setTooltip(Tooltip.of(Text.literal(help)));
    }

    private void choice(String title, String help, String key, String[] values, String[] names) {
        int at = row(23);
        if (!visible(at, 21)) return;
        int index = Arrays.asList(values).indexOf(settings.getProperty(key));
        int bw = Math.min(100, w / 3);
        settingLabels(at, title, help, bw, 21);
        button(x + w - bw, at, bw, 21, names[Math.max(0, index)], () -> {
            settings.setProperty(key, values[(index + 1) % values.length]);
            clearAndInit();
        }).setTooltip(Tooltip.of(Text.literal(help)));
    }

    private void field(String title, String help, String key) {
        int at = row(23);
        if (!visible(at, 21)) return;
        int bw = Math.min(150, w / 3);
        settingLabels(at, title, help, bw, 21);
        var input = addDrawableChild(new TextFieldWidget(textRenderer, x + w - bw, at + 1, bw, 19, Text.literal(title)));
        input.setMaxLength(key.equals("players") || key.equals("voice") ? 8192 : key.equals("chatKeywords") ? 512 : 128);
        input.setText(settings.getProperty(key, ""));
        input.setChangedListener(value -> {
            settings.setProperty(key, value);
            focusedFieldKey = key;
            focusedCursor = input.getCursor();
            if (apply != null) apply.active = dirty();
        });
        input.setTooltip(Tooltip.of(Text.literal(help)));
        if (key.equals(focusedFieldKey)) {
            setFocused(input);
            if (focusedCursor >= 0) input.setCursor(Math.min(focusedCursor, input.getText().length()), false);
        }
    }

    private void event(String key, String titleKey, String helpKey) {
        int at = row(23);
        if (!visible(at, 21)) return;
        var enabled = Policy.list(settings.getProperty("triggers"));
        boolean on = enabled.contains(key);
        checkbox(at, tr(titleKey), tr(helpKey), on, () -> {
            if (on) enabled.remove(key); else enabled.add(key);
            settings.setProperty("triggers", String.join(",", enabled));
            clearAndInit();
        });
    }

    private void keybindRow(String id, String label, int currentKey) {
        int at = row(23);
        if (!visible(at, 21)) return;
        int bw = Math.min(120, w / 3);
        settingLabels(at, label, tr("take.ui.key_help"), bw, 21);
        String text = id.equals(bindingTarget) ? tr("take.ui.press_key") : TakeKeys.name(currentKey);
        button(x + w - bw, at, bw, 21, text, () -> {
            bindingTarget = id.equals(bindingTarget) ? null : id;
            clearAndInit();
        });
    }

    private void action(String title, Runnable run) {
        int at = row(23);
        if (visible(at, 21)) button(x, at, w, 21, title, run);
    }

    private void content() {
        switch (page) {
            case HOME -> {
                heading(tr("take.ui.home.server_cfg"), tr("take.ui.home.server_cfg_desc"));
                action(tr("take.ui.home.use_smp"), () -> {
                    settings.putAll(Policy.smp(settings));
                    navigate(Page.RECORD);
                    message = tr("take.ui.home.smp_ready");
                });
                heading(tr("take.ui.home.rec"), tr("take.ui.home.rec_desc"));
                action(tr("take.ui.home.rec_btn"), () -> navigate(Page.RECORD));
                heading(tr("take.ui.home.audio"), tr("take.ui.home.audio_desc"));
                action(tr("take.ui.home.audio_btn"), () -> navigate(Page.VOICE));
                heading(tr("take.ui.home.keys"), tr("take.ui.home.keys_desc"));
                keybindRow("menu", tr("take.ui.key_menu"), TakeKeys.menuKey());
                keybindRow("clip", tr("take.ui.key_clip"), TakeKeys.clipKey());
                heading(tr("take.ui.home.perms"), tr("take.ui.home.perms_desc"));
            }
            case RECORD -> {
                heading(tr("take.ui.record.mode_title"), tr("take.ui.record.mode_desc"));
                choice(tr("take.ui.record.mode"), tr("take.ui.record.mode_help"), "mode",
                        new String[]{"ALWAYS", "SMART", "OFF"},
                        new String[]{tr("take.ui.record.mode.always"), tr("take.ui.record.mode.smart"), tr("take.ui.record.mode.off")});
                toggle(tr("take.ui.record.integrated"), tr("take.ui.record.integrated_help"), "integrated");
                toggle(tr("take.ui.record.all"), tr("take.ui.record.all_help"), "all");
                field(tr("take.ui.record.players"), tr("take.ui.record.players_help"), "players");
                field(tr("take.ui.record.max_seconds"), tr("take.ui.record.max_seconds_help"), "maxSeconds");
                action(tr("take.ui.record.load_smp"), () -> {
                    settings.putAll(Policy.smp(settings));
                    message = tr("take.ui.record.smp_prepared");
                    clearAndInit();
                });
            }
            case VOICE -> {
                boolean silent = !Boolean.parseBoolean(settings.getProperty("voiceAll"))
                        && settings.getProperty("voice", "").isBlank();
                heading(tr("take.ui.voice.title"), tr(silent ? "take.ui.voice.disabled_desc" : "take.ui.voice.enabled_desc"));
                toggle(tr("take.ui.voice.all"), tr("take.ui.voice.all_help"), "voiceAll");
                toggle(tr("take.ui.voice.groups"), tr("take.ui.voice.groups_help"), "groups");
                field(tr("take.ui.voice.uuids"), tr("take.ui.voice.uuids_help"), "voice");
            }
            case EVENTS -> {
                heading(tr("take.ui.events.window"), tr("take.ui.events.window_desc"));
                choice(tr("take.ui.events.previous"), tr("take.ui.events.previous_help"), "previous",
                        new String[]{"30", "60", "120"}, new String[]{"30 s", "60 s", "120 s"});
                field(tr("take.ui.events.after"), tr("take.ui.events.after_help"), "after");
                field(tr("take.ui.events.combat_s"), tr("take.ui.events.combat_s_help"), "combatSeconds");
                field(tr("take.ui.events.chat_kw"), tr("take.ui.events.chat_kw_help"), "chatKeywords");
                heading(tr("take.ui.events.triggers"), tr("take.ui.events.triggers_desc"));
                event("death", "take.ui.events.death", "take.ui.events.death_help");
                event("kill", "take.ui.events.kill", "take.ui.events.kill_help");
                event("combat", "take.ui.events.combat", "take.ui.events.combat_help");
                event("low_hp", "take.ui.events.low_hp", "take.ui.events.low_hp_help");
                event("totem", "take.ui.events.totem", "take.ui.events.totem_help");
                event("advancement", "take.ui.events.advancement", "take.ui.events.advancement_help");
                event("chat", "take.ui.events.chat", "take.ui.events.chat_help");
                event("loud", "take.ui.events.loud", "take.ui.events.loud_help");
                event("dimension", "take.ui.events.dimension", "take.ui.events.dimension_help");
                event("join", "take.ui.events.join", "take.ui.events.join_help");
                event("leave", "take.ui.events.leave", "take.ui.events.leave_help");
                event("travel", "take.ui.events.travel", "take.ui.events.travel_help");
                event("region", "take.ui.events.region", "take.ui.events.region_help");
                event("rare", "take.ui.events.rare", "take.ui.events.rare_help");
                heading(tr("take.ui.events.manual"), tr("take.ui.events.manual_desc"));
            }
            case REGION -> {
                heading(tr("take.ui.region.title"), tr("take.ui.region.desc"));
                field(tr("take.ui.region.dim"), tr("take.ui.region.dim_help"), "dimension");
                field(tr("take.ui.region.x"), tr("take.ui.region.coord_help"), "x");
                field(tr("take.ui.region.z"), tr("take.ui.region.coord_help"), "z");
                field(tr("take.ui.region.radius"), tr("take.ui.region.radius_help"), "radius");
                field(tr("take.ui.region.distance"), tr("take.ui.region.distance_help"), "distance");
            }
            case STORAGE -> {
                heading(tr("take.ui.storage.title"), tr("take.ui.storage.desc"));
                toggle(tr("take.ui.storage.zstd"), tr("take.ui.storage.zstd_help"), "zstd");
                field(tr("take.ui.storage.zstd_level"), tr("take.ui.storage.zstd_level_help"), "zstdLevel");
                field(tr("take.ui.storage.checkpoint"), tr("take.ui.storage.checkpoint_help"), "checkpointSeconds");
                field(tr("take.ui.storage.max_sessions"), tr("take.ui.storage.max_sessions_help"), "maxSessions");
                field(tr("take.ui.storage.buffer"), tr("take.ui.storage.buffer_help"), "bufferMiB");
                toggle(tr("take.ui.storage.profile"), tr("take.ui.storage.profile_help"), "profile");
                heading(tr("take.ui.storage.retention"), tr("take.ui.storage.retention_desc"));
                field(tr("take.ui.storage.days"), tr("take.ui.storage.days_help"), "days");
                field(tr("take.ui.storage.gib"), tr("take.ui.storage.gib_help"), "gib");
                field(tr("take.ui.storage.per_player"), tr("take.ui.storage.per_player_help"), "perPlayer");
                heading(tr("take.ui.storage.warn"), tr("take.ui.storage.warn_desc"));
            }
            case LIBRARY, RECOVERY -> library();
            case HEALTH -> {
                fetch(false);
                heading(tr("take.ui.health.title"), Take.dashboard());
                heading(tr("take.ui.health.storage"), tr("take.ui.sessions_summary", entries.size(), disk / 1048576));
                heading(tr("take.ui.health.metrics"), Diagnostics.status);
                heading(tr("take.ui.home.keys"), tr("take.ui.home.keys_desc"));
                keybindRow("menu", tr("take.ui.key_menu"), TakeKeys.menuKey());
                keybindRow("clip", tr("take.ui.key_clip"), TakeKeys.clipKey());
                action(tr("take.ui.health.export_costs"), () -> Thread.startVirtualThread(() -> {
                    Take.writeCosts();
                    client.execute(() -> message = tr("take.ui.costs_saved"));
                }));
                action(tr("take.ui.health.open_root"), () -> {
                    if (Files.isDirectory(Take.ROOT)) net.minecraft.util.Util.getOperatingSystem().open(Take.ROOT.toFile());
                    else message = tr("take.ui.folder_missing");
                });
            }
        }
    }

    private void navigate(Page next) {
        page = next; scroll = 0; listPage = 0; confirming = false; message = "";
        focusedFieldKey = null; bindingTarget = null; deleteConfirmId = null;
        clearAndInit();
    }

    private void library() {
        fetch(false);
        verify = page == Page.RECOVERY;
        cursor = FlashbackBridge.current();
        current = cursor == null ? null : entries.stream().filter(e -> e.id().equals(cursor.id())).findFirst().orElse(null);
        heading(tr(verify ? "take.ui.verify_title" : "take.ui.library_title"),
                loading ? tr("take.ui.loading_sessions") : tr("take.ui.sessions_summary", entries.size(), disk / 1048576));
        int at = row(26);
        searchField = null;
        if (visible(at, 22)) {
            int searchW = w - 134;
            var input = addDrawableChild(new TextFieldWidget(textRenderer, x, at, searchW, 20, Text.translatable("take.ui.search_title")));
            input.setMaxLength(256);
            input.setText(query);
            input.setPlaceholder(Text.translatable("take.ui.search_placeholder"));
            input.setChangedListener(value -> {
                query = value;
                focusedFieldKey = "__search__";
                focusedCursor = input.getCursor();
            });
            input.setTooltip(Tooltip.of(Text.translatable("take.ui.search_help")));
            searchField = input;
            if ("__search__".equals(focusedFieldKey)) {
                setFocused(input);
                if (focusedCursor >= 0) input.setCursor(Math.min(focusedCursor, input.getText().length()), false);
            }
            button(x + searchW + 4, at, 62, 20, tr("take.ui.search"), () -> {
                listPage = 0; scroll = 0; clearAndInit();
            });
            button(x + searchW + 68, at, 66, 20, tr("take.ui.refresh"), () -> fetch(true));
        }
        int filterRow = row(23);
        if (visible(filterRow, 21)) {
            int half = (w - 4) / 2;
            button(x, filterRow, half, 20, tr("take.ui.filter_prefix", tr(EVENT_FILTER_KEYS[eventFilterIndex])), () -> {
                eventFilterIndex = (eventFilterIndex + 1) % EVENT_FILTERS.length;
                listPage = 0; scroll = 0; clearAndInit();
            });
            button(x + half + 4, filterRow, w - half - 4, 20, tr("take.ui.open_folder"), () -> {
                Path dir = Files.isDirectory(Take.EXPORTS) ? Take.EXPORTS : Take.ROOT;
                if (Files.isDirectory(dir)) net.minecraft.util.Util.getOperatingSystem().open(dir.toFile());
                else message = tr("take.ui.folder_missing");
            });
        }
        String effectiveQuery = (query + " " + EVENT_FILTERS[eventFilterIndex]).trim();
        var list = entries.stream().filter(e -> effectiveQuery.isEmpty() || e.matches(effectiveQuery))
                .filter(e -> !sync || verify || current == null || e.at(current, cursor.tick()) >= 0).toList();
        int totalPages = Math.max(1, (list.size() + 5) / 6);
        listPage = Math.min(listPage, totalPages - 1);
        for (int i = 0; i < 6 && listPage * 6 + i < list.size(); i++) {
            var entry = list.get(listPage * 6 + i);
            int pos = row(38);
            if (!visible(pos, 35)) continue;
            boolean hasDelete = !verify;
            int controlsW = hasDelete ? 104 : 68;
            bands.add(new Band(pos, 35, controlsW, null));
            label(x + 5, pos + 3, entry.name(), 0xffffffff, w - controlsW - 10);
            String sub = entry.date() + " • " + entry.ticks() / 20 + " s"
                    + (entry.partial() ? " • " + tr("take.ui.partial") : "")
                    + (!verify && exportedIds.contains(entry.id()) ? " • ZIP" : "");
            label(x + 5, pos + 16, sub, 0xffcccccc, w - controlsW - 10);
            String btnLabel = verify ? tr("take.ui.verify")
                    : (current != null && sync && !entry.id().equals(current.id()) ? tr("take.ui.switch") : tr("take.ui.open"));
            var openBtn = button(x + w - controlsW, pos + 4, 66, 25, btnLabel, () -> select(entry));
            openBtn.active = !checking;
            if (hasDelete) {
                boolean confirmingDel = entry.id().equals(deleteConfirmId);
                var delBtn = button(x + w - 34, pos + 4, 34, 25, confirmingDel ? tr("take.ui.confirm_yes") : "X", () -> deleteEntry(entry));
                delBtn.active = !checking;
            }
        }
        if (list.isEmpty() && !loading) heading(tr("take.ui.no_replays"), tr("take.ui.no_replays_desc"));
        int navRow = row(23);
        if (visible(navRow, 21)) {
            int btnW = 76;
            var prev = button(x, navRow, btnW, 20, tr("take.ui.prev"), () -> {
                listPage = (listPage - 1 + totalPages) % totalPages; scroll = 0; clearAndInit();
            });
            prev.active = totalPages > 1;
            label(x + btnW + 8, navRow + 6, tr("take.ui.page_of", listPage + 1, totalPages), 0xffcccccc, w - btnW * 2 - 16);
            var next = button(x + w - btnW, navRow, btnW, 20, tr("take.ui.next"), () -> {
                listPage = (listPage + 1) % totalPages; scroll = 0; clearAndInit();
            });
            next.active = totalPages > 1;
        }
        if (current != null && !verify) action(tr(sync ? "take.ui.sync_on" : "take.ui.sync_off"), () -> {
            sync = !sync; listPage = 0; clearAndInit();
        });
        if (verify) action(tr("take.ui.recovery_log"), () -> {
            Path log = Take.ROOT.resolve("recovery.log");
            if (Files.exists(log)) net.minecraft.util.Util.getOperatingSystem().open(log.toFile());
            else message = tr("take.ui.no_occurrences");
        });
    }

    private void deleteEntry(Catalog.Entry entry) {
        if (!entry.id().equals(deleteConfirmId)) {
            deleteConfirmId = entry.id();
            message = tr("take.ui.confirm_delete", entry.name());
            clearAndInit();
            return;
        }
        deleteConfirmId = null;
        if (checking) return;
        checking = true;
        clearAndInit();
        Thread.startVirtualThread(() -> {
            try {
                Path zip = entry.zip(Take.EXPORTS);
                if (zip != null) Files.deleteIfExists(zip);
                if (Files.isDirectory(entry.session())) {
                    try (var stream = Files.list(entry.session())) {
                        for (Path f : stream.toList()) Files.deleteIfExists(f);
                    }
                    Files.deleteIfExists(entry.session());
                }
                client.execute(() -> {
                    checking = false;
                    message = tr("take.ui.deleted");
                    fetch(true);
                });
            } catch (Exception ex) {
                Take.LOG.warn("Cannot delete session {}", entry.session(), ex);
                client.execute(() -> {
                    checking = false;
                    message = tr("take.ui.delete_error");
                    clearAndInit();
                });
            }
        });
    }

    private void save() {
        try {
            if (admin == null || client.getNetworkHandler() != admin || !permitted(admin)) return;
            var payload = AdminPayload.encode(settings);
            admin.sendPacket(new CustomPayloadC2SPacket(payload));
            original.clear();
            original.putAll(settings);
            client.setScreen(parent);
        } catch (Exception ex) {
            message = tr("take.ui.check_field", ex.getMessage());
        }
    }

    @Override protected void init() {
        labels.clear();
        bands.clear();
        apply = null;
        x = 8;
        w = Math.min(width - 20, 420);
        bottom = height - 50;
        int tabX = x;
        int tabY = 8;
        for (Page p : pages) {
            String title = p.title();
            int tabWidth = textRenderer.getWidth(title) + 14;
            if (tabX + tabWidth > x + w && tabX != x) {
                tabX = x;
                tabY += 20;
            }
            var b = button(tabX, tabY, tabWidth, 18, title, () -> navigate(p));
            b.selected = page == p;
            b.active = !confirming;
            tabX += tabWidth + 2;
        }
        contentTop = tabY + 24;
        if (confirming) {
            button(x, contentTop, w, 21, tr("take.ui.discard"), () -> client.setScreen(parent));
            button(x, contentTop + 23, w, 21, tr("take.ui.continue"), () -> {
                confirming = false; clearAndInit();
            });
        } else {
            rowY = contentTop;
            scroll = Math.max(0, scroll);
            content();
            maxScroll = Math.max(0, rowY - bottom);
            if (scroll > maxScroll) { scroll = maxScroll; clearAndInit(); return; }
        }
        button(width - 80, height - 28, 72, 20, tr(confirming ? "take.ui.cancel" : "take.ui.back"), () -> {
            if (confirming) { confirming = false; clearAndInit(); } else close();
        });
        if (admin != null && !confirming) {
            button(width - 228, height - 28, 72, 20, tr("take.ui.defaults"), () -> {
                settings.putAll(Policy.DEFAULTS);
                message = tr("take.ui.defaults_ready");
                clearAndInit();
            });
            apply = button(width - 154, height - 28, 72, 20, tr("take.ui.apply"), this::save);
            apply.active = dirty();
        }
    }

    @Override public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (bindingTarget != null) {
            if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                bindingTarget = null;
            } else {
                if ("menu".equals(bindingTarget)) TakeKeys.setMenuKey(keyCode);
                else if ("clip".equals(bindingTarget)) TakeKeys.setClipKey(keyCode);
                bindingTarget = null;
            }
            clearAndInit();
            return true;
        }
        if (searchField != null && searchField.isFocused()
                && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            listPage = 0; scroll = 0; clearAndInit();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override public boolean mouseClicked(double mx, double my, int button) {
        if (!confirming && maxScroll > 0 && button == 0
                && mx >= x + w + 1 && mx <= x + w + 8 && my >= contentTop && my < bottom) {
            draggingScrollbar = true;
            updateScrollFromMouse(my);
            return true;
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        if (draggingScrollbar && maxScroll > 0) {
            updateScrollFromMouse(my);
            return true;
        }
        return super.mouseDragged(mx, my, button, dx, dy);
    }

    @Override public boolean mouseReleased(double mx, double my, int button) {
        draggingScrollbar = false;
        return super.mouseReleased(mx, my, button);
    }

    private void updateScrollFromMouse(double my) {
        int track = Math.max(1, bottom - contentTop);
        int next = Math.clamp((int) Math.round(((my - contentTop) / track) * maxScroll), 0, maxScroll);
        if (next != scroll) { scroll = next; clearAndInit(); }
    }

    @Override public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (!confirming && mx >= x && mx < x + w + 10 && my >= contentTop && my < bottom && maxScroll > 0) {
            int next = Math.clamp(scroll - (int) Math.signum(vertical) * 23, 0, maxScroll);
            if (next != scroll) { scroll = next; clearAndInit(); }
            return true;
        }
        return super.mouseScrolled(mx, my, horizontal, vertical);
    }

    @Override public void renderBackground(DrawContext ctx, int mx, int my, float delta) {
        // Screen.render calls this before drawing widgets. Its default blur also
        // affects anything we drew before super.render, including our labels.
    }

    @Override public void render(DrawContext ctx, int mx, int my, float delta) {
        if (client.world == null) ctx.fill(0, 0, width, height, 0xff242424);
        for (Band b : bands) {
            ctx.fill(x, b.y, x + w, b.y + b.height, 0xb8000000);
        }
        for (Label l : labels)
            if (l.width > 0) ctx.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(l.text, l.width), l.x, l.y, l.color);
        String status = confirming ? "" : !message.isEmpty() ? message : dirty() ? tr("take.ui.pending") : "";
        if (!status.isEmpty()) {
            String text = textRenderer.trimToWidth(status, width - 24);
            int statusY = height - 46;
            ctx.fill(x, statusY - 2, x + textRenderer.getWidth(text) + 8, statusY + 9, 0xdd000000);
            ctx.drawTextWithShadow(textRenderer, text, x + 4, statusY, 0xffffffff);
        }
        if (!confirming && maxScroll > 0) {
            int track = bottom - contentTop;
            int thumb = Math.max(12, track * track / (track + maxScroll));
            int pos = (track - thumb) * scroll / maxScroll;
            ctx.fill(x + w + 2, contentTop, x + w + 6, bottom, 0x99000000);
            ctx.fill(x + w + 2, contentTop + pos, x + w + 6, contentTop + pos + thumb, 0xffcccccc);
        }
        super.render(ctx, mx, my, delta);
        if (!confirming) {
            for (Band b : bands) {
                if (b.help != null && mx >= x && mx < x + w - b.controlWidth && my >= b.y && my < b.y + b.height) {
                    ctx.drawTooltip(textRenderer, b.help, mx, my);
                    break;
                }
            }
        }
    }

    private void fetch(boolean force) {
        if (loading || (loaded && !force)) return;
        loading = true;
        Thread.startVirtualThread(() -> {
            try {
                var found = Catalog.read(Take.ROOT);
                long size = Catalog.size(Take.ROOT);
                var exported = new HashSet<UUID>();
                for (var e : found) {
                    Path zip = e.zip(Take.EXPORTS);
                    if (zip != null && Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS)) exported.add(e.id());
                }
                client.execute(() -> {
                    entries = found;
                    exportedIds = exported;
                    loaded = true;
                    loading = false;
                    disk = size;
                    if (client.currentScreen == this) clearAndInit();
                });
            } catch (Exception ex) {
                client.execute(() -> {
                    loaded = true;
                    loading = false;
                    message = tr("take.ui.query_error");
                });
            }
        });
    }

    private void openReplay(Catalog.Entry entry) {
        try {
            int tick = -1;
            if (sync && current != null) {
                var now = FlashbackBridge.current();
                if (now == null || !now.id().equals(current.id()) || (tick = entry.at(current, now.tick())) < 0)
                    throw new IllegalArgumentException(tr("take.error.no_perspective"));
            }
            FlashbackBridge.open(entry, tick);
        } catch (IllegalArgumentException ex) { message = ex.getMessage(); }
        catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            message = tr("take.error.flashback");
            Take.LOG.warn("Cannot open replay", ex);
        }
    }

    private void select(Catalog.Entry entry) {
        if (verify) {
            if (checking) return;
            checking = true;
            message = tr("take.ui.verifying");
            clearAndInit();
            Thread.startVirtualThread(() -> {
                try {
                    Catalog.verify(entry.session());
                    Take.history("Verified " + entry.id());
                    client.execute(() -> message = tr("take.ui.verified"));
                } catch (Exception ex) {
                    Take.history("ERROR " + entry.id() + " " + ex);
                    client.execute(() -> message = tr("take.ui.verify_error"));
                } finally {
                    client.execute(() -> { checking = false; if (client.currentScreen == this) clearAndInit(); });
                }
            });
            return;
        }
        Path zip = entry.zip(Take.EXPORTS);
        if (zip != null && !exportedIds.contains(entry.id())) {
            if (checking) return;
            checking = true;
            message = tr("take.ui.exporting");
            clearAndInit();
            Thread.startVirtualThread(() -> {
                try {
                    if (Files.notExists(zip)) {
                        Files.createDirectories(Take.EXPORTS);
                        new Export().write(entry.session(), zip);
                    }
                    client.execute(() -> {
                        var nextExported = new HashSet<>(exportedIds);
                        nextExported.add(entry.id());
                        exportedIds = nextExported;
                        checking = false;
                        openReplay(entry);
                        if (client.currentScreen == this) clearAndInit();
                    });
                } catch (Exception ex) {
                    Take.history("ERROR " + entry.id() + " " + ex);
                    client.execute(() -> {
                        checking = false;
                        message = tr("take.ui.export_failed");
                        if (client.currentScreen == this) clearAndInit();
                    });
                }
            });
            return;
        }
        openReplay(entry);
    }
}
