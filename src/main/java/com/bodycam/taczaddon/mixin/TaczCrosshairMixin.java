package com.bodycam.taczaddon.mixin;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiGraphics.class)
public class TaczCrosshairMixin {

    // Блокируем отрисовку любой текстуры прицела из TACZ прямо на уровне рендера GUI
    @Inject(method = "blit(Lnet/minecraft/resources/ResourceLocation;IIIIII)V", at = @At("HEAD"), cancellable = true)
    private void onBlit7(ResourceLocation atlasLocation, int x, int y, int uOffset, int vOffset, int uWidth, int vHeight, CallbackInfo ci) {
        if (atlasLocation != null && atlasLocation.getNamespace().equals("tacz") && atlasLocation.getPath().contains("crosshair")) {
            ci.cancel();
        }
    }

    @Inject(method = "blit(Lnet/minecraft/resources/ResourceLocation;IIFFIIII)V", at = @At("HEAD"), cancellable = true)
    private void onBlit9(ResourceLocation atlasLocation, int x, int y, float uOffset, float vOffset, int width, int height, int textureWidth, int textureHeight, CallbackInfo ci) {
        if (atlasLocation != null && atlasLocation.getNamespace().equals("tacz") && atlasLocation.getPath().contains("crosshair")) {
            ci.cancel();
        }
    }
}
