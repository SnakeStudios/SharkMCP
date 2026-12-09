package net.snakestudios.sharkmcp.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla's AbstractContainerScreen.tick() calls Minecraft.player.isAlive() without a null
 * check. A proxy transfer or a disconnect can leave the player null while an inventory
 * or chest screen is still open, which crashes the game on the next tick. Skip the tick
 * in that state; the mod closes the stale screen on the next client tick.
 */
@Mixin(AbstractContainerScreen.class)
abstract class HandledScreenMixin {
	@Inject(method = "tick", at = @At("HEAD"), cancellable = true)
	private void sharkmcp$skipTickWithoutPlayer(CallbackInfo ci) {
		if (Minecraft.getInstance().player == null) ci.cancel();
	}
}
