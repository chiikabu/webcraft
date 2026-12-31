// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.system;

public enum Platform {
	FREEBSD("FreeBSD"),
	LINUX("Linux"),
	MACOSX("macOS"),
	WINDOWS("Windows");

	public enum Architecture {
		X64,
		X86,
		ARM64,
		ARM32,
		PPC64LE,
		RISCV64
	}

	private final String name;

	Platform(String name) {
		this.name = name;
	}

	public String getName() {
		return this.name;
	}

	public static Platform get() {
		return LINUX;
	}

	public static Architecture getArchitecture() {
		return Architecture.X64;
	}
}
