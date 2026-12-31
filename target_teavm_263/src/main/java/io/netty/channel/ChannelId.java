// minecraft-web by chiikabu (https://github.com/chiikabu)

package io.netty.channel;

import java.io.Serializable;

public interface ChannelId extends Serializable, Comparable<ChannelId> {
	String asShortText();

	String asLongText();
}
