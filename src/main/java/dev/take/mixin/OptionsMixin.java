package dev.take.mixin;

import dev.take.TakeScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.OptionsScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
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
        addDrawableChild(ButtonWidget.builder(Text.literal("Take"), b -> TakeScreen.open(client, this))
                .dimensions(6, 5, 52, 20).build());
    }
}
