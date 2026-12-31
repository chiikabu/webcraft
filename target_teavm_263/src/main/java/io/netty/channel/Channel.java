// minecraft-web by chiikabu (https://github.com/chiikabu)

package io.netty.channel;

import io.netty.buffer.ByteBufAllocator;
import io.netty.util.AttributeMap;
import java.net.SocketAddress;

public interface Channel extends AttributeMap {
	default ChannelId id() {
		final String text = Integer.toHexString(System.identityHashCode(this));
		return new ChannelId() {
			@Override
			public String asShortText() {
				return text;
			}

			@Override
			public String asLongText() {
				return text;
			}

			@Override
			public int compareTo(ChannelId other) {
				return text.compareTo(other.asLongText());
			}
		};
	}

	SocketAddress remoteAddress();

	SocketAddress localAddress();

	ChannelPipeline pipeline();

	ChannelConfig config();

	EventLoop eventLoop();

	ByteBufAllocator alloc();

	boolean isOpen();

	boolean isActive();

	default boolean isWritable() {
		return this.isActive();
	}

	default boolean isRegistered() {
		return this.isOpen();
	}

	ChannelFuture close();

	ChannelFuture closeFuture();

	Channel read();

	Channel flush();

	ChannelPromise newPromise();

	ChannelPromise voidPromise();

	default ChannelFuture newSucceededFuture() {
		ChannelPromise promise = this.newPromise();
		promise.trySuccess();
		return promise;
	}

	default ChannelFuture newFailedFuture(final Throwable cause) {
		ChannelPromise promise = this.newPromise();
		promise.tryFailure(cause);
		return promise;
	}

	ChannelFuture write(Object msg);

	ChannelFuture write(Object msg, ChannelPromise promise);

	ChannelFuture writeAndFlush(Object msg);

	ChannelFuture writeAndFlush(Object msg, ChannelPromise promise);
}
