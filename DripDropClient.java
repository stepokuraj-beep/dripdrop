package pl.dripdrop;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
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
 * DripDrop - petla zrzucania dripstone'a na JEDNEJ klapie, z menu.
 *
 * Klawisz V otwiera menu:
 *   - przycisk wlacz/wylacz auto-drip (cel = klapa, na ktora patrzyles w chwili
 *     nacisniecia V, a jesli na zadna - najblizsza drewniana klapa w zasiegu),
 *   - suwak predkosci (dripy na sekunde).
 * Po zamknieciu menu (Esc / Gotowe) auto-drip dziala dalej.
 *
 * Co tick:
 *   1. klapa otwarta dluzej niz CLOSE_AFTER_TICKS  -> zamknij,
 *   2. pod klapa powietrze                         -> poloz pointed dripstone,
 *   3. pod klapa wisi dripstone                    -> otworz klape (dripstone spada).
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
	/** Najszybciej: co 3 ticki (ok. 6,7/s). Najwolniej: co 100 tickow (0,2/s). */
	private static final int MIN_CYCLE = 3;
	private static final int MAX_CYCLE = 100;
	private static final double MIN_RATE = 0.2;
	private static final double MAX_RATE = 6.7;
	/** Po tylu tickach przestajemy sledzic klape, ktorej nie da sie zamknac. */

	private static KeyBinding toggleKey;
	private static boolean enabled = false;
	private static BlockPos target = null;
	/** Co ile tickow zaczynamy nowy drip (20 tickow = 1 s). Ustawiane suwakiem w menu. */
	private static int cycleTicks = 10;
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
		ClientTickEvents.END_CLIENT_TICK.register(DripDropClient::tick);
	}

	private static void tick(MinecraftClient client) {
		ticks++;

		while (toggleKey.wasPressed()) {
			if (client.player != null && client.world != null && client.currentScreen == null) {
				client.setScreen(new DripScreen(pickTarget(client)));
			}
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

		// odstep miedzy dripami (suwak w menu)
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

	/** Klapa, na ktora patrzysz, a jesli na zadna - najblizsza w zasiegu (albo null). */
	private static BlockPos pickTarget(MinecraftClient client) {
		ClientPlayerEntity player = client.player;
		ClientWorld world = client.world;
		if (player == null || world == null) return null;

		if (client.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
			if (isWoodenBottomTrapdoor(world.getBlockState(hit.getBlockPos()))) {
				return hit.getBlockPos();
			}
		}
		return findNearestTrapdoor(player, world);
	}

	private static void enableTarget(MinecraftClient client, BlockPos pos) {
		target = pos;
		openedAt = -1000;
		enabled = true;
		if (client.player != null) {
			client.player.sendMessage(Text.literal("DripDrop: ON  klapa " + pos.getX() + " " + pos.getY() + " " + pos.getZ()), true);
		}
	}

	private static void disable(MinecraftClient client, String msg) {
		enabled = false;
		target = null;
		client.options.sneakKey.setPressed(false);
		if (msg != null && client.player != null) {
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

	// ------------------------------------------------------------------ menu

	private static class DripScreen extends Screen {
		private final BlockPos pending;
		private ButtonWidget toggleButton;

		DripScreen(BlockPos pending) {
			super(Text.literal("DripDrop"));
			this.pending = pending;
		}

		@Override
		protected void init() {
			int cx = this.width / 2;
			int cy = this.height / 2;

			toggleButton = ButtonWidget.builder(toggleLabel(), b -> onToggle())
					.dimensions(cx - 100, cy - 30, 200, 20)
					.build();
			addDrawableChild(toggleButton);

			addDrawableChild(new SpeedSlider(cx - 100, cy, 200, 20));

			addDrawableChild(ButtonWidget.builder(Text.literal("Gotowe"), b -> this.close())
					.dimensions(cx - 100, cy + 30, 200, 20)
					.build());
		}

		private Text toggleLabel() {
			return Text.literal("Auto-drip: " + (enabled ? "WLACZONY" : "WYLACZONY"));
		}

		private void onToggle() {
			MinecraftClient client = MinecraftClient.getInstance();
			if (enabled) {
				disable(client, "DripDrop: OFF");
			} else if (pending != null) {
				enableTarget(client, pending);
			}
			toggleButton.setMessage(toggleLabel());
		}

		@Override
		public void render(DrawContext context, int mouseX, int mouseY, float delta) {
			super.render(context, mouseX, mouseY, delta);
			int cx = this.width / 2;
			int cy = this.height / 2;

			context.drawCenteredTextWithShadow(this.textRenderer, this.title, cx, cy - 70, 0xFFFFFF);

			BlockPos shown = (enabled && target != null) ? target : pending;
			Text info = shown != null
					? Text.literal("Klapa: " + shown.getX() + " " + shown.getY() + " " + shown.getZ())
					: Text.literal("Brak klapy - najedz na klape i nacisnij V");
			context.drawCenteredTextWithShadow(this.textRenderer, info, cx, cy - 50, 0xAAAAAA);
		}

		@Override
		public boolean shouldPause() {
			return false;
		}
	}

	/** Suwak: lewo = wolno (0,2/s), prawo = szybko (6,7/s). */
	private static class SpeedSlider extends SliderWidget {
		SpeedSlider(int x, int y, int width, int height) {
			super(x, y, width, height, Text.empty(), rateToSlider(20.0 / cycleTicks));
			updateMessage();
		}

		@Override
		protected void updateMessage() {
			setMessage(Text.literal("Predkosc: " + String.format("%.1f", sliderToRate(this.value)) + " dripa/s"));
		}

		@Override
		protected void applyValue() {
			double rate = sliderToRate(this.value);
			cycleTicks = Math.max(MIN_CYCLE, Math.min(MAX_CYCLE, (int) Math.round(20.0 / rate)));
		}
	}

	private static double sliderToRate(double value) {
		double rate = MIN_RATE + value * (MAX_RATE - MIN_RATE);
		return Math.round(rate * 10.0) / 10.0;
	}

	private static double rateToSlider(double rate) {
		double v = (rate - MIN_RATE) / (MAX_RATE - MIN_RATE);
		return Math.max(0.0, Math.min(1.0, v));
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

