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
    private enum Page {
        HOME("Visão geral"),
        RECORD("Gravação"),
        VOICE("Voz"),
        EVENTS("Eventos"),
        REGION("Regiões"),
        STORAGE("Armazenamento"),
        LIBRARY("Replays"),
        HEALTH("Diagnóstico"),
        RECOVERY("Recuperação");
        final String title;
        Page(String title) { this.title = title; }
    }
    private record Label(int x, int y, String text, int color, int width) {}
    private record Band(int y, int height, int controlWidth, String help) {}
    private final List<Label> labels = new ArrayList<>();
    private final List<Band> bands = new ArrayList<>();
    private final Screen parent;
    private final Properties settings, original;
    private final ClientPlayNetworkHandler admin;
    private final EnumSet<Page> pages;
    private Page page;
    private TakeButton apply;
    private int x, w, contentTop, bottom, rowY, scroll, maxScroll, listPage;
    private String message = "", query = "";
    private List<Catalog.Entry> entries = List.of();
    private boolean loading, loaded, verify, sync = true, checking, confirming;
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
        try { client.setScreen(new TakeScreen(client.currentScreen, options.decode(), handler)); }
        catch (Exception ex) { Take.LOG.warn("Cannot open Take settings", ex); }
    }

    private boolean dirty() { return settings != null && !settings.equals(original); }

    @Override public void tick() {
        if (admin != null && (client.getNetworkHandler() != admin || !permitted(admin))) client.setScreen(null);
    }

    @Override public void close() {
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
        bands.add(new Band(at, height, controlWidth, help));
        int available = w - controlWidth - 12;
        label(x+4, at+(height-8)/2, title, 0xffffffff, available);
    }

    // Rows are rebuilt on scroll. Their values remain in the draft.
    private int row(int height) {
        int at = rowY - scroll;
        rowY += height;
        return at;
    }

    private boolean visible(int at, int height) { return at >= contentTop && at+height <= bottom; }
    private void heading(String title, String description) {
        int at = row(27);
        if (!visible(at, 25)) return;
        bands.add(new Band(at, 25, 0, ""));
        label(x+4, at+2, title, 0xffffffff);
        label(x+4, at+14, description, 0xffcccccc);
    }

    private void toggle(String label, String help, String key) {
        int at = row(23);
        if (!visible(at, 21)) return;
        boolean on = Boolean.parseBoolean(settings.getProperty(key));
        checkbox(at, label, help, on, () -> {
            settings.setProperty(key, Boolean.toString(!on)); clearAndInit();
        });
    }

    private void checkbox(int at, String title, String help, boolean checked, Runnable action) {
        settingLabels(at, title, help, 26, 21);
        var control = button(x+w-26, at, 26, 21, title + (checked ? " — ligado" : " — desligado"), action);
        control.checked = checked;
        control.setTooltip(Tooltip.of(Text.literal(help)));
    }

    private void choice(String title, String help, String key, String[] values, String[] names) {
        int at = row(23);
        if (!visible(at, 21)) return;
        int index = Arrays.asList(values).indexOf(settings.getProperty(key));
        int bw = Math.min(100, w/3);
        settingLabels(at, title, help, bw, 21);
        button(x+w-bw, at, bw, 21, names[Math.max(0,index)], () -> {
            settings.setProperty(key, values[(index+1)%values.length]); clearAndInit();
        }).setTooltip(Tooltip.of(Text.literal(help)));
    }

    private void field(String title, String help, String key) {
        int at = row(23);
        if (!visible(at, 21)) return;
        int bw = Math.min(150, w/3);
        settingLabels(at, title, help, bw, 21);
        var input = addDrawableChild(new TextFieldWidget(textRenderer, x+w-bw, at+1, bw, 19, Text.literal(title)));
        input.setMaxLength(key.equals("players") || key.equals("voice") ? 8192 : 128);
        input.setText(settings.getProperty(key, ""));
        input.setChangedListener(value -> {
            settings.setProperty(key, value);
            if (apply != null) apply.active = dirty();
        });
        input.setTooltip(Tooltip.of(Text.literal(help)));
    }

    private void event(String key, String title, String help) {
        int at = row(23);
        if (!visible(at, 21)) return;
        var enabled = Policy.list(settings.getProperty("triggers"));
        boolean on = enabled.contains(key);
        checkbox(at, title, help, on, () -> {
            if (on) enabled.remove(key); else enabled.add(key);
            settings.setProperty("triggers", String.join(",", enabled));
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
                heading("Configuração do servidor", "Escolha um perfil para começar.");
                action("Usar perfil SMP", () -> {
                    settings.putAll(Policy.smp(settings));
                    navigate(Page.RECORD);
                    message = "Perfil SMP preparado com voz e grupos privados. Aplique para salvar.";
                });
                heading("Gravação", "Configure câmeras e regras automáticas.");
                action("Configurar gravação", () -> navigate(Page.RECORD));
                heading("Áudio", "Controle quais conversas entram nos replays.");
                action("Configurar voz", () -> navigate(Page.VOICE));
                heading("Permissões", "Somente operadores podem salvar configurações.");
            }
            case RECORD -> {
                heading("Modo de gravação", "Escolha quando o Take deve salvar.");
                choice("Modo", "Inteligente usa eventos.", "mode",
                        new String[]{"ALWAYS","SMART","OFF"}, new String[]{"Sempre","Inteligente","Manual"});
                toggle("Mundo local", "Gravar jogadores no singleplayer e LAN.", "integrated");
                toggle("Todos os jogadores", "Ativar câmeras automaticamente.", "all");
                field("Jogadores", "UUIDs separados por vírgula.", "players");
                field("Limite em segundos", "Zero mantém a gravação contínua.", "maxSeconds");
                action("Carregar perfil SMP", () -> {
                    settings.putAll(Policy.smp(settings)); message = "Perfil preparado. Aplique para salvar.";
                    clearAndInit();
                });
            }
            case VOICE -> {
                boolean silent = !Boolean.parseBoolean(settings.getProperty("voiceAll"))
                        && settings.getProperty("voice", "").isBlank();
                heading("Gravação de voz", silent ? "Voz desativada. Ative Voz de todos ou informe os UUIDs."
                        : "Os jogadores recebem um aviso de gravação.");
                toggle("Voz de todos", "Inclui os jogadores autorizados pelo servidor.", "voiceAll");
                toggle("Grupos privados", "Inclui conversas recebidas no grupo.", "groups");
                field("UUIDs de voz", "Usados quando Voz de todos está desligada.", "voice");
            }
            case EVENTS -> {
                heading("Janela do clipe", "Defina quanto tempo guardar ao disparar.");
                choice("Histórico", "Segundos anteriores ao evento.", "previous",
                        new String[]{"30","60","120"}, new String[]{"30 s","60 s","120 s"});
                field("Após o evento", "Duração em segundos.", "after");
                field("Combate mínimo", "Segundos de PvP contínuo.", "combatSeconds");
                heading("Gatilhos", "Selecione os eventos que salvam clipes.");
                event("death","Morte","Quando um jogador morre.");
                event("kill","Eliminação","Quando um jogador elimina outro.");
                event("combat","Combate","Após atingir a duração mínima.");
                event("dimension","Dimensão","Ao mudar de mundo.");
                event("join","Entrada","Quando um jogador entra.");
                event("leave","Saída","Quando um jogador sai.");
                event("travel","Deslocamento","Ao percorrer a distância definida.");
                event("region","Região","Ao entrar na área configurada.");
                event("rare","Chefes","Ao derrotar o dragão ou Wither.");
                heading("Manual", "/take clip e /take mark sempre disponíveis.");
            }
            case REGION -> {
                heading("Área de interesse", "A entrada na área pode disparar um clipe.");
                field("Dimensão", "Exemplo minecraft:overworld.", "dimension");
                field("Centro X", "Coordenada em blocos.", "x");
                field("Centro Z", "Coordenada em blocos.", "z");
                field("Raio", "Zero desativa a área.", "radius");
                field("Deslocamento", "Distância por segundo em blocos.", "distance");
            }
            case STORAGE -> {
                heading("Compressão", "Mudanças no codec valem no próximo mundo.");
                toggle("Zstandard", "Reduz o tamanho dos chunks internos.", "zstd");
                toggle("Medir custos", "Ativa a coleta de métricas do Take.", "profile");
                heading("Retenção", "Limites removem sessões antigas concluídas.");
                field("Dias", "Zero desativa o limite por idade.", "days");
                field("Armazenamento em GiB", "Zero desativa a meta de espaço.", "gib");
                field("Sessões por jogador", "Zero desativa o limite por jogador.", "perPlayer");
                heading("Atenção", "A limpeza automática ocorre ao iniciar.");
            }
            case LIBRARY, RECOVERY -> library();
            case HEALTH -> {
                fetch();
                heading("Saúde local", "Dados desta instalação.");
                heading("Armazenamento", disk/1048576 + " MiB • " + entries.size() + " sessões");
                heading("Métricas", Diagnostics.status);
                action("Gerar relatório de custos", () -> Thread.startVirtualThread(() -> {
                    try {
                        Files.createDirectories(Take.ROOT);
                        Files.writeString(Take.ROOT.resolve("costs.csv"), Costs.report());
                        client.execute(() -> message = "Relatório salvo em replays-private/costs.csv");
                    } catch (Exception ex) { client.execute(() -> message = "Erro ao salvar relatório"); }
                }));
                action("Abrir pasta de gravações", () -> {
                    if (Files.isDirectory(Take.ROOT)) net.minecraft.util.Util.getOperatingSystem().open(Take.ROOT.toFile());
                    else message = "A pasta ainda não existe.";
                });
            }
        }
    }

    private void navigate(Page next) {
        page = next; scroll = 0; listPage = 0; confirming = false; message = "";
        clearAndInit();
    }

    private void library() {
        fetch();
        verify = page == Page.RECOVERY;
        cursor = FlashbackBridge.current();
        current = cursor == null ? null : entries.stream().filter(e -> e.id().equals(cursor.id())).findFirst().orElse(null);
        heading(verify ? "Verificar sessões" : "Biblioteca local", loading ? "Carregando sessões…" :
                entries.size() + " sessões • " + disk/1048576 + " MiB");
        int at = row(30);
        if (visible(at, 24)) {
            var input = addDrawableChild(new TextFieldWidget(textRenderer, x, at, w, 22, Text.literal("Buscar replays")));
            input.setMaxLength(256);
            input.setText(query);
            input.setPlaceholder(Text.literal("Jogador, data ou evento…"));
            input.setChangedListener(value -> query = value);
            input.setTooltip(Tooltip.of(Text.literal("Também aceita dimensão, região e min=30 ou max=120.")));
        }
        action("Buscar", () -> { listPage = 0; scroll = 0; clearAndInit(); });
        var list = entries.stream().filter(e -> e.matches(query))
                .filter(e -> !sync || verify || current == null || e.at(current, cursor.tick()) >= 0).toList();
        int pages = Math.max(1,(list.size()+5)/6);
        listPage = Math.min(listPage,pages-1);
        for (int i=0; i<6 && listPage*6+i<list.size(); i++) {
            var entry = list.get(listPage*6+i);
            int pos = row(38);
            if (!visible(pos, 35)) continue;
            bands.add(new Band(pos, 35, 68, ""));
            label(x+5,pos+3,entry.name(),0xffffffff,w-78);
            label(x+5,pos+16,entry.date()+" • "+entry.ticks()/20+" s"+(entry.partial()?" • parcial":""),0xffcccccc,w-78);
            button(x+w-68,pos+4,68,25,verify?"Verificar":"Abrir", () -> select(entry));
        }
        if (list.isEmpty() && !loading) heading("Nenhum replay encontrado", "Altere a busca ou grave uma sessão.");
        action("Página "+(listPage+1)+" / "+pages+"   • próxima", () -> {
            listPage = (listPage+1)%pages; scroll=0; clearAndInit();
        });
        if (current != null && !verify) action(sync ? "Mesmo tick: ligado" : "Mesmo tick: desligado", () -> {
            sync = !sync; listPage=0; clearAndInit();
        });
        if (verify) action("Histórico de recuperação", () -> {
            Path log = Take.ROOT.resolve("recovery.log");
            if (Files.exists(log)) net.minecraft.util.Util.getOperatingSystem().open(log.toFile());
            else message = "Sem ocorrências.";
        });
    }

    private void save() {
        try {
            if (admin == null || client.getNetworkHandler() != admin || !permitted(admin)) return;
            admin.sendPacket(new CustomPayloadC2SPacket(AdminPayload.encode(settings)));
            client.setScreen(parent);
        } catch (Exception ex) { message = "Confira " + ex.getMessage(); }
    }

    @Override protected void init() {
        labels.clear();
        bands.clear();
        apply = null;
        x = 8;
        w = Math.min(width-20, 420);
        bottom = height-50;
        int tabX = x;
        int tabY = 8;
        for (Page p : pages) {
            int tabWidth = textRenderer.getWidth(p.title)+14;
            if (tabX+tabWidth > x+w && tabX != x) {
                tabX = x;
                tabY += 20;
            }
            var b = button(tabX,tabY,tabWidth,18,p.title, () -> navigate(p));
            b.selected = page == p;
            b.active = !confirming;
            tabX += tabWidth+2;
        }
        contentTop = tabY+24;
        if (confirming) {
            button(x,contentTop,w,21,"Descartar alterações e sair", () -> client.setScreen(parent));
            button(x,contentTop+23,w,21,"Continuar editando", () -> { confirming=false; clearAndInit(); });
        } else {
            rowY = contentTop;
            scroll = Math.max(0,scroll);
            content();
            maxScroll = Math.max(0,rowY-bottom);
            if (scroll > maxScroll) { scroll=maxScroll; clearAndInit(); return; }
        }
        button(width-80,height-28,72,20,confirming?"Cancelar":"Voltar", () -> {
            if (confirming) { confirming=false; clearAndInit(); } else close();
        });
        if (admin != null && !confirming) {
            button(width-228,height-28,72,20,"Padrões", () -> {
                settings.putAll(Policy.DEFAULTS); message="Padrões preparados. Aplique para salvar."; clearAndInit();
            });
            apply = button(width-154,height-28,72,20,"Aplicar",this::save);
            apply.active = dirty();
        }
    }

    @Override public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (!confirming && mx >= x && mx < x+w+6 && my >= contentTop && my < bottom && maxScroll > 0) {
            int next = Math.clamp(scroll-(int)Math.signum(vertical)*23,0,maxScroll);
            if (next != scroll) { scroll=next; clearAndInit(); }
            return true;
        }
        return super.mouseScrolled(mx,my,horizontal,vertical);
    }

    @Override public void renderBackground(DrawContext ctx, int mx, int my, float delta) {
        // Screen.render calls this before drawing widgets. Its default blur also
        // affects anything we drew before super.render, including our labels.
    }

    @Override public void render(DrawContext ctx, int mx, int my, float delta) {
        if (client.world == null) ctx.fill(0,0,width,height,0xff242424);
        for (Band b : bands) {
            ctx.fill(x,b.y,x+w,b.y+b.height,0xb8000000);
        }
        for (Label l : labels)
            if (l.width > 0) ctx.drawTextWithShadow(textRenderer,textRenderer.trimToWidth(l.text,l.width),l.x,l.y,l.color);
        String status = confirming ? "" : !message.isEmpty() ? message : dirty() ? "Alterações pendentes" : "";
        if (!status.isEmpty()) {
            String text = textRenderer.trimToWidth(status, width-24);
            int statusY = height-46;
            ctx.fill(x,statusY-2,x+textRenderer.getWidth(text)+8,statusY+9,0xdd000000);
            ctx.drawTextWithShadow(textRenderer,text,x+4,statusY,0xffffffff);
        }
        if (!confirming && maxScroll > 0) {
            int track = bottom-contentTop;
            int thumb = Math.max(8, track*track/(track+maxScroll));
            int pos = (track-thumb)*scroll/maxScroll;
            ctx.fill(x+w+2,contentTop,x+w+4,bottom,0x99000000);
            ctx.fill(x+w+2,contentTop+pos,x+w+4,contentTop+pos+thumb,0xffbbbbbb);
        }
        super.render(ctx,mx,my,delta);
        if (!confirming) {
            for (Band b : bands) {
                if (!b.help.isEmpty() && mx >= x && mx < x+w-b.controlWidth && my >= b.y && my < b.y+b.height) {
                    ctx.drawTooltip(textRenderer, Text.literal(b.help), mx, my);
                    break;
                }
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

}
