// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.lod;

import com.mojang.blaze3d.webgpu.WebGpuBackend;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * Vanilla-styled Minecraft 26.3 configuration screen for Webcraft's native WasmGC LOD engine
 * (opened when clicking {@code Configure...} on Distant Horizons or Bobby in the Mods screen).
 */
public class WebLodConfigScreen extends OptionsSubScreen {
	private static final int FULL_ROW_WIDTH = 310;
	private static final int HALF_ROW_WIDTH = 150;
	private static final int COL_SPACING = 10;
	private static final int MIN_DISTANCE = WebLodEngine.MIN_VANILLA_RENDER_DISTANCE;
	private static final int MAX_DISTANCE = Options.WEB263_LOD_MAX_RENDER_DISTANCE;

	private @Nullable StringWidget statusWidget;
	private @Nullable StringWidget feedbackWidget;
	private @Nullable CycleButton<Boolean> enabledButton;
	private @Nullable CycleButton<Boolean> sourceButton;
	private @Nullable DistanceSlider distanceSlider;
	private @Nullable Button clearCacheButton;
	private String feedbackMessage = "";
	private int tickCounter;

	public WebLodConfigScreen(final Screen lastScreen, final Options options, final @Nullable String modName) {
		super(
			lastScreen,
			options,
			Component.literal((modName != null && !modName.isEmpty() ? modName : "Distant Horizons") + " Settings")
		);
	}

	@Override
	protected void addTitle() {
		this.layout.removeChildren();
		this.layout.setHeaderHeight(38);
		LinearLayout header = this.layout.addToHeader(LinearLayout.vertical().spacing(2));
		header.defaultCellSetting().alignHorizontallyCenter();
		header.addChild(new StringWidget(this.title, this.font));
		this.statusWidget = header.addChild(new StringWidget(this.buildStatusComponent(), this.font));
	}

	@Override
	protected void addContents() {
		int rowW = Math.min(FULL_ROW_WIDTH, Math.max(200, this.width - 32));
		int halfW = Math.max(95, (rowW - COL_SPACING) / 2);

		LinearLayout body = this.layout.addToContents(LinearLayout.vertical().spacing(8));
		body.defaultCellSetting().alignHorizontallyCenter();

		LinearLayout topRow = body.addChild(LinearLayout.horizontal().spacing(COL_SPACING));
		this.enabledButton = topRow.addChild(
			CycleButton.onOffBuilder(WebLodEngine.isEnabled())
				.withTooltip(v -> Tooltip.create(Component.literal(
					"Uses Webcraft's native WasmGC LOD renderer in the browser.")))
				.create(0, 0, halfW, 20, Component.literal("LOD Engine"), (btn, val) -> {
					WebMods.setNativeLodEnabled(Boolean.TRUE.equals(val));
					this.feedbackMessage = "";
					this.refreshState();
				})
		);

		this.sourceButton = topRow.addChild(
			CycleButton.<Boolean>builder(
					v -> Component.literal(Boolean.TRUE.equals(v) ? "Visited + Distant" : "Visited Chunks"),
					WebLodEngine.isProceduralGenEnabled())
				.withValues(Boolean.FALSE, Boolean.TRUE)
				.withTooltip(WebLodConfigScreen::sourceTooltip)
				.create(0, 0, halfW, 20, Component.literal("LOD Source"), (btn, val) -> {
					WebLodEngine.setProceduralGenEnabled(Boolean.TRUE.equals(val));
					if (this.options != null) {
						this.options.save();
					}
					this.feedbackMessage = "";
					this.refreshState();
				})
		);

		this.distanceSlider = body.addChild(new DistanceSlider(rowW, this.currentDistanceChunks()));

		boolean inWorld = this.minecraft != null && this.minecraft.level != null;
		this.clearCacheButton = body.addChild(
			Button.builder(Component.literal("Clear Cached LODs for This World"), btn -> this.clearWorldCache())
				.width(rowW)
				.tooltip(Tooltip.create(Component.literal(inWorld
					? "Deletes saved LOD data for the current world/dimension and recaptures loaded chunks."
					: "Join a world first to clear its saved LOD cache.")))
				.build()
		);
		this.clearCacheButton.active = inWorld;

		this.feedbackWidget = body.addChild(new StringWidget(this.buildHintOrFeedbackComponent(), this.font));
		this.refreshState();
	}

	@Override
	protected void addOptions() {
	}

	@Override
	protected void addFooter() {
		int bw = Math.min(HALF_ROW_WIDTH, Math.max(96, (this.width - 28) / 2));
		LinearLayout row = this.layout.addToFooter(LinearLayout.horizontal().spacing(8));
		row.addChild(Button.builder(Component.literal("Reset Defaults"), btn -> this.resetDefaults()).width(bw).build());
		row.addChild(Button.builder(CommonComponents.GUI_DONE, btn -> this.onClose()).width(bw).build());
	}

	@Override
	public void tick() {
		super.tick();
		if (++this.tickCounter >= 10) {
			this.tickCounter = 0;
			this.updateStatusWidgets();
		}
	}

	private int currentDistanceChunks() {
		if (this.options != null && this.options.renderDistance() != null) {
			Integer v = this.options.renderDistance().get();
			if (v != null) {
				return Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, v.intValue()));
			}
		}
		return Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, WebLodEngine.getLodDistanceChunks()));
	}

	private void clearWorldCache() {
		int cleared = WebLodEngine.clearCurrentWorldCache();
		this.feedbackMessage = cleared > 0
			? ("Cleared " + cleared + " cached LOD " + (cleared == 1 ? "entry" : "entries") + " for this world.")
			: "Cleared current world LOD cache.";
		this.updateStatusWidgets();
	}

	private void resetDefaults() {
		WebLodEngine.resetConfigToDefaults();
		if (WebLodEngine.isEnabled()) {
			int def = WebLodEngine.isLowEndProfile()
				? WebLodEngine.LOW_END_DEFAULT_LOD_DISTANCE_CHUNKS
				: WebLodEngine.DESKTOP_FIRST_ENABLE_LOD_CHUNKS;
			WebMods.setNativeLodDistance(def);
		}
		this.feedbackMessage = "Reset LOD settings to defaults.";
		this.refreshState();
	}

	private void refreshState() {
		boolean enabled = WebLodEngine.isEnabled();
		if (this.enabledButton != null) {
			this.enabledButton.setValue(enabled);
		}
		if (this.sourceButton != null) {
			this.sourceButton.setValue(WebLodEngine.isProceduralGenEnabled());
			this.sourceButton.active = enabled;
		}
		if (this.distanceSlider != null) {
			this.distanceSlider.syncFromEngine(this.currentDistanceChunks(), enabled);
		}
		if (this.clearCacheButton != null) {
			boolean inWorld = this.minecraft != null && this.minecraft.level != null;
			this.clearCacheButton.active = inWorld;
		}
		this.updateStatusWidgets();
	}

	private void updateStatusWidgets() {
		if (this.statusWidget != null) {
			this.statusWidget.setMessage(this.buildStatusComponent());
		}
		if (this.feedbackWidget != null) {
			this.feedbackWidget.setMessage(this.buildHintOrFeedbackComponent());
		}
	}

	private Component buildStatusComponent() {
		String backend = WebGpuBackend.live() ? "WebGPU" : "WebGL2";
		String summary = WebLodEngine.getStatsSummary();
		ChatFormatting color;
		if (!WebLodEngine.isEnabled()) {
			color = ChatFormatting.GRAY;
		} else if (WebLodEngine.isInStandby()) {
			color = ChatFormatting.YELLOW;
		} else {
			color = ChatFormatting.GREEN;
		}
		return Component.literal(backend + " | " + summary).withStyle(color);
	}

	private Component buildHintOrFeedbackComponent() {
		if (!this.feedbackMessage.isEmpty()) {
			return Component.literal(this.feedbackMessage).withStyle(ChatFormatting.AQUA);
		}
		if (WebLodEngine.isEnabled() && WebLodEngine.isInStandby()) {
			int cap = WebLodEngine.maxRealChunksForVanilla();
			return Component.literal("Raise Render Distance above " + cap + " chunks to render LODs.")
				.withStyle(ChatFormatting.YELLOW);
		}
		if (WebLodEngine.isEnabled() && !WebLodEngine.isProceduralGenEnabled() && WebLodEngine.getCachedChunkCount() == 0) {
			return Component.literal("Tip: Set LOD Source to Visited + Distant to generate distant terrain.")
				.withStyle(ChatFormatting.GRAY);
		}
		return Component.empty();
	}

	private static Tooltip sourceTooltip(final Boolean distantApprox) {
		return Tooltip.create(Component.literal(
			Boolean.TRUE.equals(distantApprox)
				? "Renders saved visited chunks plus approximate terrain for unexplored distant chunks (singleplayer only)."
				: "Only renders exact saved LODs from chunks you have visited. Switch to Visited + Distant to preview unexplored horizons."
		));
	}

	private final class DistanceSlider extends AbstractSliderButton {
		private int chunks;

		DistanceSlider(final int width, final int initialChunks) {
			super(0, 0, width, 20, Component.empty(), toSliderPos(initialChunks));
			this.chunks = clampChunks(initialChunks);
			this.updateMessage();
		}

		private static int clampChunks(final int val) {
			return Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, val));
		}

		private static double toSliderPos(final int chunks) {
			return (double) (clampChunks(chunks) - MIN_DISTANCE) / (double) (MAX_DISTANCE - MIN_DISTANCE);
		}

		private static int fromSliderPos(final double pos) {
			double clamped = Math.max(0.0, Math.min(1.0, pos));
			return clampChunks((int) Math.round(MIN_DISTANCE + clamped * (MAX_DISTANCE - MIN_DISTANCE)));
		}

		void syncFromEngine(final int targetChunks, final boolean lodEnabled) {
			this.chunks = clampChunks(targetChunks);
			this.value = toSliderPos(this.chunks);
			this.active = lodEnabled;
			this.updateMessage();
		}

		@Override
		public boolean keyPressed(final KeyEvent event) {
			if (this.canChangeValue && (event.isLeft() || event.isRight())) {
				int next = clampChunks(this.chunks + (event.isLeft() ? -1 : 1));
				this.setValue(toSliderPos(next));
				return true;
			}
			return super.keyPressed(event);
		}

		@Override
		protected void updateMessage() {
			int realCap = WebLodEngine.maxRealChunksForVanilla();
			if (!WebLodEngine.isEnabled()) {
				this.setMessage(Component.literal("Render Distance: " + this.chunks + " chunks (LOD Off)"));
				return;
			}
			if (this.chunks > realCap) {
				this.setMessage(Component.literal(
					"Render Distance: " + this.chunks + " chunks (" + realCap + " real + LOD)"));
			} else {
				this.setMessage(Component.literal(
					"Render Distance: " + this.chunks + " chunks (vanilla only)"));
			}
		}

		@Override
		protected void applyValue() {
			int next = fromSliderPos(this.value);
			if (next == this.chunks) {
				return;
			}
			this.chunks = next;
			WebMods.setNativeLodDistance(next);
			WebLodConfigScreen.this.feedbackMessage = "";
			WebLodConfigScreen.this.updateStatusWidgets();
		}
	}
}
