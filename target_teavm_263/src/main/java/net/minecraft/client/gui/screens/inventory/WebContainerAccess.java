package net.minecraft.client.gui.screens.inventory;

import net.minecraft.world.inventory.Slot;

/**
 * Package-local accessor for protected layout and hover fields on {@link AbstractContainerScreen},
 * avoiding an unnecessary Mojang patch file.
 */
public final class WebContainerAccess {
	private WebContainerAccess() {
	}

	public static int leftPos(AbstractContainerScreen<?> screen) {
		return screen != null ? screen.leftPos : 0;
	}

	public static int topPos(AbstractContainerScreen<?> screen) {
		return screen != null ? screen.topPos : 0;
	}

	public static int imageWidth(AbstractContainerScreen<?> screen) {
		return screen != null ? screen.imageWidth : 0;
	}

	public static int imageHeight(AbstractContainerScreen<?> screen) {
		return screen != null ? screen.imageHeight : 0;
	}

	public static Slot hoveredSlot(AbstractContainerScreen<?> screen) {
		if (screen == null) {
			return null;
		}
		net.minecraft.client.gui.components.inventory.SlotWidget widget = screen.getHoveredSlot();
		return widget != null ? widget.slot() : null;
	}
}
