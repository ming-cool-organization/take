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
        HOME("Visão geral", "Estado do Take e ações rápidas"),
        RECORD("Gravação", "Quem gravar e quando iniciar"),
        VOICE("Voz", "Áudio de proximidade e grupos"),
        EVENTS("Eventos", "Gatilhos e duração dos clipes"),
        REGION("Regiões", "Área de interesse no mundo"),
        STORAGE("Armazenamento", "Compressão e retenção"),
        LIBRARY("Replays", "Encontre e abra gravações"),
        HEALTH("Diagnóstico", "Métricas e relatórios"),
        RECOVERY("Recuperação", "Verificação de gravações");
        final String title, subtitle;
        Page(String title, String subtitle) { this.title = title; this.subtitle = subtitle; }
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
    private int left, top, panelW, panelH, side, x, y, w, bottom, rowY, scroll, maxScroll, listPage;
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
        if (dirty() && !confirming) { confirming = true; clearAndInit(); return; }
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
        if (y >= top + 52 && y + 9 <= bottom) labels.add(new Label(x, y, text, color, width));
    }

    private void settingLabels(int at, String title, String help, int controlWidth, int height) {
        bands.add(new Band(at, height, controlWidth, help));
        int available = w - controlWidth - 12;
        label(x+4, at+3, title, 0xffe5edf1, available);
        label(x+4, at+16, help, 0xffa9bac4, available);
    }

    // Rows are rebuilt on scroll. Their values remain in the draft.
    private int row(int height) {
        int at = rowY - scroll;
        rowY += height;
        return at;
    }

    private boolean visible(int at, int height) { return at >= top+52 && at+height <= bottom; }
    private void heading(String title, String description) {
        int at = row(34);
        label(x, at+2, title, 0xff83dcd5);
        label(x, at+15, description, 0xffa9bac4);
    }

    private void toggle(String label, String help, String key) {
        int at = row(37);
        if (!visible(at, 34)) return;
        boolean on = Boolean.parseBoolean(settings.getProperty(key));
        settingLabels(at, label, help, 66, 34);
        var b = button(x+w-66, at+3, 66, 24, on ? "Ligado" : "Desligado", () -> {
            settings.setProperty(key, Boolean.toString(!on)); clearAndInit();
        });
        b.selected = on;
    }

    private void choice(String title, String help, String key, String[] values, String[] names) {
        int at = row(39);
        if (!visible(at, 36)) return;
        int index = Arrays.asList(values).indexOf(settings.getProperty(key));
        int bw = Math.min(100, w/3);
        settingLabels(at, title, help, bw, 36);
        button(x+w-bw, at+3, bw, 26, names[Math.max(0,index)], () -> {
            settings.setProperty(key, values[(index+1)%values.length]); clearAndInit();
        }).selected = true;
    }

    private void field(String title, String help, String key) {
        int at = row(39);
        if (!visible(at, 36)) return;
        int bw = Math.min(150, w/3);
        settingLabels(at, title, help, bw, 36);
        var input = addDrawableChild(new TextFieldWidget(textRenderer, x+w-bw, at+4, bw, 22, Text.literal(title)));
        input.setMaxLength(key.equals("players") || key.equals("voice") ? 8192 : 128);
        input.setText(settings.getProperty(key, ""));
        input.setChangedListener(value -> {
            settings.setProperty(key, value);
            if (apply != null) apply.active = dirty();
        });
        input.setTooltip(Tooltip.of(Text.literal(help)));
    }

    private void event(String key, String title, String help) {
        int at = row(36);
        if (!visible(at, 34)) return;
        var enabled = Policy.list(settings.getProperty("triggers"));
        boolean on = enabled.contains(key);
        settingLabels(at, title, help, 66, 34);
        button(x+w-66, at+3, 66, 24, on ? "Ligado" : "Desligado", () -> {
            if (on) enabled.remove(key); else enabled.add(key);
            settings.setProperty("triggers", String.join(",", enabled));
            clearAndInit();
        }).selected = on;
    }

    private void action(String title, Runnable run) {
        int at = row(28);
        if (visible(at, 26)) button(x, at, w, 25, title, run);
    }

    private void content() {
        switch (page) {
            case HOME -> {
                heading("Configuração do servidor", "Escolha um perfil para começar.");
                action("Usar perfil SMP", () -> {
                    settings.putAll(Policy.smp(settings));
                    message = "Perfil SMP preparado. Aplique para salvar.";
                    navigate(Page.RECORD);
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
                heading("Gravação de voz", "Os jogadores recebem um aviso de gravação.");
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
            label(x+5,pos+3,entry.name(),0xffe5edf1);
            label(x+5,pos+16,entry.date()+" • "+entry.ticks()/20+" s"+(entry.partial()?" • parcial":""),0xffa9bac4);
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
        panelW = Math.min(width-12, 720);
        panelH = Math.min(height-12, 420);
        left = (width-panelW)/2;
        top = (height-panelH)/2;
        side = Math.min(126, Math.max(82,panelW/5));
        x = left+side+16;
        w = panelW-side-28;
        bottom = top+panelH-40;
        int navY = top+49;
        int navHeight = Math.min(26, Math.max(15,(panelH-90)/pages.size()));
        for (Page p : pages) {
            var b = button(left+6,navY,side-10,navHeight-2,p.title, () -> navigate(p));
            b.selected = page == p;
            b.active = !confirming;
            navY += navHeight;
        }
        if (confirming) {
            button(x,top+75,w,26,"Descartar alterações e sair", () -> client.setScreen(parent));
            button(x,top+106,w,26,"Continuar editando", () -> { confirming=false; clearAndInit(); });
        } else {
            rowY = top+57;
            scroll = Math.max(0,scroll);
            content();
            maxScroll = Math.max(0,rowY-bottom);
            if (scroll > maxScroll) { scroll=maxScroll; clearAndInit(); return; }
        }
        button(left+6,top+panelH-31,side-10,23,confirming?"Cancelar":"Voltar", () -> {
            if (confirming) { confirming=false; clearAndInit(); } else close();
        });
        if (admin != null && !confirming) {
            button(left+panelW-222,top+panelH-31,94,23,"Padrões", () -> {
                settings.putAll(Policy.DEFAULTS); message="Padrões preparados. Aplique para salvar."; clearAndInit();
            });
            var b = button(left+panelW-120,top+panelH-31,108,23,"Aplicar",this::save);
            apply = b; b.primary = true; b.active = dirty();
        }
    }

    @Override public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (!confirming && mx >= x && mx < x+w && my >= top+52 && my < bottom && maxScroll > 0) {
            int next = Math.clamp(scroll-(int)Math.signum(vertical)*36,0,maxScroll);
            if (next != scroll) { scroll=next; clearAndInit(); }
            return true;
        }
        return super.mouseScrolled(mx,my,horizontal,vertical);
    }

    @Override public void render(DrawContext ctx, int mx, int my, float delta) {
        ctx.fill(0,0,width,height,0x990b141b);
        ctx.fill(left,top,left+panelW,top+panelH,0xff14212a);
        ctx.fill(left,top,left+panelW,top+2,0xffc79b55);
        ctx.fill(left,top+39,left+side,top+panelH-36,0xff1a2731);
        ctx.fill(left,top+38,left+panelW,top+39,0xff344650);
        ctx.fill(left,top+panelH-37,left+panelW,top+panelH-36,0xff344650);
        ctx.fill(left+7,top+7,left+side-7,top+32,0xff263640);
        ctx.fill(left+7,top+7,left+9,top+32,0xffc79b55);
        ctx.drawText(textRenderer,"TAKE",left+15,top+15,0xffe5bf79,false);
        ctx.drawText(textRenderer,page.title,x,top+7,0xfff0f5f6,false);
        String subtitle = message.isEmpty() ? page.subtitle : message;
        ctx.drawText(textRenderer,textRenderer.trimToWidth(subtitle,w),x,top+21,
                message.isEmpty()?0xffa9bac4:0xffffcf7c,false);
        for (Band b : bands) {
            ctx.fill(x,b.y,x+w,b.y+b.height,0xff1c2a34);
            ctx.fill(x,b.y+b.height-1,x+w,b.y+b.height,0xff30414b);
        }
        for (Label l : labels)
            if (l.width > 0) ctx.drawText(textRenderer,textRenderer.trimToWidth(l.text,l.width),l.x,l.y,l.color,false);
        String status = !message.isEmpty() ? message : dirty() ? "Alterações pendentes" : maxScroll > 0 ? "Role para ver mais opções" : "";
        int statusWidth = admin == null ? panelW-side-18 : panelW-side-240;
        ctx.drawText(textRenderer,textRenderer.trimToWidth(status,Math.max(0,statusWidth)),
                left+side+8,top+panelH-23,dirty()?0xffffcf7c:0xffa9bac4,false);
        if (maxScroll > 0) {
            int track = Math.max(1,bottom-top-54);
            int pos = (int)((long)(track-16)*scroll/maxScroll);
            ctx.fill(left+panelW-5,top+52+pos,left+panelW-3,top+68+pos,0xff64d9d0);
        }
        super.render(ctx,mx,my,delta);
        if (!confirming) {
            for (Band b : bands) {
                if (mx >= x && mx < x+w-b.controlWidth && my >= b.y && my < b.y+b.height) {
                    ctx.drawTooltip(textRenderer, Text.literal(b.help), mx, my);
                    break;
                }
            }
            for (int i=0, ny=top+49; i<pages.size(); i++) {
                int nh = Math.min(26, Math.max(15,(panelH-90)/pages.size()));
                if (mx >= left+6 && mx < left+side-4 && my >= ny && my < ny+nh-2) {
                    Page p = pages.stream().skip(i).findFirst().orElseThrow();
                    ctx.drawTooltip(textRenderer, Text.literal(p.subtitle), mx, my);
                    break;
                }
                ny += nh;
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
