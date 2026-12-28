// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.multiplayer;

import java.util.function.Consumer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ClientboundKeyPacket;
import net.minecraft.util.crypto.SessionKeys;

public final class WebLoginHooks {
	private WebLoginHooks() {
	}

	@FunctionalInterface
	public interface SessionReadySink {
		void accept(SessionKeys sessionKeys, byte[] signature);
	}

	public static boolean beginRelayJoin(
		final ClientboundKeyPacket packet, final SessionKeys sessionKeys, final byte[] signature,
		final SessionReadySink onReady, final Consumer<Component> onFail
	) {
		// 26.4.1 X25519 key exchange runs natively in ClientHandshakePacketListenerImpl via pure-Java SessionKeyExchange.
		return false;
	}
}
