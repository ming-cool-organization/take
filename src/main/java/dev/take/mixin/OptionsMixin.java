package dev.take.mixin;

import dev.take.TakeScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.OptionsScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(OptionsScreen.class)
abstract class OptionsMixin extends Screen {
    protected OptionsMixin(Text title) { super(title); }
    @Inject(method = "init", at = @At("TAIL"))
    private void take$options(CallbackInfo ci) {
        if (!TakeScreen.available(client)) return;
        int bx = 6, by = 5, bw = 52, bh = 20;
        for (int tries = 0; tries < 6; tries++) {
            final int x = bx, y = by;
            boolean overlap = children().stream().anyMatch(e -> e instanceof ClickableWidget w
                    && x < w.getRight() && x + bw > w.getX() && y < w.getBottom() && y + bh > w.getY());
            if (!overlap) break;
            bx += bw + 4;
            if (bx + bw > width - 6) { bx = 6; by += bh + 4; }
        }
        addDrawableChild(ButtonWidget.builder(Text.literal("Take"), b -> TakeScreen.open(client, this))
                .dimensions(bx, by, bw, bh).build());
    }
}
