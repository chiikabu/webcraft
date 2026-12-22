// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.blaze3d.Blaze3D;
import java.net.URI;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.FittingMultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LayoutSettings;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.web.mods.ModsScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import org.jspecify.annotations.Nullable;

/**
 * Native Minecraft popup screen displaying mod compatibility and runtime diagnostics,
 * replacing the HTML overlay that previously appeared over the loading splash.
 */
public class WebModErrorsScreen extends Screen {
	private static final String DISCORD_URL = "https://discord.gg/NraC6mKXZj";
	private static final int HEADER_HEIGHT = 44;
	private static final int FOOTER_HEIGHT = 52;
	private static final int MAX_TEXT_WIDTH = 380;
	private static final int BUTTON_WIDTH = 112;
	private static final int BUTTON_GAP = 8;
	private static final int DETAIL_COLOR = 0xF0A878;

	private final @Nullable Screen lastScreen;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, HEADER_HEIGHT, FOOTER_HEIGHT);
	private StringWidget heading;
	private StringWidget subtitle;
	private FittingMultiLineTextWidget details;
	private StringWidget statusLine;
	private Button copyButton;
	private Button discordButton;
	private @Nullable Button modsButton;
	private Button doneButton;
	private int shownRevision = -1;
	private String customStatus = "";

	public WebModErrorsScreen(final @Nullable Screen lastScreen) {
		super(Component.literal("Mod Errors"));
		this.lastScreen = lastScreen;
	}

	@Override
	protected void init() {
		this.shownRevision = WebModErrors.revision();

		LinearLayout header = this.layout.addToHeader(LinearLayout.vertical().spacing(4));
		this.heading = header.addChild(new StringWidget(headingComponent(), this.font), LayoutSettings::alignHorizontallyCenter);
		this.subtitle = header.addChild(new StringWidget(subtitleComponent(), this.font), LayoutSettings::alignHorizontallyCenter);

		this.details = this.layout.addToContents(
			new FittingMultiLineTextWidget(0, 0, this.textWidth(), this.textHeight(), buildBody(), this.font));

		LinearLayout footer = this.layout.addToFooter(LinearLayout.vertical().spacing(5));
		this.statusLine = footer.addChild(new StringWidget(statusComponent(), this.font), LayoutSettings::alignHorizontallyCenter);

		LinearLayout buttons = footer.addChild(LinearLayout.horizontal().spacing(BUTTON_GAP), LayoutSettings::alignHorizontallyCenter);
		int buttonWidth = this.buttonWidth();
		this.copyButton = buttons.addChild(
			Button.builder(Component.literal("Copy Report"), button -> this.copyReport())
				.width(buttonWidth)
				.tooltip(Tooltip.create(Component.literal("Copy the sanitized mod error report to your clipboard")))
				.build());
		this.discordButton = buttons.addChild(
			Button.builder(Component.literal("Join Discord"), button -> this.openDiscord())
				.width(buttonWidth)
				.tooltip(Tooltip.create(Component.literal("Open the Webcraft Discord invite")))
				.build());
		if (!(this.lastScreen instanceof ModsScreen)) {
			this.modsButton = buttons.addChild(
				Button.builder(Component.literal("Open Mods"), button -> {
					WebModErrors.clear();
					this.minecraft.gui.setScreen(ModsScreen.create(this.lastScreen));
				}).width(buttonWidth).build());
		}
		this.doneButton = buttons.addChild(
			Button.builder(CommonComponents.GUI_DONE, button -> this.onClose())
				.width(buttonWidth)
				.build());

		this.layout.visitWidgets(this::addRenderableWidget);
		this.repositionElements();
	}

	private int textWidth() {
		return Math.max(140, Math.min(MAX_TEXT_WIDTH, this.width - 36));
	}

	private int textHeight() {
		return Math.max(48, this.height - HEADER_HEIGHT - FOOTER_HEIGHT - 8);
	}

	private int buttonWidth() {
		int count = this.lastScreen instanceof ModsScreen ? 3 : 4;
		return Math.max(1, Math.min(BUTTON_WIDTH, (this.width - 16 - (count - 1) * BUTTON_GAP) / count));
	}

	@Override
	protected void repositionElements() {
		if (this.heading != null) {
			this.heading.setMaxWidth(Math.max(80, this.width - 20));
		}
		if (this.subtitle != null) {
			this.subtitle.setMaxWidth(Math.max(80, this.width - 20));
		}
		if (this.details != null) {
			this.details.setWidth(this.textWidth());
			this.details.setHeight(this.textHeight());
			this.details.minimizeHeight();
		}
		if (this.statusLine != null) {
			this.statusLine.setMaxWidth(Math.max(80, this.width - 20));
		}
		int buttonWidth = this.buttonWidth();
		if (this.copyButton != null) {
			this.copyButton.setWidth(buttonWidth);
			this.copyButton.setMessage(this.buttonLabel(buttonWidth, "Copy Report", "Copy"));
		}
		if (this.discordButton != null) {
			this.discordButton.setWidth(buttonWidth);
			this.discordButton.setMessage(this.buttonLabel(buttonWidth, "Join Discord", "Discord"));
		}
		if (this.modsButton != null) {
			this.modsButton.setWidth(buttonWidth);
			this.modsButton.setMessage(this.buttonLabel(buttonWidth, "Open Mods", "Mods"));
		}
		if (this.doneButton != null) {
			this.doneButton.setWidth(buttonWidth);
		}
		this.layout.arrangeElements();
	}

	private Component buttonLabel(final int width, final String label, final String compact) {
		return Component.literal(this.font.width(label) + 8 <= width ? label : compact);
	}

	@Override
	public void tick() {
		super.tick();
		int rev = WebModErrors.revision();
		if (rev != this.shownRevision) {
			this.shownRevision = rev;
			WebModErrors.markShown();
			if (WebModErrors.count() <= 0) {
				this.minecraft.gui.setScreen(this.lastScreen);
				return;
			}
			if (this.heading != null) {
				this.heading.setMessage(headingComponent());
			}
			if (this.subtitle != null) {
				this.subtitle.setMessage(subtitleComponent());
			}
			if (this.details != null) {
				this.details.setMessage(buildBody());
			}
			if (this.statusLine != null && this.customStatus.isEmpty()) {
				this.statusLine.setMessage(statusComponent());
			}
			this.repositionElements();
		}
	}

	private void copyReport() {
		this.customStatus = WebModErrors.copyReport(this.minecraft);
		if (this.statusLine != null) {
			this.statusLine.setMessage(Component.literal(this.customStatus).withStyle(ChatFormatting.GREEN));
			this.repositionElements();
		}
	}

	private void openDiscord() {
		try {
			Blaze3D.openUri(URI.create(DISCORD_URL));
		} catch (Throwable ignored) {
		}
	}

	@Override
	public void onClose() {
		WebModErrors.clear();
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	private static Component headingComponent() {
		int n = WebModErrors.count();
		String label = n <= 1 ? "Mod Error" : (n + " Mod Errors");
		return Component.literal(label).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD);
	}

	private static Component subtitleComponent() {
		String text = WebModErrors.overflowed()
			? "Showing the first 12 errors. See the browser console for more."
			: "Some mods could not load or reported errors.";
		return Component.literal(text).withStyle(ChatFormatting.GRAY);
	}

	private Component statusComponent() {
		if (!this.customStatus.isEmpty()) {
			return Component.literal(this.customStatus).withStyle(ChatFormatting.GREEN);
		}
		return Component.literal("Need help? Copy the report and share it in Discord.").withStyle(ChatFormatting.DARK_GRAY);
	}

	private static Component buildBody() {
		String raw = WebModErrors.encodedItems();
		if (raw == null || raw.isEmpty()) {
			return Component.literal("No mod errors recorded.").withStyle(ChatFormatting.GRAY);
		}
		MutableComponent out = Component.empty();
		String[] records = raw.split("\u001e");
		int shown = 0;
		Style detailStyle = Style.EMPTY.withColor(DETAIL_COLOR);
		for (int i = 0; i < records.length; i++) {
			String rec = records[i];
			if (rec == null || rec.isEmpty()) {
				continue;
			}
			String[] parts = rec.split("\u001f", -1);
			String mod = parts.length > 0 ? parts[0] : "Mod loader";
			String side = parts.length > 1 ? parts[1] : "Client";
			String stage = parts.length > 2 ? parts[2] : "Loading";
			String detail = parts.length > 3 ? parts[3] : "";
			if (shown > 0) {
				out.append("\n\n");
			}
			out.append(Component.literal(mod).withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD));
			if (!side.isEmpty()) {
				out.append(Component.literal("  (" + side + ")").withStyle(ChatFormatting.DARK_GRAY));
			}
			if (!stage.isEmpty()) {
				out.append("\n");
				out.append(Component.literal(stage).withStyle(ChatFormatting.GRAY));
			}
			if (!detail.isEmpty()) {
				out.append("\n");
				out.append(Component.literal(detail).setStyle(detailStyle));
			}
			shown++;
		}
		if (shown == 0) {
			return Component.literal("No mod errors recorded.").withStyle(ChatFormatting.GRAY);
		}
		return out;
	}
}
