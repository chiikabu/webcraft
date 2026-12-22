// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PlainTextButton;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

public class CreditsScreen extends Screen {
	private static final String DISPLAY_NAME = "webcraft";
	private static final Component TITLE = Component.literal(Credits.BUTTON);
	private static final String PREFIX = DISPLAY_NAME + " by ";
	private static final int GREY = -6250336;
	private static int lineFrames;

	private final Screen lastScreen;

	public CreditsScreen(final Screen lastScreen) {
		super(TITLE);
		this.lastScreen = lastScreen;
	}

	public static Button button(final Screen parent, final int x, final int y, final int width) {
		return Button.builder(TITLE, button -> Minecraft.getInstance().gui.setScreen(new CreditsScreen(parent)))
			.bounds(x, y, width, 20)
			.build();
	}

	/**
	 * Hover-underlined clickable author link ({@code chiikabu}) positioned
	 * directly after {@code webcraft by } in the bottom-left of the Title Screen.
	 */
	public static PlainTextButton authorButton(final Screen parent, final Font font, final int height) {
		Component label = Component.literal(Credits.AUTHOR);
		int x = 2 + font.width(PREFIX);
		int width = font.width(label);
		return new PlainTextButton(
			x,
			height - 20,
			width,
			10,
			label,
			button -> Minecraft.getInstance().gui.setScreen(new CreditsScreen(parent)),
			font
		);
	}

	static String formatVersionLabel(final @Nullable String rawVersion) {
		String trimmed = rawVersion == null ? "" : rawVersion.trim();
		if (trimmed.isEmpty() || trimmed.toLowerCase(Locale.ROOT).startsWith("webcraft")) {
			return trimmed;
		}
		return "webcraft-" + trimmed;
	}

	public static void line(final GuiGraphicsExtractor graphics, final Font font, final int height, final int color) {
		graphics.text(font, PREFIX, 2, height - 20, color);
		lineFrames++;
		String version = formatVersionLabel(WebUpdater.currentVersion());
		if (!version.isEmpty()) {
			graphics.text(font, version, 2, height - 30, color);
		}
	}

	public static void install() {
	}

	public static Button.OnPress guard(final Screen screen, final Button.OnPress action) {
		return button -> {
			if (lineFrames > 0 && hasButton(screen)) {
				action.onPress(button);
			}
		};
	}

	private static boolean hasButton(final Screen screen) {
		for (GuiEventListener child : screen.children()) {
			if (child instanceof Button button) {
				String text = button.getMessage().getString();
				if (Credits.AUTHOR.equals(text) || Credits.BUTTON.equals(text)) {
					return true;
				}
			}
		}
		return false;
	}

	@Override
	protected void init() {
		int y = this.height / 2 + 44;
		this.addRenderableWidget(
			Button.builder(Component.literal("GitHub"), button -> com.mojang.blaze3d.Blaze3D.openUri(java.net.URI.create(Credits.URL)))
				.bounds(this.width / 2 - 100, y, 98, 20)
				.build()
		);
		this.addRenderableWidget(
			Button.builder(CommonComponents.GUI_DONE, button -> this.onClose()).bounds(this.width / 2 + 2, y, 98, 20).build()
		);
	}

	@Override
	public void onClose() {
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics, final int mouseX, final int mouseY, final float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);
		int x = this.width / 2;
		int y = this.height / 2 - 50;
		graphics.centeredText(this.font, this.title, x, 15, -1);
		graphics.centeredText(this.font, Component.literal(DISPLAY_NAME), x, y, -1);
		graphics.centeredText(this.font, Component.literal("Minecraft: Java Edition in the browser"), x, y + 14, GREY);
		graphics.centeredText(this.font, Component.literal("Made by " + Credits.AUTHOR), x, y + 38, -1);
		graphics.centeredText(this.font, Component.literal(Credits.GITHUB), x, y + 52, GREY);
		graphics.centeredText(this.font, Component.literal("Contributors: JMLambo"), x, y + 72, GREY);
	}
}
