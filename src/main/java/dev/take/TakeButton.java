package dev.take;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.PressableWidget;
import net.minecraft.client.gui.screen.narration.NarrationMessageBuilder;
import net.minecraft.text.Text;

/** A keyboard-navigable button using the same colors as the Take panel. */
final class TakeButton extends PressableWidget {
    private final Runnable action;
    boolean selected, primary;

    TakeButton(int x, int y, int width, int height, String label, Runnable action) {
        super(x, y, width, height, Text.literal(label));
        this.action = action;
    }

    @Override public void onPress() { action.run(); }

    @Override protected void appendClickableNarrations(NarrationMessageBuilder builder) {
        appendDefaultNarrations(builder);
    }

    @Override protected void renderWidget(DrawContext ctx, int mouseX, int mouseY, float delta) {
        boolean hover = isHovered() || isFocused();
        int bg = primary ? 0xff277b82 : selected ? 0xff294953 :
                hover && active ? 0xff31434e : 0xff202d37;
        if (!active) bg = 0xff1a252e;
        ctx.fill(getX(), getY(), getRight(), getBottom(), bg);
        if (selected || primary || hover && active)
            ctx.fill(getX(), getY(), getX()+2, getBottom(), 0xff64d9d0);
        var font = MinecraftClient.getInstance().textRenderer;
        String label = font.trimToWidth(getMessage().getString(), getWidth()-12);
        ctx.drawText(font, label, getX()+6, getY()+(getHeight()-8)/2,
                active ? 0xffe7eff2 : 0xff75858f, false);
    }
}
