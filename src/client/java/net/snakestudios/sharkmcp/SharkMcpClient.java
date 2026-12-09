package net.snakestudios.sharkmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.brigadier.tree.CommandNode;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.resources.RegistryOps;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.Scoreboard;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class SharkMcpClient implements ClientModInitializer {
	static SharkMcpClient instance;

	private final ActionQueue actions = new ActionQueue();
	private final ArrayDeque<String> chatOut = new ArrayDeque<>();
	private final ArrayDeque<String> chatLog = new ArrayDeque<>();
	private final HeldInput held = new HeldInput();
	private volatile String lastAddress;
	private Motion motion;
	private ClientInput savedInput;
	private HttpServer server;
	private long nextBindAttempt;
	private long lastBindLog;
	private long lastTickError;
	private boolean bindWarned;

	@Override
	public void onInitializeClient() {
		instance = this;
		String init = McpServer.respond("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
		String list = McpServer.respond("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
		if (init == null || !init.contains("\"name\":\"sharkmcp\"") || list == null || !list.contains("\"screenshot\"")) {
			throw new IllegalStateException("mcp self-check failed");
		}
		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, time) -> log(message.getString()));
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) log(message.getString());
		});
		ClientTickEvents.START_CLIENT_TICK.register(this::onStartTick);
		ClientTickEvents.END_CLIENT_TICK.register(this::onEndTick);
		tryBind();
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
			actions.close();
			if (server != null) server.stop(0);
		});
	}

	private void tryBind() {
		try {
			server = McpServer.start();
			bindWarned = false;
		} catch (Exception | LinkageError e) {
			long now = System.currentTimeMillis();
			// A missing jdk.httpserver (a stripped game runtime) will not fix itself.
			nextBindAttempt = e instanceof LinkageError ? Long.MAX_VALUE : now + 10_000L;
			if (!bindWarned) {
				bindWarned = true;
				lastBindLog = now;
				McpServer.LOGGER.error("SharkMCP could not bind 127.0.0.1:{}. Is another client already using it? Retrying.", McpServer.PORT, e);
			} else if (now - lastBindLog > 60_000L) {
				lastBindLog = now;
				McpServer.LOGGER.warn("SharkMCP still could not bind 127.0.0.1:{}", McpServer.PORT);
			}
		}
	}

	String enqueue(Supplier<String> work) throws Exception {
		return actions.enqueue(work);
	}

	byte[] enqueueImage(Supplier<byte[]> work) throws Exception {
		return actions.enqueueValue(work);
	}

	String stop() {
		return actions.stop(() -> onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			cancelConnecting(client);
			release();
			if (motion != null) {
				releaseHold(client, motion);
				motion.done.complete("stopped");
				motion = null;
			}
			return null;
		}));
	}

	String enqueueChat(String message) {
		if (message.length() > 256) throw new IllegalArgumentException("chat message is longer than 256");
		synchronized (chatOut) {
			if (chatOut.size() >= 50) throw new IllegalStateException("chat queue full");
			chatOut.add(message);
			return "queued " + chatOut.size();
		}
	}

	private void onStartTick(Minecraft client) {
		try {
			if (server == null && System.currentTimeMillis() >= nextBindAttempt) tryBind();
			closeOrphanScreen(client);
			remember(client);
			if (motion != null && motion.look) stepLook(client);
			if (held.active && client.player != null) {
				if (client.player.input != held) {
					savedInput = client.player.input;
					client.player.input = held;
				}
			}
			if (motion != null && motion.holdUse && client.options != null) {
				client.options.keyUse.setDown(true);
			}
			if (motion != null && motion.attack) attackTick(client);
		} catch (Throwable t) {
			logTickError(t);
		}
	}

	private void onEndTick(Minecraft client) {
		try {
			closeOrphanScreen(client);
			flushChat(client);
			if (motion == null) return;
			motion.ticks--;
			if (motion.ticks <= 0) {
				Motion finished = motion;
				motion = null;
				releaseHold(client, finished);
				finished.done.complete("ok");
			}
		} catch (Throwable t) {
			logTickError(t);
		}
	}

	/**
	 * A disconnect or server transfer can null the player while an inventory or chest
	 * screen is still open. Vanilla's AbstractContainerScreen.tick() then dereferences the player
	 * and crashes the game, so drop that screen before it is ticked.
	 */
	private static void closeOrphanScreen(Minecraft client) {
		if (client.player == null && currentScreen(client) instanceof AbstractContainerScreen<?>) {
			setScreen(client, new TitleScreen());
		}
	}

	private void logTickError(Throwable t) {
		long now = System.currentTimeMillis();
		if (now - lastTickError < 5000L) return;
		lastTickError = now;
		McpServer.LOGGER.error("SharkMCP tick failed", t);
	}

	private void flushChat(Minecraft client) {
		String message;
		synchronized (chatOut) {
			message = chatOut.poll();
		}
		ClientPacketListener handler = client.getConnection();
		if (message == null || handler == null) {
			if (message != null) {
				synchronized (chatOut) {
					chatOut.addFirst(message);
				}
			}
			return;
		}
		if (message.startsWith("/")) handler.sendCommand(message.substring(1));
		else handler.sendChat(message);
	}

	private void remember(Minecraft client) {
		ServerData info = client.getCurrentServer();
		if (info != null && info.ip != null && !info.ip.isBlank()) lastAddress = info.ip;
	}

	String state() {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			JsonObject json = new JsonObject();
			LocalPlayer player = client.player;
			json.addProperty("connected", player != null && client.getConnection() != null);
			json.addProperty("hudHidden", hudHidden(client));
			Screen screen = currentScreen(client);
			if (screen != null) json.addProperty("screen", screen.getTitle().getString());
			if (client.getCurrentServer() != null) json.addProperty("server", client.getCurrentServer().ip);
			else if (client.isLocalServer()) json.addProperty("server", "singleplayer");
			if (player == null) return json.toString();
			json.addProperty("x", player.getX());
			json.addProperty("y", player.getY());
			json.addProperty("z", player.getZ());
			json.addProperty("yaw", player.getYRot());
			json.addProperty("pitch", player.getXRot());
			json.addProperty("health", player.getHealth());
			json.addProperty("maxHealth", player.getMaxHealth());
			json.addProperty("food", player.getFoodData().getFoodLevel());
			json.addProperty("saturation", player.getFoodData().getSaturationLevel());
			json.addProperty("air", player.getAirSupply());
			json.addProperty("level", player.experienceLevel);
			json.addProperty("xp", player.experienceProgress);
			json.addProperty("totalXp", player.totalExperience);
			json.addProperty("onGround", player.onGround());
			json.addProperty("selectedSlot", player.getInventory().getSelectedSlot());
			if (client.level != null) json.addProperty("dimension", client.level.dimension().identifier().toString());
			if (client.gameMode != null) json.addProperty("gameMode", client.gameMode.getPlayerMode().getName());
			return json.toString();
		});
	}

	String inventory(String detailArg, boolean includeEmpty) {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			LocalPlayer player = client.player;
			if (player == null) return "{\"connected\":false}";
			Detail detail = Detail.parse(detailArg);
			Inventory inventory = player.getInventory();
			AbstractContainerMenu handler = player.containerMenu;

			// One pass over the menu maps every player raw index to its screen slot and groups container slots.
			int[] screenSlots = new int[inventory.getContainerSize()];
			Arrays.fill(screenSlots, -1);
			IdentityHashMap<Container, ContainerGroup> byInventory = new IdentityHashMap<>();
			List<ContainerGroup> groups = new ArrayList<>();
			List<ContainerSlot> containerSlots = new ArrayList<>();
			int playerMenuSlots = 0;
			int playerMenuUsed = 0;
			for (int index = 0; index < handler.slots.size(); index++) {
				Slot slot = handler.slots.get(index);
				if (slot.container == inventory) {
					playerMenuSlots++;
					if (slot.getContainerSlot() >= 0 && slot.getContainerSlot() < screenSlots.length
							&& screenSlots[slot.getContainerSlot()] < 0) {
						screenSlots[slot.getContainerSlot()] = index;
					}
					if (!slot.getItem().isEmpty()) playerMenuUsed++;
				} else {
					ContainerGroup group = byInventory.get(slot.container);
					if (group == null) {
						group = new ContainerGroup("container." + groups.size(), slot.container);
						byInventory.put(slot.container, group);
						groups.add(group);
					}
					group.capacity++;
					if (!slot.getItem().isEmpty()) group.used++;
					containerSlots.add(new ContainerSlot(slot, group));
				}
			}

			Item.TooltipContext tooltip = null;
			RegistryOps<Tag> ops = null;
			if (detail == Detail.FULL) {
				try {
					tooltip = client.level == null ? Item.TooltipContext.EMPTY : Item.TooltipContext.of(client.level);
				} catch (RuntimeException ignored) {
					// Full detail is best-effort; the rest of the inventory must still serialize.
				}
				try {
					RegistryAccess registries = client.getConnection() != null
							? client.getConnection().registryAccess()
							: client.level != null ? client.level.registryAccess() : RegistryAccess.EMPTY;
					ops = RegistryOps.create(NbtOps.INSTANCE, registries);
				} catch (RuntimeException ignored) {
					// nbt() treats null ops as "no raw NBT".
				}
			}

			JsonArray hotbar = new JsonArray();
			JsonArray main = new JsonArray();
			int hotbarUsed = 0;
			int mainUsed = 0;
			int hotbarSize = Inventory.getSelectionSize();
			for (int i = 0; i < hotbarSize; i++) {
				ItemStack stack = inventory.getItem(i);
				if (!stack.isEmpty()) hotbarUsed++;
				add(hotbar, entry(stack, client, player, detail, tooltip, ops,
						"player.hotbar", "hotbar", i, screenSlots[i], null, includeEmpty));
			}
			for (int i = hotbarSize; i < Inventory.INVENTORY_SIZE; i++) {
				ItemStack stack = inventory.getItem(i);
				if (!stack.isEmpty()) mainUsed++;
				add(main, entry(stack, client, player, detail, tooltip, ops,
						"player.main", "main", i, screenSlots[i], null, includeEmpty));
			}

			JsonObject armor = new JsonObject();
			EquipmentSlot[] armorSlots = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
			int[] armorIndices = {39, 38, 37, 36};
			int armorUsed = 0;
			for (int i = 0; i < armorSlots.length; i++) {
				int raw = armorIndices[i];
				ItemStack stack = inventory.getItem(raw);
				if (!stack.isEmpty()) armorUsed++;
				JsonObject armorEntry = entry(stack, client, player, detail, tooltip, ops,
						"player.armor", "armor", raw, screenSlots[raw], armorSlots[i].getName(), includeEmpty);
				if (armorEntry != null) armor.add(armorSlots[i].getName(), armorEntry);
			}

			ItemStack offhandStack = inventory.getItem(Inventory.SLOT_OFFHAND);
			int offhandUsed = offhandStack.isEmpty() ? 0 : 1;
			JsonObject offhand = entry(offhandStack, client, player, detail, tooltip, ops,
					"player.offhand", "offhand", Inventory.SLOT_OFFHAND,
					screenSlots[Inventory.SLOT_OFFHAND], EquipmentSlot.OFFHAND.getName(), includeEmpty);

			ItemStack cursorStack = handler.getCarried();
			int cursorUsed = cursorStack.isEmpty() ? 0 : 1;
			JsonObject cursor = entry(cursorStack, client, player, detail, tooltip, ops,
					"player.cursor", "cursor", -1, -1, null, includeEmpty);

			int playerUsed = hotbarUsed + mainUsed + armorUsed + offhandUsed;
			JsonObject capacities = new JsonObject();
			capacities.add("hotbar", capacity(9, hotbarUsed));
			capacities.add("main", capacity(27, mainUsed));
			capacities.add("armor", capacity(4, armorUsed));
			capacities.add("offhand", capacity(1, offhandUsed));
			capacities.add("cursor", capacity(1, cursorUsed));
			capacities.add("player", capacity(Inventory.INVENTORY_SIZE + 5, playerUsed));

			JsonObject json = new JsonObject();
			json.addProperty("connected", true);
			json.addProperty("selectedSlot", inventory.getSelectedSlot());
			json.addProperty("syncId", handler.containerId);
			json.addProperty("revision", handler.getStateId());
			json.add("capacities", capacities);
			json.add("hotbar", hotbar);
			json.add("main", main);
			if (includeEmpty || !armor.isEmpty()) json.add("armor", armor);
			if (offhand != null) json.add("offhand", offhand);
			if (cursor != null) json.add("cursor", cursor);
			if (currentScreen(client) instanceof AbstractContainerScreen<?> screen) {
				json.add("openContainer", openContainer(client, player, handler, screen, detail, tooltip, ops,
						includeEmpty, playerMenuSlots, playerMenuUsed, groups, containerSlots));
			}
			return json.toString();
		});
	}

	String moveItem(int from, int to, int count, int syncId, int revision) {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			LocalPlayer player = client.player;
			if (player == null || client.gameMode == null) throw new IllegalStateException("not connected");
			Screen screen = currentScreen(client);
			if (screen != null && !(screen instanceof AbstractContainerScreen<?>)) throw new IllegalStateException("close the screen first");
			if (screen instanceof CreativeModeInventoryScreen) throw new IllegalStateException("move_item does not work in the creative inventory");
			AbstractContainerMenu handler = player.containerMenu;
			if (screen instanceof AbstractContainerScreen<?> containerScreen && containerScreen.getMenu() != handler) {
				throw new IllegalStateException("screen changed; call get_inventory again");
			}
			if (syncId >= 0 && handler.containerId != syncId) {
				throw new IllegalStateException("container changed; call get_inventory again");
			}
			if (revision >= 0 && handler.getStateId() != revision) {
				throw new IllegalStateException("inventory changed; call get_inventory again");
			}
			int size = handler.slots.size();
			if (from < 0 || from >= size) throw new IllegalArgumentException("from must be 0.." + (size - 1));
			if (to < -1) throw new IllegalArgumentException("to must be -1 or a menu slot id");
			if (to >= size) throw new IllegalArgumentException("to must be 0.." + (size - 1));
			if (to == from) throw new IllegalArgumentException("from and to are the same slot");
			Slot source = handler.getSlot(from);
			ItemStack sourceStack = source.getItem();
			if (sourceStack.isEmpty()) throw new IllegalStateException("source slot is empty");
			int sourceCount = sourceStack.getCount();
			if (!source.mayPickup(player)) throw new IllegalStateException("source slot cannot be taken");
			if (to < 0) {
				if (count > 0 && count < sourceCount) {
					throw new IllegalArgumentException("count requires a target slot; omit count to move the whole stack");
				}
				click(client, handler, from, 0, ClickAction.QUICK_MOVE);
				int moved = sourceCount - source.getItem().getCount();
				JsonObject result = new JsonObject();
				result.addProperty("moved", moved);
				result.addProperty("from", from);
				result.addProperty("mode", "quick");
				return result.toString();
			}
			if (!handler.getCarried().isEmpty()) {
				throw new IllegalStateException("cursor is not empty; place the cursor item first");
			}
			Slot target = handler.getSlot(to);
			ItemStack targetStack = target.getItem();
			if (!targetStack.isEmpty() && !ItemStack.isSameItemSameComponents(sourceStack, targetStack)) {
				throw new IllegalStateException("target holds a different item");
			}
			if (!target.mayPlace(sourceStack)) throw new IllegalStateException("target slot does not accept this item");
			int room = target.getMaxStackSize(sourceStack) - targetStack.getCount();
			int amount = count <= 0 ? sourceCount : Math.min(count, sourceCount);
			if (amount > room) throw new IllegalStateException("not enough room in target slot (room " + room + ")");
			if (amount < sourceCount && !source.mayPlace(sourceStack)) {
				throw new IllegalStateException("cannot split this stack; move the whole stack");
			}
			if (amount == sourceCount) {
				click(client, handler, from, 0, ClickAction.PICKUP);
				click(client, handler, to, 0, ClickAction.PICKUP);
			} else {
				click(client, handler, from, 0, ClickAction.PICKUP);
				for (int i = 0; i < amount; i++) click(client, handler, to, 1, ClickAction.PICKUP);
				click(client, handler, from, 0, ClickAction.PICKUP);
			}
			recoverCursor(client, handler, from);
			if (!handler.getCarried().isEmpty()) {
				ItemStack carried = handler.getCarried();
				throw new IllegalStateException("cursor still holds " + carried.getCount() + "x "
						+ carried.getHoverName().getString() + "; move it to a free slot");
			}
			int moved = sourceCount - source.getItem().getCount();
			if (moved <= 0) throw new IllegalStateException("move was rejected; call get_inventory and try again");
			JsonObject result = new JsonObject();
			result.addProperty("moved", moved);
			result.addProperty("from", from);
			result.addProperty("to", to);
			result.addProperty("mode", "slot");
			return result.toString();
		});
	}

	String clickSlot(int slot, String actionArg, int button, int syncId, int revision) {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			LocalPlayer player = client.player;
			if (player == null || client.gameMode == null) throw new IllegalStateException("not connected");
			Screen screen = currentScreen(client);
			if (screen != null && !(screen instanceof AbstractContainerScreen<?>)) throw new IllegalStateException("close the screen first");
			if (screen instanceof CreativeModeInventoryScreen) throw new IllegalStateException("click_slot does not work in the creative inventory");
			AbstractContainerMenu handler = player.containerMenu;
			if (screen instanceof AbstractContainerScreen<?> containerScreen && containerScreen.getMenu() != handler) {
				throw new IllegalStateException("screen changed; call get_inventory again");
			}
			if (syncId >= 0 && handler.containerId != syncId) {
				throw new IllegalStateException("container changed; call get_inventory again");
			}
			if (revision >= 0 && handler.getStateId() != revision) {
				throw new IllegalStateException("inventory changed; call get_inventory again");
			}
			ClickAction action = ClickAction.parse(actionArg);
			if (slot != -999 && (slot < 0 || slot >= handler.slots.size())) {
				throw new IllegalArgumentException("slot must be -999 or 0.." + (handler.slots.size() - 1));
			}
			int maxButton = action == ClickAction.SWAP ? 8 : 1;
			if (button < 0 || button > maxButton) {
				throw new IllegalArgumentException(action == ClickAction.SWAP
						? "swap button must be the hotbar index 0..8"
						: "button must be 0 or 1");
			}
			click(client, handler, slot, button, action);
			JsonObject result = new JsonObject();
			result.addProperty("slot", slot);
			result.addProperty("action", action.name().toLowerCase(Locale.ROOT));
			result.addProperty("button", button);
			ItemStack cursor = handler.getCarried();
			result.addProperty("cursorEmpty", cursor.isEmpty());
			if (!cursor.isEmpty()) {
				JsonObject held = new JsonObject();
				held.addProperty("id", BuiltInRegistries.ITEM.getKey(cursor.getItem()).toString());
				held.addProperty("count", cursor.getCount());
				held.addProperty("name", cursor.getHoverName().getString());
				result.add("cursor", held);
			}
			return result.toString();
		});
	}

	private enum ClickAction {
		PICKUP, QUICK_MOVE, SWAP, THROW, PICKUP_ALL;

		static ClickAction parse(String value) {
			if (value == null || value.isBlank()) return PICKUP;
			try {
				return valueOf(value.trim().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("action must be pickup, quick_move, swap, throw or pickup_all");
			}
		}
	}

	private static void click(Minecraft client, AbstractContainerMenu handler, int slot, int button, ClickAction action) {
		//? if >=26.1 {
		client.gameMode.handleContainerInput(handler.containerId, slot, button, switch (action) {
			case PICKUP -> net.minecraft.world.inventory.ContainerInput.PICKUP;
			case QUICK_MOVE -> net.minecraft.world.inventory.ContainerInput.QUICK_MOVE;
			case SWAP -> net.minecraft.world.inventory.ContainerInput.SWAP;
			case THROW -> net.minecraft.world.inventory.ContainerInput.THROW;
			case PICKUP_ALL -> net.minecraft.world.inventory.ContainerInput.PICKUP_ALL;
		}, client.player);
		//?} else {
		/*client.gameMode.handleInventoryMouseClick(handler.containerId, slot, button, switch (action) {
			case PICKUP -> net.minecraft.world.inventory.ClickType.PICKUP;
			case QUICK_MOVE -> net.minecraft.world.inventory.ClickType.QUICK_MOVE;
			case SWAP -> net.minecraft.world.inventory.ClickType.SWAP;
			case THROW -> net.minecraft.world.inventory.ClickType.THROW;
			case PICKUP_ALL -> net.minecraft.world.inventory.ClickType.PICKUP_ALL;
		}, client.player);
		*///?}
	}

	/** Put a stranded cursor stack back into the source slot, then a player slot, then any slot. */
	private static void recoverCursor(Minecraft client, AbstractContainerMenu handler, int preferred) {
		if (handler.getCarried().isEmpty()) return;
		if (tryPlace(client, handler, preferred)) return;
		for (int i = 0; i < handler.slots.size(); i++) {
			if (handler.getSlot(i).container instanceof Inventory && tryPlace(client, handler, i)) return;
		}
		for (int i = 0; i < handler.slots.size(); i++) {
			if (tryPlace(client, handler, i)) return;
		}
	}

	private static boolean tryPlace(Minecraft client, AbstractContainerMenu handler, int slotId) {
		if (slotId < 0 || slotId >= handler.slots.size()) return false;
		ItemStack carried = handler.getCarried();
		if (carried.isEmpty()) return true;
		Slot slot = handler.getSlot(slotId);
		if (!slot.mayPlace(carried)) return false;
		ItemStack existing = slot.getItem();
		if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, carried)) return false;
		if (slot.getMaxStackSize(carried) - existing.getCount() < carried.getCount()) return false;
		click(client, handler, slotId, 0, ClickAction.PICKUP);
		return true;
	}

	private static JsonObject capacity(int capacity, int used) {
		JsonObject json = new JsonObject();
		json.addProperty("capacity", capacity);
		json.addProperty("used", used);
		json.addProperty("empty", capacity - used);
		return json;
	}

	private static void add(JsonArray array, JsonObject entry) {
		if (entry != null) array.add(entry);
	}

	private static JsonObject entry(ItemStack stack, Minecraft client, LocalPlayer player, Detail detail,
			Item.TooltipContext tooltip, RegistryOps<Tag> ops,
			String inventory, String section, int slot, int screenSlot, String equipmentSlot, boolean includeEmpty) {
		JsonObject json = stack(stack, client, player, detail, tooltip, ops);
		if (json == null) {
			if (!includeEmpty) return null;
			json = new JsonObject();
			json.addProperty("inventory", inventory);
			json.addProperty("section", section);
			json.addProperty("slot", slot);
			if (screenSlot >= 0) json.addProperty("screenSlot", screenSlot);
			if (equipmentSlot != null) json.addProperty("equipmentSlot", equipmentSlot);
			json.addProperty("empty", true);
			return json;
		}
		json.addProperty("inventory", inventory);
		json.addProperty("section", section);
		json.addProperty("slot", slot);
		if (screenSlot >= 0) json.addProperty("screenSlot", screenSlot);
		if (equipmentSlot != null) json.addProperty("equipmentSlot", equipmentSlot);
		return json;
	}

	private static JsonObject openContainer(Minecraft client, LocalPlayer player, AbstractContainerMenu handler,
			AbstractContainerScreen<?> screen, Detail detail, Item.TooltipContext tooltip, RegistryOps<Tag> ops,
			boolean includeEmpty, int playerSlots, int playerUsed,
			List<ContainerGroup> groups, List<ContainerSlot> containerSlots) {
		JsonObject open = new JsonObject();
		open.addProperty("title", screen.getTitle().getString());
		boolean creative = screen instanceof CreativeModeInventoryScreen;
		var type = handler.getType() == null ? null : BuiltInRegistries.MENU.getKey(handler.getType());
		open.addProperty("type", type == null ? creative ? "minecraft:creative" : "minecraft:player" : type.toString());
		open.addProperty("screenClass", screen.getClass().getSimpleName());
		open.addProperty("syncId", handler.containerId);
		open.addProperty("revision", handler.getStateId());
		open.addProperty("menuSlots", handler.slots.size());
		open.addProperty("playerSlots", playerSlots);
		open.addProperty("containerSlots", containerSlots.size());
		open.addProperty("playerInventory", screen instanceof InventoryScreen || creative);

		JsonObject capacities = new JsonObject();
		capacities.add("player", capacity(playerSlots, playerUsed));
		for (ContainerGroup group : groups) capacities.add(group.id, capacity(group.capacity, group.used));
		open.add("capacities", capacities);

		JsonArray containers = new JsonArray();
		for (ContainerGroup group : groups) {
			JsonObject container = new JsonObject();
			container.addProperty("id", group.id);
			container.addProperty("type", group.inventory.getClass().getSimpleName());
			container.addProperty("capacity", group.capacity);
			container.addProperty("inventorySize", group.inventory.getContainerSize());
			container.addProperty("used", group.used);
			container.addProperty("empty", group.capacity - group.used);
			containers.add(container);
		}
		open.add("containers", containers);

		JsonArray slots = new JsonArray();
		for (ContainerSlot containerSlot : containerSlots) {
			Slot slot = containerSlot.slot;
			JsonObject slotEntry = entry(slot.getItem(), client, player, detail, tooltip, ops,
					containerSlot.group.id, "container", slot.getContainerSlot(), slot.index, null, includeEmpty);
			if (slotEntry == null) continue;
			slotEntry.addProperty("containerSlot", slot.getContainerSlot());
			slots.add(slotEntry);
		}
		open.add("slots", slots);
		return open;
	}

	String chat(int limit) {
		int n = Math.max(1, Math.min(limit, 200));
		synchronized (chatLog) {
			JsonArray lines = new JsonArray();
			int skip = Math.max(0, chatLog.size() - n);
			int i = 0;
			for (String line : chatLog) {
				if (i++ >= skip) lines.add(line);
			}
			JsonObject json = new JsonObject();
			json.add("lines", lines);
			return json.toString();
		}
	}

	String scoreboard() {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			if (client.level == null) return "{\"connected\":false}";
			Scoreboard board = client.level.getScoreboard();
			JsonArray slots = new JsonArray();
			for (DisplaySlot slot : DisplaySlot.values()) {
				Objective objective = board.getDisplayObjective(slot);
				if (objective == null) continue;
				JsonObject entry = new JsonObject();
				entry.addProperty("slot", slot.name());
				entry.addProperty("name", objective.getName());
				entry.addProperty("display", objective.getDisplayName().getString());
				JsonArray rows = new JsonArray();
				for (PlayerScoreEntry row : board.listPlayerScores(objective)) {
					if (row.isHidden()) continue;
					JsonObject line = new JsonObject();
					line.addProperty("owner", row.owner());
					line.addProperty("value", row.value());
					line.addProperty("name", row.ownerName().getString());
					rows.add(line);
				}
				entry.add("rows", rows);
				slots.add(entry);
			}
			JsonObject json = new JsonObject();
			json.add("slots", slots);
			return json.toString();
		});
	}

	String commands() {
		return onClient(() -> {
			ClientPacketListener handler = Minecraft.getInstance().getConnection();
			JsonArray list = new JsonArray();
			if (handler == null) return list.toString();
			//? if >=26.4 {
			for (CommandNode<?> node : handler.commandSuggestions()
					.parse("", handler.getSuggestionsProvider())
					.parseResults().getContext().getDispatcher().getRoot().getChildren()) {
			//?} else {
			/*for (CommandNode<net.minecraft.client.multiplayer.ClientSuggestionProvider> node : handler.getCommands().getRoot().getChildren()) {
			*///?}
				JsonObject entry = new JsonObject();
				entry.addProperty("name", node.getName());
				list.add(entry);
			}
			return list.toString();
		});
	}

	String players() {
		return onClient(() -> {
			ClientPacketListener handler = Minecraft.getInstance().getConnection();
			JsonArray list = new JsonArray();
			if (handler == null) return list.toString();
			for (PlayerInfo entry : handler.getOnlinePlayers()) {
				JsonObject player = new JsonObject();
				player.addProperty("name", entry.getProfile().name());
				player.addProperty("latency", entry.getLatency());
				if (entry.getGameMode() != null) player.addProperty("gameMode", entry.getGameMode().getName());
				list.add(player);
			}
			return list.toString();
		});
	}

	String crosshair() {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			HitResult hit = client.hitResult;
			JsonObject json = new JsonObject();
			if (hit == null) {
				json.addProperty("type", "none");
				return json.toString();
			}
			json.addProperty("type", hit.getType().name());
			json.addProperty("x", hit.getLocation().x);
			json.addProperty("y", hit.getLocation().y);
			json.addProperty("z", hit.getLocation().z);
			if (hit instanceof BlockHitResult block && client.level != null) {
				json.addProperty("block", BuiltInRegistries.BLOCK.getKey(client.level.getBlockState(block.getBlockPos()).getBlock()).toString());
				json.addProperty("pos", block.getBlockPos().toShortString());
				json.addProperty("side", block.getDirection().name());
			} else if (hit instanceof EntityHitResult entity) {
				json.addProperty("entity", entity.getEntity().getName().getString());
				json.addProperty("entityType", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getEntity().getType()).toString());
			}
			return json.toString();
		});
	}

	String look(float yaw, float pitch, double seconds) {
		Minecraft client = Minecraft.getInstance();
		float[] now = onClient(() -> {
			LocalPlayer player = client.player;
			if (player == null) return null;
			return new float[] {player.getYRot(), player.getXRot()};
		});
		if (now == null) return "not connected";
		float targetPitch = Math.clamp(pitch, -90, 90);
		float yawDelta = Mth.wrapDegrees(yaw - now[0]);
		float pitchDelta = targetPitch - now[1];
		if (seconds < 0) seconds = Math.max(Math.abs(yawDelta), Math.abs(pitchDelta)) / 90.0;
		seconds = Math.min(seconds, 15);
		int ticks = seconds < 0.05 ? 1 : Math.max(1, (int) Math.ceil(seconds * 20));
		return awaitMotion(new Motion(ticks, yaw, targetPitch, false, false, true));
	}

	String move(boolean forward, boolean back, boolean left, boolean right, boolean jump, boolean sneak, boolean sprint, double seconds) {
		seconds = Math.min(Math.max(seconds, 0.05), 30);
		int ticks = Math.max(1, (int) Math.ceil(seconds * 20));
		onClient(() -> {
			held.set(forward, back, left, right, jump, sneak, sprint);
			LocalPlayer player = Minecraft.getInstance().player;
			if (player != null && player.input != held) {
				savedInput = player.input;
				player.input = held;
			}
			held.active = true;
			if (player != null) player.setSprinting(sprint && forward);
			return null;
		});
		String result = awaitMotion(new Motion(ticks, 0, 0, false, false, false));
		onClient(() -> {
			release();
			return null;
		});
		return result;
	}

	String attack(double seconds) {
		seconds = Math.min(Math.max(seconds, 0), 20);
		int ticks = Math.max(1, (int) Math.ceil(seconds * 20));
		return awaitMotion(new Motion(ticks, 0, 0, true, false, false));
	}

	String use(double seconds) {
		seconds = Math.min(Math.max(seconds, 0), 30);
		int ticks = Math.max(1, (int) Math.ceil(seconds * 20));
		onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			if (client.player != null && client.gameMode != null) {
				clickUse(client);
			}
			return null;
		});
		String result = awaitMotion(new Motion(ticks, 0, 0, false, true, false));
		onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			client.options.keyUse.setDown(false);
			if (client.player != null && client.gameMode != null && client.player.isUsingItem()) {
				client.gameMode.releaseUsingItem(client.player);
			}
			return null;
		});
		return result;
	}

	String hotbar(int slot) {
		if (slot < 0 || slot > 8) throw new IllegalArgumentException("slot must be 0..8");
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			if (client.player == null || client.getConnection() == null) return "not connected";
			client.player.getInventory().setSelectedSlot(slot);
			client.getConnection().send(new ServerboundSetCarriedItemPacket(slot));
			return "slot " + slot;
		});
	}

	String command(String command) {
		String stripped = command.startsWith("/") ? command.substring(1) : command;
		return onClient(() -> {
			ClientPacketListener handler = Minecraft.getInstance().getConnection();
			if (handler == null) return "not connected";
			handler.sendCommand(stripped);
			return "sent";
		});
	}

	String connect(String address) {
		String target = address == null ? "" : address.trim();
		if (target.isEmpty()) throw new IllegalArgumentException("missing address");
		if (target.length() > 256) throw new IllegalArgumentException("address too long");
		ServerAddress parsed;
		try {
			parsed = ServerAddress.parseString(target);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("invalid address: " + target);
		}

		int state = onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			boolean connecting = currentScreen(client) instanceof ConnectScreen;
			boolean connected = client.player != null || client.getConnection() != null || client.level != null;
			cancelConnecting(client);
			closeOrphanScreen(client);
			if (connected) client.disconnect(new TitleScreen(), false);
			return connecting ? 1 : connected ? 2 : 0;
		});
		String disconnected = waitForDisconnect(15);
		if (!"disconnected".equals(disconnected)) return disconnected;

		// Give a cancelled connector, or the proxy, a moment to release the old session.
		if (state != 0 && !sleep(500)) return "stopped";
		if (actions.cancelRequested()) return "stopped";

		onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			cancelConnecting(client);
			ServerData info = new ServerData("SharkMCP", target, ServerData.Type.OTHER);
			// Same as choosing "Enabled" for server resource packs in the server list.
			info.setResourcePackStatus(ServerData.ServerPackStatus.ENABLED);
			ConnectScreen.startConnecting(new TitleScreen(), client, parsed, info, false, null);
			return null;
		});
		String result = waitForConnect(60);
		if ("connected".equals(result)) lastAddress = target;
		return result;
	}

	String disconnect() {
		boolean active = onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			return client.player != null || client.getConnection() != null || client.level != null
					|| currentScreen(client) instanceof ConnectScreen;
		});
		if (!active) return "not connected";
		onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			cancelConnecting(client);
			closeOrphanScreen(client);
			if (client.player != null || client.getConnection() != null || client.level != null) {
				client.disconnect(new TitleScreen(), false);
			}
			return null;
		});
		return waitForDisconnect(20);
	}

	String reconnect() {
		String address = onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			ServerData info = client.getCurrentServer();
			if (info != null && info.ip != null && !info.ip.isBlank()) return info.ip;
			return lastAddress;
		});
		if (address == null || address.isBlank()) return "no server to reconnect to";
		return connect(address);
	}

	String closeScreen() {
		return onClient(() -> {
			Minecraft client = Minecraft.getInstance();
			if (currentScreen(client) == null) return "no screen";
			if (client.player == null) setScreen(client, new TitleScreen());
			else setScreen(client, null);
			return "closed";
		});
	}

	String setHud(boolean hidden) {
		return onClient(() -> {
			setHudHidden(Minecraft.getInstance(), hidden);
			return hidden ? "hidden" : "shown";
		});
	}

	String waitSeconds(double seconds) {
		seconds = Math.min(Math.max(seconds, 0), 5);
		int ticks = Math.max(1, (int) Math.ceil(seconds * 20));
		return awaitMotion(new Motion(ticks, 0, 0, false, false, false));
	}

	byte[] screenshot(boolean hideHud) {
		boolean[] previous = new boolean[1];
		if (hideHud) {
			onClient(() -> {
				previous[0] = hudHidden(Minecraft.getInstance());
				setHudHidden(Minecraft.getInstance(), true);
				return null;
			});
			awaitMotion(new Motion(2, 0, 0, false, false, false));
		}
		try {
			return capture();
		} finally {
			if (hideHud) {
				onClient(() -> {
					setHudHidden(Minecraft.getInstance(), previous[0]);
					return null;
				});
			}
		}
	}

	private byte[] capture() {
		CompletableFuture<Shot> done = new CompletableFuture<>();
		Minecraft.getInstance().execute(() -> {
			try {
				Screenshot.takeScreenshot(mainRenderTarget(Minecraft.getInstance()), image -> {
					try {
						// Copy pixels on the render thread, encode JPEG on the action worker.
						done.complete(new Shot(image.getWidth(), image.getHeight(), image.getPixels()));
					} catch (Throwable t) {
						done.completeExceptionally(t);
					} finally {
						image.close();
					}
				});
			} catch (Throwable t) {
				done.completeExceptionally(t);
			}
		});
		try {
			Shot shot = done.get(30, TimeUnit.SECONDS);
			return Frames.toJpeg(shot.width, shot.height, shot.pixels);
		} catch (Exception e) {
			throw new IllegalStateException("screenshot failed: " + e.getMessage(), e);
		}
	}

	private void stepLook(Minecraft client) {
		LocalPlayer player = client.player;
		if (player == null || motion == null) return;
		int left = Math.max(motion.ticks, 1);
		float yawDelta = Mth.wrapDegrees(motion.yaw - player.getYRot());
		float pitchDelta = motion.pitch - player.getXRot();
		player.setYRot(player.getYRot() + yawDelta / left);
		player.setXRot(Math.clamp(player.getXRot() + pitchDelta / left, -90, 90));
	}

	private void attackTick(Minecraft client) {
		if (client.player == null || client.gameMode == null || client.hitResult == null) return;
		HitResult hit = client.hitResult;
		if (hit.getType() == HitResult.Type.MISS) return;
		if (hit instanceof EntityHitResult entity) {
			if (motion != null && motion.ticks == motion.total) {
				client.gameMode.attack(client.player, entity.getEntity());
			}
		} else if (hit instanceof BlockHitResult block) {
			if (motion != null && motion.ticks == motion.total) {
				client.gameMode.startDestroyBlock(block.getBlockPos(), block.getDirection());
			} else {
				client.gameMode.continueDestroyBlock(block.getBlockPos(), block.getDirection());
			}
		}
	}

	private static void clickUse(Minecraft client) {
		HitResult hit = client.hitResult;
		if (hit instanceof EntityHitResult entity && hit.getType() != HitResult.Type.MISS) {
			//? if >=26.1 {
			client.gameMode.interact(client.player, entity.getEntity(), entity, InteractionHand.MAIN_HAND);
			//?} else {
			/*client.gameMode.interactAt(client.player, entity.getEntity(), entity, InteractionHand.MAIN_HAND);
			*///?}
		} else if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
			client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, block);
		} else {
			client.gameMode.useItem(client.player, InteractionHand.MAIN_HAND);
		}
	}

	private void releaseHold(Minecraft client, Motion finished) {
		if (finished.attack && client.gameMode != null) client.gameMode.stopDestroyBlock();
		if (finished.holdUse) {
			client.options.keyUse.setDown(false);
			if (client.player != null && client.gameMode != null && client.player.isUsingItem()) {
				client.gameMode.releaseUsingItem(client.player);
			}
		}
	}

	private void release() {
		held.clear();
		Minecraft client = Minecraft.getInstance();
		if (client.player != null && savedInput != null && client.player.input == held) {
			client.player.input = savedInput;
			client.player.setSprinting(false);
		}
		savedInput = null;
		if (client.options != null) client.options.keyUse.setDown(false);
	}

	private String awaitMotion(Motion next) {
		CompletableFuture<String> done = next.done;
		onClient(() -> {
			if (motion != null) {
				releaseHold(Minecraft.getInstance(), motion);
				motion.done.complete("replaced");
			}
			motion = next;
			return null;
		});
		try {
			while (!done.isDone()) {
				if (actions.cancelRequested()) {
					onClient(() -> {
						release();
						if (motion == next) {
							releaseHold(Minecraft.getInstance(), motion);
							motion = null;
						}
						return null;
					});
					if (!done.isDone()) done.complete("stopped");
					return "stopped";
				}
				Thread.sleep(20);
			}
			return done.get(5, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new IllegalStateException(e.getMessage(), e);
		}
	}

	private String waitForDisconnect(int timeoutSeconds) {
		long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
		while (true) {
			if (actions.cancelRequested()) return "stopped";
			boolean done = onClient(() -> {
				Minecraft client = Minecraft.getInstance();
				return client.player == null && client.getConnection() == null && client.level == null;
			});
			if (done) return "disconnected";
			if (System.currentTimeMillis() >= deadline) return "disconnect timed out";
			if (!sleep(50)) return "stopped";
		}
	}

	private String waitForConnect(int timeoutSeconds) {
		long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
		while (true) {
			if (actions.cancelRequested()) return "stopped";
			String status = onClient(() -> {
				Minecraft client = Minecraft.getInstance();
				if (client.player != null && client.getConnection() != null && client.level != null) {
					return "connected";
				}
				if (currentScreen(client) instanceof DisconnectedScreen) return "connect failed";
				return null;
			});
			if (status != null) return status;
			if (System.currentTimeMillis() >= deadline) return "connect timed out";
			if (!sleep(100)) return "stopped";
		}
	}

	private static void cancelConnecting(Minecraft client) {
		if (!(currentScreen(client) instanceof ConnectScreen screen)) return;
		for (var element : screen.children()) {
			if (element instanceof Button button
					&& CommonComponents.GUI_CANCEL.getString().equals(button.getMessage().getString())) {
				button.onPress(null);
				return;
			}
		}
		setScreen(client, new TitleScreen());
	}

	private static boolean sleep(long millis) {
		try {
			Thread.sleep(millis);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private void log(String text) {
		synchronized (chatLog) {
			chatLog.add(text);
			while (chatLog.size() > 200) chatLog.removeFirst();
		}
	}

	private static <T> T onClient(Supplier<T> supplier) {
		Minecraft client = Minecraft.getInstance();
		if (client.isSameThread()) return supplier.get();
		try {
			return client.submit(supplier::get).get(60, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new IllegalStateException(e.getMessage(), e);
		}
	}

	private static Screen currentScreen(Minecraft client) {
		//? if >=26.2 {
		return client.gui.screen();
		//?} else {
		/*return client.screen;
		*///?}
	}

	private static void setScreen(Minecraft client, Screen screen) {
		//? if >=26.2 {
		client.gui.setScreen(screen);
		//?} else {
		/*client.setScreen(screen);
		*///?}
	}

	private static boolean hudHidden(Minecraft client) {
		//? if >=26.2 {
		return client.gui.hud.isHidden();
		//?} else {
		/*return client.options.hideGui;
		*///?}
	}

	private static void setHudHidden(Minecraft client, boolean hidden) {
		//? if >=26.2 {
		if (client.gui.hud.isHidden() != hidden) client.gui.hud.toggle();
		//?} else {
		/*client.options.hideGui = hidden;
		*///?}
	}

	private static RenderTarget mainRenderTarget(Minecraft client) {
		//? if >=26.2 {
		return client.gameRenderer.mainRenderTarget();
		//?} else {
		/*return client.getMainRenderTarget();
		*///?}
	}

	private static JsonObject stack(ItemStack stack, Minecraft client, LocalPlayer player, Detail detail,
			Item.TooltipContext tooltip, RegistryOps<Tag> ops) {
		if (stack == null || stack.isEmpty()) return null;
		JsonObject json = new JsonObject();
		json.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		json.addProperty("count", stack.getCount());
		json.addProperty("name", stack.getHoverName().getString());
		if (detail == Detail.SUMMARY) return json;
		Component customName = stack.getCustomName();
		if (customName != null) json.addProperty("customName", customName.getString());
		json.addProperty("itemName", stack.getItemName().getString());
		json.addProperty("maxCount", stack.getMaxStackSize());
		json.addProperty("rarity", stack.getRarity().getSerializedName());
		JsonArray tags = new JsonArray();
		//? if >=26.1 {
		stack.tags().forEach(tag -> tags.add(tag.location().toString()));
		//?} else {
		/*stack.getTags().forEach(tag -> tags.add(tag.location().toString()));
		*///?}
		if (!tags.isEmpty()) json.add("tags", tags);
		if (stack.isDamageableItem()) {
			json.addProperty("damage", stack.getDamageValue());
			json.addProperty("maxDamage", stack.getMaxDamage());
			json.addProperty("durability", stack.getMaxDamage() - stack.getDamageValue());
		}
		if (stack.has(DataComponents.UNBREAKABLE)) json.addProperty("unbreakable", true);
		if (stack.isEnchanted()) json.add("enchantments", enchantments(stack.getEnchantments()));

		ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
		if (stored != null && !stored.isEmpty()) json.add("storedEnchantments", enchantments(stored));

		ItemLore lore = stack.get(DataComponents.LORE);
		if (lore != null && !lore.lines().isEmpty()) {
			JsonArray lines = new JsonArray();
			for (Component line : lore.lines()) lines.add(line.getString());
			json.add("lore", lines);
		}

		ItemAttributeModifiers attributes = stack.get(DataComponents.ATTRIBUTE_MODIFIERS);
		if (attributes != null && !attributes.modifiers().isEmpty()) {
			JsonArray list = new JsonArray();
			for (ItemAttributeModifiers.Entry entry : attributes.modifiers()) {
				JsonObject modifier = new JsonObject();
				modifier.addProperty("attribute", entry.attribute().getRegisteredName());
				modifier.addProperty("id", entry.modifier().id().toString());
				modifier.addProperty("value", entry.modifier().amount());
				modifier.addProperty("operation", entry.modifier().operation().getSerializedName());
				modifier.addProperty("slot", entry.slot().getSerializedName());
				list.add(modifier);
			}
			json.add("attributes", list);
		}

		if (detail == Detail.FULL) {
			CustomData customData = stack.get(DataComponents.CUSTOM_DATA);
			if (customData != null && !customData.isEmpty()) {
				json.addProperty("customData", customData.copyTag().toString());
			}

			try {
				if (tooltip != null) {
					JsonArray lines = new JsonArray();
					for (Component line : stack.getTooltipLines(tooltip, player, TooltipFlag.NORMAL)) lines.add(line.getString());
					json.add("tooltip", lines);
				}
			} catch (RuntimeException ignored) {
				// A broken component on one item must not take the whole inventory down.
			}

			String nbt = nbt(stack, ops);
			if (nbt != null) json.addProperty("nbt", nbt);
		}
		return json;
	}

	private static JsonArray enchantments(ItemEnchantments component) {
		JsonArray list = new JsonArray();
		for (var entry : component.entrySet()) {
			JsonObject enchantment = new JsonObject();
			enchantment.addProperty("id", entry.getKey().getRegisteredName());
			enchantment.addProperty("level", entry.getIntValue());
			list.add(enchantment);
		}
		return list;
	}

	private static String nbt(ItemStack stack, RegistryOps<Tag> ops) {
		if (ops == null) return null;
		try {
			return ItemStack.CODEC.encodeStart(ops, stack).result().map(Object::toString).orElse(null);
		} catch (RuntimeException e) {
			return stack.getComponentsPatch().toString();
		}
	}

	private enum Detail {
		SUMMARY, NORMAL, FULL;

		static Detail parse(String value) {
			if (value == null || value.isBlank()) return NORMAL;
			try {
				return valueOf(value.trim().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("detail must be summary, normal or full");
			}
		}
	}

	private static final class ContainerGroup {
		final String id;
		final Container inventory;
		int capacity;
		int used;

		ContainerGroup(String id, Container inventory) {
			this.id = id;
			this.inventory = inventory;
		}
	}

	private record ContainerSlot(Slot slot, ContainerGroup group) {}

	private record Shot(int width, int height, int[] pixels) {}

	private static final class Motion {
		final int total;
		int ticks;
		final float yaw;
		final float pitch;
		final boolean look;
		final boolean attack;
		final boolean holdUse;
		final CompletableFuture<String> done = new CompletableFuture<>();

		Motion(int ticks, float yaw, float pitch, boolean attack, boolean holdUse, boolean look) {
			this.total = ticks;
			this.ticks = ticks;
			this.yaw = yaw;
			this.pitch = pitch;
			this.look = look;
			this.attack = attack;
			this.holdUse = holdUse;
		}
	}

	private static final class HeldInput extends ClientInput {
		volatile boolean active;

		void set(boolean forward, boolean back, boolean left, boolean right, boolean jump, boolean sneak, boolean sprint) {
			this.keyPresses = new Input(forward, back, left, right, jump, sneak, sprint);
			this.moveVector = new Vec2(axis(left, right), axis(forward, back));
		}

		void clear() {
			active = false;
			keyPresses = Input.EMPTY;
			moveVector = Vec2.ZERO;
		}

		@Override
		public void tick() {
			if (!active) return;
			Input input = this.keyPresses;
			this.moveVector = new Vec2(axis(input.left(), input.right()), axis(input.forward(), input.backward()));
		}

		@Override
		public void makeJump() {
			Input input = this.keyPresses;
			set(input.forward(), input.backward(), input.left(), input.right(), true, input.shift(), input.sprint());
		}

		private static float axis(boolean positive, boolean negative) {
			if (positive == negative) return 0;
			return positive ? 1f : -1f;
		}
	}
}
