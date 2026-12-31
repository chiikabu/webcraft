// minecraft-web by chiikabu (https://github.com/chiikabu)

package oshi.spi;

public final class SystemInfoFactory {
	private SystemInfoFactory() {
	}

	public static SystemInfoProvider create() {
		throw new UnsupportedOperationException("oshi unavailable in browser");
	}
}
