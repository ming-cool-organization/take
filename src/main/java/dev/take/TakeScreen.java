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

public final class TakeScreen extends Screen {
    private static final String[] TABS = {"Gravação", "Eventos", "Região", "Arquivos", "Catálogo", "Painel", "Recuperar"};
    private static final String[] NAMES = {"Morte", "Eliminação", "Combate", "Dimensão", "Entrada", "Saída",
            "Deslocamento", "Região", "Chefes", "Manual"};
    private final Screen parent;
    private final Properties settings;
    private final ClientPlayNetworkHandler admin;
    private boolean audio;
    private record Label(int row, String text) {}
    private final List<Label> labels = new ArrayList<>();
    private int tab, left, top, w, page;
    private String message = "";
    private String query = "";
    private List<Catalog.Entry> entries = List.of();
    private boolean loading, loaded, verify, sync = true, checking;
    private long disk;
    private FlashbackBridge.Cursor cursor;
    private Catalog.Entry current;

    private TakeScreen(Screen parent, Properties settings, ClientPlayNetworkHandler admin) {
        super(Text.literal("Take"));
        this.parent = parent;
        this.admin = admin;
        this.settings = settings;
        if (admin == null) tab = 4;
        else message = "Configurações do servidor • somente OP";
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
        try { client.setScreen(new TakeScreen(client.currentScreen, options.decode(), handler)); }
        catch (Exception ex) { Take.LOG.warn("Cannot open Take settings", ex); }
    }

    @Override public void tick() {
        if (admin != null && (client.getNetworkHandler() != admin || !permitted(admin))) client.setScreen(null);
    }

    @Override public void close() { client.setScreen(parent); }
    @Override public boolean shouldPause() { return false; }

    private ButtonWidget button(int x, int y, int width, String title, Runnable task) {
        return addDrawableChild(ButtonWidget.builder(Text.literal(title), b -> task.run())
                .dimensions(x, y, width, 20).build());
    }

    private void line(int row, String text) {
        labels.add(new Label(row, text));
    }

    private void field(int row, String label, String key) {
        line(row, label);
        int offset = w / 2;
        var input = addDrawableChild(new TextFieldWidget(textRenderer, left + offset, top + row*22 + 1,
                w-offset, 18, Text.literal(label)));
        input.setMaxLength(key.equals("players") || key.equals("voice") ? 8192 : 128);
        input.setText(settings.getProperty(key));
        input.setChangedListener(value -> settings.setProperty(key, value));
        input.setTooltip(Tooltip.of(Text.literal(label + (key.equals("players") || key.equals("voice") ?
                " • UUIDs separados por vírgula" : ""))));
    }

    private void cycle(int row, String label, String key, String... values) {
        String value = settings.getProperty(key);
        String shown = switch (value) {
            case "true" -> "Sim";
            case "false" -> "Não";
            case "ALWAYS" -> "Sempre";
            case "SMART" -> "Inteligente";
            case "OFF" -> "Manual";
            default -> value;
        };
        button(left, top + row*22, w, label + "   " + shown, () -> {
            int next = (Arrays.asList(values).indexOf(value) + 1) % values.length;
            settings.setProperty(key, values[next]);
            clearAndInit();
        });
    }

    private void save() {
        try {
            if (admin == null || client.getNetworkHandler() != admin || !permitted(admin)) return;
            admin.sendPacket(new CustomPayloadC2SPacket(AdminPayload.encode(settings)));
            close();
        } catch (Exception e) { message = "Confira " + e.getMessage(); }
    }

    @Override protected void init() {
        labels.clear();
        int widthUsed = Math.min(width - 16, 484);
        w = widthUsed - 96;
        left = (width - widthUsed)/2 + 96;
        top = Math.max(26, (height-154)/2 - 6);
        int first = admin == null ? 4 : 0;
        int end = admin != null && client.getServer() == null ? 4 : TABS.length;
        for (int i = first; i < end; i++) {
            int index = i;
            button(left-96, top+(i-first)*22, 90, TABS[i], () -> {
                tab = index;
                audio = false;
                message = "";
                page = 0;
                loaded = false;
                clearAndInit();
            }).active = tab != i;
        }
        button(left-96, top+176, 90, "Voltar", this::close);
        if (admin != null) {
            button(left-96, top+154, 90, "Voz", () -> {
                tab = 0;
                audio = !audio;
                message = "";
                clearAndInit();
            });
        }
        if (tab <= 3) button(left+w-92, top+176, 92, "Aplicar", this::save);
        if (audio) {
            cycle(0, "Voz de todos", "voiceAll", "false", "true");
            cycle(1, "Incluir grupos privados", "groups", "false", "true");
            field(2, "UUIDs de voz", "voice");
            line(3, "A lista vale com Voz de todos desligada.");
            line(4, "Apenas falas do próprio grupo.");
            line(5, "O Take avisa os jogadores.");
            return;
        }
        switch (tab) {
            case 0 -> {
                cycle(0, "Gravação", "mode", "ALWAYS","SMART","OFF");
                cycle(1, "Todos no mundo local", "integrated", "true","false");
                cycle(2, "Gravar todos", "all", "false","true");
                field(3, "Jogadores", "players");
                button(left, top + 88, w, "Perfil SMP • todos + voz e grupos", () -> {
                    settings.putAll(Policy.smp(settings));
                    message = "Voz e grupos privados incluídos ao aplicar";
                    clearAndInit();
                });
                field(5, "Limite (s)", "maxSeconds");
                line(6, "Seleção por UUID • 0 = sem limite");
            }
            case 1 -> {
                var enabled = Policy.list(settings.getProperty("triggers"));
                for (int i = 0; i < NAMES.length; i++) {
                    String key = Policy.EVENTS.get(i);
                    boolean on = enabled.contains(key) || key.equals("manual");
                    button(left+i%2*(w/2+1), top+i/2*22, w/2-1, (on ? "§a+ " : "§7– ") + NAMES[i], () -> {
                        if (on) enabled.remove(key); else enabled.add(key);
                        settings.setProperty("triggers", String.join(",", enabled));
                        clearAndInit();
                    }).active = !key.equals("manual");
                }
                cycle(5, "Histórico (s)", "previous","30","60","120");
                field(6, "Após evento (s)", "after");
            }
            case 2 -> {
                field(0, "Dimensão", "dimension");
                field(1, "Centro X", "x");
                field(2, "Centro Z", "z");
                field(3, "Raio (blocos)", "radius");
                field(4, "Blocos/s", "distance");
                field(5, "PvP mín. (s)", "combatSeconds");
                line(6, "Raio 0 desativa a região.");
            }
            case 3 -> {
                cycle(0, "Usar Zstandard", "zstd","true","false");
                cycle(1, "Medir custos", "profile","true","false");
                field(2, "Dias", "days");
                field(3, "Total (GiB)", "gib");
                field(4, "Por jogador", "perPlayer");
                line(5, "0 desativa cada limite.");
                line(6, "Limites apagam sessões e ZIPs antigos.");
            }
            case 4, 6 -> catalog();
            case 5 -> {
                fetch();
                message = "* Amostras JFR com Take na pilha Java";
                button(left, top+110, w, "Gerar relatório de custos", () -> {
                    Thread.startVirtualThread(() -> {
                        try {
                            Files.createDirectories(Take.ROOT);
                            Files.writeString(Take.ROOT.resolve("costs.csv"), Costs.report());
                            client.execute(() -> message = "replays-private/costs.csv");
                        } catch (Exception ex) { client.execute(() -> message = "Erro de escrita"); }
                    });
                });
                button(left, top+132, w, "Abrir pasta de gravações", () -> {
                    if (Files.isDirectory(Take.ROOT)) net.minecraft.util.Util.getOperatingSystem().open(Take.ROOT.toFile());
                });
            }
        }
    }

    private void fetch() {
        if (loading || loaded) return;
        loading = true;
        Thread.startVirtualThread(() -> {
            try {
                var found = Catalog.read(Take.ROOT);
                long size = Catalog.size(Take.ROOT);
                client.execute(() -> {
                    entries = found;
                    loaded = true;
                    loading = false;
                    disk = size;
                    if (client.currentScreen == this) clearAndInit();
                });
            } catch (Exception ex) {
                client.execute(() -> { loading = false; message = "Erro ao consultar gravações"; });
            }
        });
    }

    private void catalog() {
        fetch();
        cursor = FlashbackBridge.current();
        current = cursor == null ? null : entries.stream().filter(e -> e.id().equals(cursor.id())).findFirst().orElse(null);
        var search = addDrawableChild(new TextFieldWidget(textRenderer, left, top+1, w-56, 18, Text.literal("Busca")));
        search.setText(query);
        search.setPlaceholder(Text.literal("Jogador, evento, data…"));
        search.setTooltip(Tooltip.of(Text.literal("Nome, UUID, AAAA-MM-DD, dimensão, região x/z, evento, min=30 max=120 (s)")));
        search.setChangedListener(value -> query = value);
        button(left+w-54, top, 54, "Filtrar", () -> { page = 0; clearAndInit(); });
        verify = tab == 6;
        var list = entries.stream().filter(e -> e.matches(query))
                .filter(e -> !sync || verify || current == null || e.at(current, cursor.tick()) >= 0).toList();
        for (int i = 0; i < 4 && page*4+i < list.size(); i++) {
            var entry = list.get(page*4+i);
            String label = entry.name() + " • " + entry.date() + " • " + entry.ticks()/20 + "s";
            button(left, top+22*(i+1), w, textRenderer.trimToWidth(label, w-8), () -> select(entry))
                    .setTooltip(Tooltip.of(Text.literal(textRenderer.trimToWidth(entry.tags(), 500))));
        }
        button(left, top+110, 36, "<", () -> { page--; clearAndInit(); }).active = page > 0;
        button(left+w-36, top+110, 36, ">", () -> { page++; clearAndInit(); }).active = (page+1)*4 < list.size();
        button(left+38, top+110, w-76, (page+1) + " / " + Math.max(1,(list.size()+3)/4), () -> {}).active = false;
        if (verify) button(left, top+132, w, "Histórico de recuperação", () -> {
            Path log = Take.ROOT.resolve("recovery.log");
            if (Files.exists(log)) net.minecraft.util.Util.getOperatingSystem().open(log.toFile());
            else message = "Sem ocorrências.";
        });
        else if (current != null) button(left, top+132, w, sync ? "Mesmo tick • ligado" : "Mesmo tick • desligado",
                () -> { sync = !sync; page = 0; clearAndInit(); });
        else line(6, loading ? "Buscando…" : "Abrir no Flashback");
        if (verify) message = "Clique para verificar • recuperação ao iniciar";
    }

    private void select(Catalog.Entry entry) {
        if (verify) {
            if (checking) return;
            checking = true;
            message = "Verificando…";
            Thread.startVirtualThread(() -> {
                try {
                    Catalog.verify(entry.session());
                    Take.history("Verified " + entry.id());
                    client.execute(() -> message = "Verificação concluída");
                } catch (Exception ex) {
                    Take.history("ERROR " + entry.id() + " " + ex);
                    client.execute(() -> message = "Erro • veja o histórico");
                } finally { client.execute(() -> checking = false); }
            });
            return;
        }
        Path zip = entry.zip(Take.EXPORTS);
        if (zip != null && Files.notExists(zip)) {
            if (checking) return;
            checking = true;
            message = "Exportando…";
            Thread.startVirtualThread(() -> {
                try {
                    Files.createDirectories(Take.EXPORTS);
                    new Export().write(entry.session(), zip);
                    client.execute(() -> message = "ZIP salvo. Clique novamente para abrir.");
                } catch (Exception ex) {
                    Take.history("ERROR " + entry.id() + " " + ex);
                    client.execute(() -> message = "Falha na exportação • veja o histórico");
                } finally { client.execute(() -> checking = false); }
            });
            return;
        }
        try {
            int tick = -1;
            if (sync && current != null) {
                var now = FlashbackBridge.current();
                if (now == null || !now.id().equals(current.id()) || (tick = entry.at(current, now.tick())) < 0)
                    throw new IllegalArgumentException("Sem perspectiva nesse instante");
            }
            FlashbackBridge.open(entry, tick);
        } catch (IllegalArgumentException ex) { message = ex.getMessage(); }
        catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            message = "Confira a instalação do Flashback";
            Take.LOG.warn("Cannot open replay", ex);
        }
    }

    @Override public void render(DrawContext ctx, int mx, int my, float delta) {
        super.render(ctx, mx, my, delta);
        ctx.drawTextWithShadow(textRenderer, "§b§lTAKE   §r" + (audio ? "Voz" : TABS[tab]), left-96, top-16, 0xffffffff);
        for (Label label : labels) ctx.drawTextWithShadow(textRenderer,
                textRenderer.trimToWidth(label.text, w), left, top + label.row*22 + 6, 0xffeeeeee);
        if (tab == 5) {
            String[] data = Take.dashboardRows();
            for (int i = 0; i < 3; i++) ctx.drawTextWithShadow(textRenderer,
                    textRenderer.trimToWidth(data[i], w), left, top+i*22+5, 0xffffffff);
            ctx.drawTextWithShadow(textRenderer, "Interno " + disk/1048576 + " MiB • " + entries.size() + " sessões",
                    left, top+71, 0xffffffff);
            ctx.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(Diagnostics.status, w), left, top+93, 0xff77ddcc);
        }
        ctx.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(message, w), left, top+158, 0xffaaeedd);
    }
}
