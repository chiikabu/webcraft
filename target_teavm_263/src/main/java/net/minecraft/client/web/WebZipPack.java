// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public final class WebZipPack {
	static final int MAX_ENTRIES = 16384;
	static final long MAX_TOTAL_BYTES = 128L * 1024L * 1024L;
	static final int MAX_ENTRY_BYTES = 32 * 1024 * 1024;
	// Leave room for archive headers and compression overhead before making any JS/Wasm copies.
	static final int MAX_ARCHIVE_BYTES = (int) MAX_TOTAL_BYTES + MAX_ENTRY_BYTES;

	/** Check declared sizes before allocating, including metadata and duplicate records. */
	static final class Budget {
		private int count;
		private long total;

		int reserve(long size) throws IOException {
			if (++count > MAX_ENTRIES || size < 0 || size > MAX_ENTRY_BYTES || (total += size) > MAX_TOTAL_BYTES) {
				throw new IOException("World archive exceeds 16384 entries, 32 MiB per file or 128 MiB total");
			}
			return (int) size;
		}
	}

	static String worldPath(String path) throws IOException {
		String name = path.replace('\\', '/');
		if (name.isEmpty() || name.length() > 4096 || name.indexOf('\0') >= 0 || name.indexOf(':') >= 0
				|| name.startsWith("/") || name.contains("//") || ("/" + name + "/").contains("/../")) {
			throw new IOException("Unsafe path in world archive");
		}
		return name;
	}

	private WebZipPack() {
	}

	@Nullable
	public static Set<String> entryNames(final byte[] archive) {
		if (archive == null || archive.length < 4) {
			return null;
		}
		// A streaming fallback would drain every member of a rejected archive.
		Set<String> names = entryNamesFromCentralDirectory(archive, false);
		return names == null || names.isEmpty() ? null : names;
	}

	@Nullable
	private static Set<String> entryNamesFromCentralDirectory(final byte[] data, boolean world) {
		int len = data.length;
		if (len < 22) {
			return null;
		}
		int minEocd = Math.max(0, len - 65557);
		int eocd = -1;
		for (int i = len - 22; i >= minEocd; i--) {
			if (data[i] == 0x50 && data[i + 1] == 0x4B && data[i + 2] == 0x05 && data[i + 3] == 0x06) {
				int commentLen = u16(data, i + 20);
				if (i + 22 + commentLen == len) {
					eocd = i;
					break;
				}
			}
		}
		if (eocd < 0) {
			return null;
		}
		int totalEntries = u16(data, eocd + 10);
		long cdSize = u32(data, eocd + 12);
		long cdOff = u32(data, eocd + 16);
		if (totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOff == 0xFFFFFFFFL
				|| totalEntries > MAX_ENTRIES || cdOff + cdSize > eocd) {
			return null;
		}
		Set<String> names = new LinkedHashSet<>(Math.max(16, totalEntries));
		int pos = (int) cdOff;
		int cdEnd = (int) (cdOff + cdSize);
		Budget budget = new Budget();
		for (int i = 0; i < totalEntries; i++) {
			if (pos + 46 > cdEnd || u32(data, pos) != 0x02014B50L) {
				return null;
			}
			int nameLen = u16(data, pos + 28);
			int extraLen = u16(data, pos + 30);
			int commentLen = u16(data, pos + 32);
			int next = pos + 46 + nameLen + extraLen + commentLen;
			if (next > cdEnd || (world && nameLen > 4096)) {
				return null;
			}
			String name = new String(data, pos + 46, nameLen, java.nio.charset.StandardCharsets.UTF_8);
			try {
				budget.reserve(u32(data, pos + 24));
				name = world ? worldPath(name) : name.replace('\\', '/');
			} catch (IOException unsafe) {
				return null;
			}
			if (!name.endsWith("/") && !names.add(name)) {
				return null;
			}
			pos = next;
		}
		return names;
	}

	private static int u16(final byte[] b, final int o) {
		return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
	}

	private static long u32(final byte[] b, final int o) {
		return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
			| ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
	}

	@Nullable
	public static Map<String, byte[]> unzip(final byte[] archive) {
		return unzip(archive, false);
	}

	private static final class AbortableInputStream extends InputStream {
		private ByteArrayInputStream bytes;

		AbortableInputStream(byte[] archive) {
			bytes = new ByteArrayInputStream(archive);
		}

		@Override public int read() {
			return bytes == null ? -1 : bytes.read();
		}

		@Override public int read(byte[] buffer, int offset, int length) {
			return bytes == null ? -1 : bytes.read(buffer, offset, length);
		}

		@Override public void close() {
			bytes = null;
		}

		boolean aborted() {
			return bytes == null;
		}
	}

	@Nullable
	static Map<String, byte[]> unzip(final byte[] archive, boolean world) {
		Set<String> expected = archive == null ? null : entryNamesFromCentralDirectory(archive, world);
		if (expected == null) {
			return null;
		}
		Map<String, byte[]> entries = new LinkedHashMap<>();
		int count = 0;
		long totalBytes = 0L;
		AbortableInputStream source = new AbortableInputStream(archive);
		// Resources close in reverse order. Cut off input first and bypass TeaVM's
		// close-time skip(Long.MAX_VALUE), which can spin on a partial deflate stream at EOF.
		try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(source) {
			@Override public void closeEntry() throws IOException {
				if (!source.aborted()) super.closeEntry();
			}
		}; source) {
			java.util.zip.ZipEntry entry;
			byte[] buffer = new byte[8192];
			while ((entry = in.getNextEntry()) != null) {
				if (++count > MAX_ENTRIES) {
					return null;
				}
				String name = world ? worldPath(entry.getName()) : entry.getName().replace('\\', '/');
				if (entries.containsKey(name) || (!name.endsWith("/") && !expected.contains(name))) return null;
				long declared = entry.getSize();
				if (declared > MAX_ENTRY_BYTES || declared > MAX_TOTAL_BYTES - totalBytes) {
					return null;
				}
				int initCap = declared > 0L ? (int) Math.min(declared, 4L * 1024L * 1024L) : 1024;
				java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(initCap);
				int entryBytes = 0;
				int n;
				while ((n = in.read(buffer, 0, buffer.length)) > 0) {
					entryBytes += n;
					totalBytes += n;
					if (entryBytes > MAX_ENTRY_BYTES || totalBytes > MAX_TOTAL_BYTES) {
						return null;
					}
					out.write(buffer, 0, n);
				}
				if (n == 0) return null; // Never let getNextEntry drain an unfinished member.
				if (!name.endsWith("/")) {
					entries.put(name, out.toByteArray());
				}
			}
		} catch (Throwable e) {
			System.out.println("[26.3-web] not a readable zip: " + e);
			return null;
		}
		return entries.isEmpty() || !entries.keySet().equals(expected) ? null : entries;
	}
}
