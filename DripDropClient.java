package pl.dripdrop;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

/**
 * DripDrop - szybka petla zrzucania dripstone'a na JEDNEJ klapie.
 *
 * Klawisz V wlacza mod i blokuje cel: klape, na ktora patrzysz (jesli nie
 * patrzysz na zadna - najblizsza drewniana klape w zasiegu). Ponowne V wylacza.
 *
 * Co tick (bez zadnych przerw poza koniecznymi):
 *   1. klapa otwarta dluzej niz CLOSE_AFTER_TICKS  -> zamknij,
 *   2. pod klapa powietrze                         -> poloz pointed dripstone,
 *   3. pod klapa wisi dripstone                    -> otworz klape (dripstone spada).
 * Wszystko w jednym ticku, jesli sie da.
 *
 * Mod caly czas kuca: dripstone kladzie z kucania (inaczej klik otwieralby
 * klape), a klape otwiera/zamyka PUSTA reka z pustego slotu paska.
 *
 * Wymagania: pointed dripstone na pasku, jeden PUSTY slot na pasku,
 * pusta lewa reka (offhand), drewniana klapa w dolnej polowie bloku.
 */
public class DripDropClient implements ClientModInitializer {

	/** Ile tickow klapa jest otwarta, zanim ja zamkniemy (dripstone musi zdazyc spasc). */
	private static final int CLOSE_AFTER_TICKS = 3;
	/** Najszybciej: co 3 ticki (ok. 6,7/s). Najwolniej: co 100 tickow (1 na 5 s). */
	private static final int MIN_CYCLE = 3;
	private static final int MAX_CYCLE = 100;

	private static KeyBinding toggleKey;
	private static KeyBinding fasterKey;
	private static KeyBinding slowerKey;
	/** Co ile tickow zaczynamy nowy drip (20 tickow = 1 s). Zmieniasz strzalkami w gore/w dol. */
	private static int cycleTicks = 10;
	private static boolean enabled = false;
	private static BlockPos target = null;
	private static int ticks = 0;
	private static int openedAt = -1000;
	private static int lastMsg = -1000;

	@Override
	public void onInitializeClient() {
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.dripdrop.toggle",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_V,
				"category.dripdrop"
		));
		fasterKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.dripdrop.faster",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_UP,
				"category.dripdrop"
		));
		slowerKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.dripdrop.slower",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_DOWN,
				"category.dripdrop"
		));
		ClientTickEvents.END_CLIENT_TICK.register(DripDropClient::tick);
	}

	private static void tick(MinecraftClient client) {
		ticks++;

		while (toggleKey.wasPressed()) {
			if (enabled) {
				disable(client, "DripDrop: OFF");
			} else {
				enable(client);
			}
		}

		// Regulacja predkosci: strzalka w gore = szybciej, w dol = wolniej
		while (fasterKey.wasPressed()) {
			cycleTicks = Math.max(MIN_CYCLE, cycleTicks - (cycleTicks > 20 ? 5 : 1));
			showSpeed(client);
		}
		while (slowerKey.wasPressed()) {
			cycleTicks = Math.min(MAX_CYCLE, cycleTicks + (cycleTicks >= 20 ? 5 : 1));
			showSpeed(client);
		}

		if (!enabled || target == null) return;

		ClientPlayerEntity player = client.player;
		ClientWorld world = client.world;
		if (player == null || world == null || client.interactionManager == null) return;
		if (client.currentScreen != null || player.isSpectator()) return;

		// Caly czas kucamy; pakiet kucania wychodzi w nastepnym ticku, wiec
		// az kucanie "wejdzie", nic nie robimy.
		client.options.sneakKey.setPressed(true);
		if (!player.isSneaking()) return;

		BlockState trapdoor = world.getBlockState(target);
		if (!isWoodenBottomTrapdoor(trapdoor)) {
			disable(client, "DripDrop: OFF (klapa zniknela)");
			return;
		}

		double range = player.getBlockInteractionRange();
		if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(target)) > range * range) {
			message(player, "DripDrop: klapa poza zasiegiem");
			return;
		}

		int emptySlot = findEmptySlot(player);
		if (emptySlot < 0 || !player.getOffHandStack().isEmpty()) {
			message(player, "DripDrop: potrzebny pusty slot na pasku i pusta lewa reka");
			return;
		}

		// 1) zamknij klape, jesli otwarta wystarczajaco dlugo
		if (trapdoor.get(Properties.OPEN)) {
			if (ticks - openedAt < CLOSE_AFTER_TICKS) return;
			select(player, emptySlot);
			click(client, player, target);
			trapdoor = world.getBlockState(target);
			if (!isWoodenBottomTrapdoor(trapdoor) || trapdoor.get(Properties.OPEN)) return;
		}

		// odstep miedzy dripami (regulowany strzalkami)
		if (ticks - openedAt < cycleTicks) return;

		// 2) pod klapa: polozyc dripstone, jesli jest puste miejsce
		BlockPos below = target.down();
		BlockState under = world.getBlockState(below);
		if (!isHangingDripstone(under)) {
			if (!under.isAir()) return; // pod klapa cos innego - czekamy

			int dripSlot = findDripstoneSlot(player);
			if (dripSlot < 0) {
				message(player, "DripDrop: brak pointed dripstone na pasku");
				return;
			}
			select(player, dripSlot);
			// klik w dolna sciane klapy -> blok powstaje pod nia
			Vec3d hitPos = new Vec3d(target.getX() + 0.5, target.getY(), target.getZ() + 0.5);
			BlockHitResult hit = new BlockHitResult(hitPos, Direction.DOWN, target, false);
			client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);

			under = world.getBlockState(below);
			if (!isHangingDripstone(under)) return; // nie wyszlo (np. spadajacy dripstone jeszcze zajmuje miejsce) - kolejna proba w nastepnym ticku
		}

		// 3) otworz klape -> dripstone traci podparcie i spada
		select(player, emptySlot);
		click(client, player, target);
		openedAt = ticks;
		player.swingHand(Hand.MAIN_HAND);
	}

	// ------------------------------------------------------------------ cel

	private static void showSpeed(MinecraftClient client) {
		if (client.player != null) {
			client.player.sendMessage(Text.literal(
					"DripDrop: " + String.format("%.1f", 20.0 / cycleTicks) + " dripa/s (co " + cycleTicks + " tickow)"), true);
		}
	}

	private static void enable(MinecraftClient client) {
		ClientPlayerEntity player = client.player;
		ClientWorld world = client.world;
		if (player == null || world == null) return;

		BlockPos found = null;

		// klapa, na ktora patrzysz
		if (client.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
			if (isWoodenBottomTrapdoor(world.getBlockState(hit.getBlockPos()))) {
				found = hit.getBlockPos();
			}
		}
		// albo najblizsza w zasiegu
		if (found == null) {
			found = findNearestTrapdoor(player, world);
		}
		if (found == null) {
			player.sendMessage(Text.literal("DripDrop: najedz celownikiem na drewniana klape (dolna polowa bloku)"), true);
			return;
		}

		target = found;
		openedAt = -1000;
		enabled = true;
		player.sendMessage(Text.literal("DripDrop: ON  klapa " + found.getX() + " " + found.getY() + " " + found.getZ()), true);
	}

	private static void disable(MinecraftClient client, String msg) {
		enabled = false;
		target = null;
		client.options.sneakKey.setPressed(false);
		if (client.player != null) {
			client.player.sendMessage(Text.literal(msg), true);
		}
	}

	private static BlockPos findNearestTrapdoor(ClientPlayerEntity player, ClientWorld world) {
		double range = player.getBlockInteractionRange();
		double rangeSq = range * range;
		Vec3d eye = player.getEyePos();
		BlockPos center = player.getBlockPos();
		int r = (int) Math.ceil(range) + 1;

		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		BlockPos.Mutable pos = new BlockPos.Mutable();

		for (int dx = -r; dx <= r; dx++) {
			for (int dy = -r; dy <= r; dy++) {
				for (int dz = -r; dz <= r; dz++) {
					pos.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
					double d = eye.squaredDistanceTo(Vec3d.ofCenter(pos));
					if (d > rangeSq || d >= bestDist) continue;
					if (isWoodenBottomTrapdoor(world.getBlockState(pos))) {
						best = pos.toImmutable();
						bestDist = d;
					}
				}
			}
		}
		return best;
	}

	// ------------------------------------------------------------------ pomocnicze

	private static void click(MinecraftClient client, ClientPlayerEntity player, BlockPos pos) {
		BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
		client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
	}

	private static void select(ClientPlayerEntity player, int slot) {
		// interactBlock sam wysyla pakiet zmiany slotu, jesli slot sie zmienil
		player.getInventory().selectedSlot = slot;
	}

	private static boolean isWoodenBottomTrapdoor(BlockState state) {
		return state.isIn(BlockTags.TRAPDOORS)
				&& !state.isOf(Blocks.IRON_TRAPDOOR) // zelaznej nie da sie otworzyc reka
				&& state.get(Properties.BLOCK_HALF) == BlockHalf.BOTTOM;
	}

	private static boolean isHangingDripstone(BlockState state) {
		return state.isOf(Blocks.POINTED_DRIPSTONE)
				&& state.get(Properties.VERTICAL_DIRECTION) == Direction.DOWN;
	}

	private static int findDripstoneSlot(ClientPlayerEntity player) {
		PlayerInventory inv = player.getInventory();
		if (inv.getStack(inv.selectedSlot).isOf(Items.POINTED_DRIPSTONE)) return inv.selectedSlot;
		for (int i = 0; i < 9; i++) {
			if (inv.getStack(i).isOf(Items.POINTED_DRIPSTONE)) return i;
		}
		return -1;
	}

	private static int findEmptySlot(ClientPlayerEntity player) {
		PlayerInventory inv = player.getInventory();
		if (inv.getStack(inv.selectedSlot).isEmpty()) return inv.selectedSlot;
		for (int i = 0; i < 9; i++) {
			if (inv.getStack(i).isEmpty()) return i;
		}
		return -1;
	}

	private static void message(ClientPlayerEntity player, String text) {
		if (ticks - lastMsg > 100) {
			lastMsg = ticks;
			player.sendMessage(Text.literal(text), true);
		}
	}
}

