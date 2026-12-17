package dev.take;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.PressableWidget;
import net.minecraft.client.gui.screen.narration.NarrationMessageBuilder;
import net.minecraft.text.Text;

/** A compact, keyboard-navigable button for the settings screen. */
final class TakeButton extends PressableWidget {
    private final Runnable action;
    boolean selected;
    Boolean checked;

    TakeButton(int x, int y, int width, int height, String label, Runnable action) {
        super(x, y, width, height, Text.literal(label));
        this.action = action;
    }

    @Override public void onPress() { action.run(); }

    @Override protected void appendClickableNarrations(NarrationMessageBuilder builder) {
        appendDefaultNarrations(builder);
    }

    @Override protected void renderWidget(DrawContext ctx, int mouseX, int mouseY, float delta) {
        boolean highlighted = active && (isHovered() || isFocused());
        int background = highlighted ? 0xdd484848 : selected ? 0xdd303030 : 0xb8000000;
        ctx.fill(getX(), getY(), getRight(), getBottom(), background);
        if (isFocused()) ctx.drawBorder(getX(), getY(), getWidth(), getHeight(), 0xffffffff);
        if (selected) ctx.fill(getX(), getBottom()-1, getRight(), getBottom(), 0xffdddddd);

        if (checked != null) {
            int x = getRight()-17;
            int y = getY()+(getHeight()-10)/2;
            ctx.drawBorder(x, y, 10, 10, 0xffeeeeee);
            if (checked) ctx.fill(x+2, y+2, x+8, y+8, 0xffeeeeee);
            return;
        }
        var font = MinecraftClient.getInstance().textRenderer;
        String label = font.trimToWidth(getMessage().getString(), getWidth()-8);
        ctx.drawCenteredTextWithShadow(font, label, getX()+getWidth()/2, getY()+(getHeight()-8)/2,
                active ? 0xffffffff : 0xff999999);
    }
}
