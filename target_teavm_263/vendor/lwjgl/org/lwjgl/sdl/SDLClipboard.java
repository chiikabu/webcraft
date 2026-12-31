// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.sdl;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public final class SDLClipboard {
	private SDLClipboard() {
	}

	public static boolean SDL_SetClipboardText(CharSequence text) {
		return SDLBrowser.setClipboard(text == null ? "" : text.toString());
	}

	public static boolean SDL_SetClipboardText(ByteBuffer text) {
		if (text == null) {
			return SDLBrowser.setClipboard("");
		}
		int pos = text.position();
		int lim = text.limit();
		int end = pos;
		while (end < lim && text.get(end) != 0) {
			end++;
		}
		byte[] bytes = new byte[end - pos];
		for (int i = 0; i < bytes.length; i++) {
			bytes[i] = text.get(pos + i);
		}
		return SDLBrowser.setClipboard(new String(bytes, StandardCharsets.UTF_8));
	}

	public static String SDL_GetClipboardText() {
		return SDLBrowser.clipboard();
	}

	public static boolean SDL_HasClipboardText() {
		return !SDLBrowser.clipboard().isEmpty();
	}

	public static boolean SDL_SetPrimarySelectionText(CharSequence text) {
		return true;
	}

	public static String SDL_GetPrimarySelectionText() {
		return "";
	}

	public static boolean SDL_HasPrimarySelectionText() {
		return false;
	}

	public static boolean SDL_ClearClipboardData() {
		return SDLBrowser.setClipboard("");
	}
}
