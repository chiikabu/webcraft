// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.authlib.services.signaling;

import com.mojang.authlib.services.MinecraftServicesDiscoveryService;
import com.mojang.authlib.services.response.FriendUpdate;
import com.mojang.authlib.services.response.PresenceStatusDto;
import java.net.Proxy;
import java.util.function.Consumer;

public final class MinecraftServicesSignalingService implements AutoCloseable {
	public MinecraftServicesSignalingService(String accessToken, Proxy proxy, MinecraftServicesDiscoveryService discoveryService) {
	}

	public synchronized void start() {
	}

	public void addPresenceListener(Consumer<PresenceStatusDto> listener) {
	}

	public void addFriendsListener(Consumer<FriendUpdate> listener) {
	}

	@Override
	public synchronized void close() {
	}
}
