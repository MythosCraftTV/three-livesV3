package com.example.threelives;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.world.damagesource.DamageSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class ThreeLivesMod implements ModInitializer {
	private static final Logger LOG = LoggerFactory.getLogger("three_lives");

	private static final int START_LIVES = 3;
	private static final int MAX_LIVES = 10;
	private static final int COMBAT_TICKS = 60 * 20;
	private static final String BAN_REASON =
			"Du hast alle deine Herzen verloren und bist damit aus dem Projekt ausgeschieden!";

	// Zeichen und Breiten aus dem Resourcepack
	private static final String HEART_FULL = "\uE300";
	private static final String HEART_EMPTY = "\uE301";
	private static final int HEART_WIDTH = 12;
	private static final int LETTER_WIDTH = 6;

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("three_lives.json");

	/** Inhalt der config/three_lives.json */
	private static final class Data {
		/** true = auch der Angreifer kommt in den Kampf */
		boolean attackerAlsoInCombat = false;
		/** eigene Herz-Grafik (nur wenn in server.properties ein Resourcepack eingetragen ist) */
		boolean useCustomHearts = true;
		Map<String, Entry> players = new LinkedHashMap<>();
	}

	private static final class Entry {
		String name;
		int lives = START_LIVES;
	}

	private record Combat(int endTick, UUID opponent, String opponentName) {
	}

	private static Data data = new Data();
	private static final Map<UUID, Combat> COMBAT = new HashMap<>();
	private static final List<ServerPlayer> TO_KICK = new ArrayList<>();
	private static boolean stopping = false;

	@Override
	public void onInitialize() {
		ServerLifecycleEvents.SERVER_STARTING.register(server -> {
			stopping = false;
			COMBAT.clear();
			TO_KICK.clear();
			load();
		});
		// Beim Server-Stopp darf niemand als "Combat-Logger" bestraft werden
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			stopping = true;
			COMBAT.clear();
			save();
		});

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			ServerPlayer player = handler.player;
			Entry entry = entry(player.nameAndId());
			// 0 Leben und trotzdem hier: ein Admin hat /pardon benutzt
			if (entry.lives <= 0) {
				entry.lives = 1;
			}
			save();
			showHud(server, player);
		});

		// Wird nur aufgerufen, wenn der Spieler den Treffer überlebt
		ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damage, blocked) -> {
			if (entity instanceof ServerPlayer victim
					&& source.getEntity() instanceof ServerPlayer attacker
					&& attacker != victim) {
				MinecraftServer server = victim.level().getServer();
				tag(server, victim, attacker);
				if (data.attackerAlsoInCombat) {
					tag(server, attacker, victim);
				}
			}
		});

		ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
			if (entity instanceof ServerPlayer player) {
				onDeath(player, source);
			}
		});

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			for (ServerPlayer player : TO_KICK) {
				player.connection.disconnect(Component.literal(BAN_REASON));
			}
			TO_KICK.clear();

			int now = server.getTickCount();
			COMBAT.values().removeIf(combat -> combat.endTick() <= now);

			if (now % 5 == 0) {
				for (ServerPlayer player : server.getPlayerList().getPlayers()) {
					showHud(server, player);
				}
			}
		});

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				registerCommands(dispatcher));
	}

	// ---------------------------------------------------------------- Kampf & Tod

	private static void tag(MinecraftServer server, ServerPlayer player, ServerPlayer opponent) {
		boolean isNew = !COMBAT.containsKey(player.getUUID());
		COMBAT.put(player.getUUID(), new Combat(server.getTickCount() + COMBAT_TICKS,
				opponent.getUUID(), opponent.nameAndId().name()));
		if (isNew) {
			player.sendSystemMessage(Component.literal("Du bist im Kampf! Nicht ausloggen.")
					.withStyle(ChatFormatting.RED));
			showHud(server, player);
		}
	}

	private static void onDeath(ServerPlayer player, DamageSource source) {
		Combat combat = COMBAT.remove(player.getUUID());

		String killer = null;
		if (source.getEntity() instanceof ServerPlayer attacker && attacker != player) {
			killer = attacker.nameAndId().name(); // zählt auch beim One-Hit
		} else if (combat != null) {
			killer = combat.opponentName(); // z. B. Sturz oder Lava während des Kampfes
		}

		if (killer == null) {
			return; // Tod außerhalb des Kampfes: kein Herz weg
		}

		MinecraftServer server = player.level().getServer();
		NameAndId id = player.nameAndId();
		server.getPlayerList().broadcastSystemMessage(Component.literal(
				id.name() + " wurde im Kampf von " + killer + " besiegt").withStyle(ChatFormatting.RED), false);
		setLives(server, id, entry(id).lives - 1);
	}

	/** Wird vom DisconnectMixin aufgerufen. */
	public static void onLogout(ServerPlayer player) {
		if (stopping || !COMBAT.containsKey(player.getUUID()) || !player.isAlive()) {
			return;
		}
		player.kill(player.level()); // löst AFTER_DEATH aus
	}

	// ---------------------------------------------------------------- Leben

	private static Entry entry(NameAndId id) {
		Entry entry = data.players.computeIfAbsent(id.id().toString(), key -> new Entry());
		entry.name = id.name();
		return entry;
	}

	private static void setLives(MinecraftServer server, NameAndId id, int lives) {
		Entry entry = entry(id);
		int before = entry.lives;
		entry.lives = Math.max(0, Math.min(MAX_LIVES, lives));
		save();

		ServerPlayer online = server.getPlayerList().getPlayer(id.id());
		if (entry.lives == 0) {
			server.getPlayerList().getBans().add(
					new UserBanListEntry(id, new Date(), "Three Lives", null, BAN_REASON));
			COMBAT.remove(id.id());
			if (online != null) {
				TO_KICK.add(online); // Kick erst am Tick-Ende
			}
		} else {
			if (before == 0) {
				server.getPlayerList().getBans().remove(id);
			}
			if (online != null) {
				showHud(server, online);
			}
		}
	}

	// ---------------------------------------------------------------- Anzeige

	private static void showHud(MinecraftServer server, ServerPlayer player) {
		int lives = entry(player.nameAndId()).lives;
		Combat combat = COMBAT.get(player.getUUID());
		String timer = null;
		if (combat != null) {
			int seconds = (combat.endTick() - server.getTickCount() + 19) / 20;
			timer = "<Im Kampf - " + seconds + " sec>";
		}
		boolean custom = data.useCustomHearts && server.getServerResourcePack().isPresent();
		Component hud = custom ? customHud(lives, timer) : textHud(lives, timer);
		player.connection.send(new ClientboundSetActionBarTextPacket(hud));
	}

	/** Ohne Resourcepack: rote und dunkelgraue Herzen, Timer links daneben. */
	private static Component textHud(int lives, String timer) {
		MutableComponent text = Component.empty();
		if (timer != null) {
			text.append(Component.literal(timer + "   ").withStyle(ChatFormatting.RED));
		}
		for (int i = 0; i < Math.max(START_LIVES, lives); i++) {
			if (i > 0) {
				text.append(" ");
			}
			text.append(Component.literal("\u2764")
					.withStyle(i < lives ? ChatFormatting.RED : ChatFormatting.DARK_GRAY));
		}
		return text;
	}

	/** Mit Resourcepack: deine Grafik, der Timer steht über den Herzen. */
	private static Component customHud(int lives, String timer) {
		Style style = Style.EMPTY
				.withFont(new FontDescription.Resource(Identifier.fromNamespaceAndPath("three_lives", "hud")))
				.withColor(0xFFFFFF);

		int count = Math.max(START_LIVES, lives);
		StringBuilder hearts = new StringBuilder();
		for (int i = 0; i < count; i++) {
			hearts.append(i < lives ? HEART_FULL : HEART_EMPTY);
		}
		if (timer == null) {
			return Component.literal(hearts.toString()).setStyle(style.withShadowColor(0));
		}

		int textWidth = timer.length() * LETTER_WIDTH;
		int heartsWidth = count * HEART_WIDTH;
		// erst den Text, dann zurückspringen und die Herzen mittig darunter zeichnen
		return Component.empty()
				.append(Component.literal(timer).setStyle(style.withColor(0xFF5555)))
				.append(Component.literal(space(-(textWidth + heartsWidth) / 2)).setStyle(style))
				.append(Component.literal(hearts.toString()).setStyle(style.withShadowColor(0)))
				.append(Component.literal(space((textWidth - heartsWidth) / 2)).setStyle(style));
	}

	/** Baut eine Verschiebung aus den Abstands-Zeichen U+F801.. (negativ) und U+F811.. (positiv). */
	private static String space(int pixels) {
		char base = pixels < 0 ? '\uF801' : '\uF811';
		int rest = Math.abs(pixels);
		StringBuilder out = new StringBuilder();
		for (int bit = 7; bit >= 0; bit--) {
			while (rest >= (1 << bit)) {
				out.append((char) (base + bit));
				rest -= 1 << bit;
			}
		}
		return out.toString();
	}

	// ---------------------------------------------------------------- Befehle

	private interface PlayerAction {
		void run(CommandSourceStack source, NameAndId target);
	}

	private static int forEach(CommandContext<CommandSourceStack> ctx, PlayerAction action)
			throws CommandSyntaxException {
		var targets = GameProfileArgument.getGameProfiles(ctx, "spieler");
		for (NameAndId target : targets) {
			action.run(ctx.getSource(), target);
		}
		return targets.size();
	}

	private static void reply(CommandSourceStack source, String text) {
		source.sendSuccess(() -> Component.literal(text), false);
	}

	private static void change(CommandSourceStack source, NameAndId target, int lives) {
		setLives(source.getServer(), target, lives);
		reply(source, target.name() + " hat jetzt " + entry(target).lives + " Herzen.");
	}

	private static int amount(CommandContext<CommandSourceStack> ctx) {
		return IntegerArgumentType.getInteger(ctx, "anzahl");
	}

	private static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("heart")
				// /heart  -> eigene Herzen
				.executes(ctx -> {
					NameAndId self = ctx.getSource().getPlayerOrException().nameAndId();
					reply(ctx.getSource(), "Du hast " + entry(self).lives + " Herzen.");
					return 1;
				})
				.then(Commands.literal("get")
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.executes(ctx -> forEach(ctx, (src, t) ->
										reply(src, t.name() + " hat " + entry(t).lives + " Herzen.")))))
				.then(Commands.literal("list")
						.executes(ctx -> {
							reply(ctx.getSource(), "--- Herzen ---");
							data.players.values().stream()
									.sorted((a, b) -> b.lives - a.lives)
									.forEach(e -> reply(ctx.getSource(), e.name + ": "
											+ (e.lives == 0 ? "ausgeschieden" : String.valueOf(e.lives))));
							return 1;
						}))
				// Eigenes Herz verschenken
				.then(Commands.literal("transfer")
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.executes(ctx -> {
									CommandSourceStack src = ctx.getSource();
									NameAndId self = src.getPlayerOrException().nameAndId();
									var targets = GameProfileArgument.getGameProfiles(ctx, "spieler");
									NameAndId target = targets.iterator().next();
									int own = entry(self).lives;
									int other = entry(target).lives;
									if (targets.size() != 1 || target.id().equals(self.id()) || own <= 1
											|| other <= 0 || other >= START_LIVES || COMBAT.containsKey(self.id())) {
										src.sendFailure(Component.literal("Nicht möglich: Du brauchst mindestens 2 Herzen, "
												+ "darfst nicht im Kampf sein und das Ziel braucht 1 oder 2 Herzen."));
										return 0;
									}
									setLives(src.getServer(), self, own - 1);
									setLives(src.getServer(), target, other + 1);
									reply(src, "Du hast " + target.name() + " ein Herz geschenkt.");
									return 1;
								})))
				.then(Commands.literal("set").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.then(Commands.argument("anzahl", IntegerArgumentType.integer(0, MAX_LIVES))
										.executes(ctx -> forEach(ctx, (src, t) -> change(src, t, amount(ctx)))))))
				.then(Commands.literal("give").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.then(Commands.argument("anzahl", IntegerArgumentType.integer(1, MAX_LIVES))
										.executes(ctx -> forEach(ctx, (src, t) ->
												change(src, t, entry(t).lives + amount(ctx)))))))
				.then(Commands.literal("remove").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.then(Commands.argument("anzahl", IntegerArgumentType.integer(1, MAX_LIVES))
										.executes(ctx -> forEach(ctx, (src, t) ->
												change(src, t, entry(t).lives - amount(ctx)))))))
				.then(Commands.literal("reset").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.executes(ctx -> forEach(ctx, (src, t) -> change(src, t, START_LIVES)))))
				.then(Commands.literal("revive").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.executes(ctx -> forEach(ctx, (src, t) -> {
									if (entry(t).lives > 0) {
										src.sendFailure(Component.literal(t.name() + " ist nicht ausgeschieden."));
									} else {
										change(src, t, 1);
									}
								}))))
				.then(Commands.literal("endcombat").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("spieler", GameProfileArgument.gameProfile())
								.executes(ctx -> forEach(ctx, (src, t) -> {
									COMBAT.remove(t.id());
									reply(src, "Kampf von " + t.name() + " beendet.");
								})))));
	}

	// ---------------------------------------------------------------- Speichern

	private static void load() {
		data = new Data();
		if (!Files.exists(FILE)) {
			save();
			return;
		}
		try {
			Data loaded = GSON.fromJson(Files.readString(FILE, StandardCharsets.UTF_8), Data.class);
			if (loaded != null && loaded.players != null) {
				data = loaded;
			}
		} catch (IOException | RuntimeException e) {
			// Lieber abbrechen als alle Leben still zurückzusetzen
			throw new IllegalStateException("config/three_lives.json ist kaputt, bitte prüfen!", e);
		}
	}

	private static void save() {
		try {
			Files.createDirectories(FILE.getParent());
			Path tmp = FILE.resolveSibling("three_lives.json.tmp");
			Files.writeString(tmp, GSON.toJson(data), StandardCharsets.UTF_8);
			Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			LOG.error("Konnte {} nicht speichern", FILE, e);
		}
	}
}
