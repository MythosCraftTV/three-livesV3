package com.example.threelives.mixin;

import com.example.threelives.ThreeLivesMod;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Läuft beim Verlassen auf dem Server-Thread, bevor der Spieler gespeichert wird. */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class DisconnectMixin {
	@Shadow
	public ServerPlayer player;

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void threeLives$combatLogout(DisconnectionDetails details, CallbackInfo ci) {
		ThreeLivesMod.onLogout(this.player);
	}
}
