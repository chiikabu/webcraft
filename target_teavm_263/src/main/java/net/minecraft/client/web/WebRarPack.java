// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;

/** Non-solid RAR 4 (unpack 29) and RAR 5. The output file itself is the LZ dictionary. */
final class WebRarPack {
	private static final byte[] MAGIC = {'R', 'a', 'r', '!', 26, 7};
	private final byte[] bytes;
	private final Map<String, byte[]> files = new LinkedHashMap<>();
	private final WebZipPack.Budget budget = new WebZipPack.Budget();
	private int pos;
	private int limit;
	private boolean main;

	private WebRarPack(byte[] bytes) {
		this.bytes = bytes;
		limit = bytes.length;
	}

	static boolean matches(byte[] bytes) {
		if (bytes.length < 7) return false;
		for (int i = 0; i < MAGIC.length; i++) {
			if (bytes[i] != MAGIC[i]) return false;
		}
		return bytes[6] == 0 || (bytes[6] == 1 && bytes.length >= 8 && bytes[7] == 0);
	}

	static Map<String, byte[]> unpack(byte[] bytes) throws IOException {
		if (!matches(bytes)) throw invalid();
		WebRarPack rar = new WebRarPack(bytes);
		boolean five = bytes[6] == 1;
		rar.pos = five ? 8 : 7;
		for (int i = 0; i < WebZipPack.MAX_ENTRIES + 2; i++) {
			if (five ? rar.header5() : rar.header4()) {
				if (!rar.main) throw invalid();
				return rar.files;
			}
		}
		throw new IOException("Too many RAR headers");
	}

	private static IOException invalid() {
		return new IOException("Corrupt or truncated RAR archive");
	}

	private static IOException unsupported(String feature) {
		return new IOException("Unsupported RAR feature (" + feature + "). Extract the world and import it as ZIP.");
	}

	private int take(int size) throws IOException {
		if (size < 0 || size > limit - pos) throw invalid();
		pos += size;
		return pos - size;
	}

	private int u8() throws IOException {
		return bytes[take(1)] & 255;
	}

	private int u16() throws IOException {
		return u8() | u8() << 8;
	}

	private int i32() throws IOException {
		return u16() | u16() << 16;
	}

	// Size fields are bounded by the enclosing buffer. RAR permits padded vint encodings.
	private int vint() throws IOException {
		int value = 0;
		for (int shift = 0; shift < 70; shift += 7) {
			int b = u8();
			if (shift >= 28 && (b & 127) > (shift == 28 ? 7 : 0)) throw invalid();
			value |= (b & 127) << shift;
			if (b < 128) return value;
		}
		throw invalid();
	}

	private String name(int length) throws IOException {
		if (length > 4096) throw invalid();
		return WebZipPack.worldPath(new String(bytes, take(length), length, StandardCharsets.UTF_8));
	}

	private static int crc(byte[] data, int offset, int length) {
		CRC32 crc = new CRC32();
		crc.update(data, offset, length);
		return (int) crc.getValue();
	}

	private void flags(boolean encrypted, boolean volume, boolean solid) throws IOException {
		if (encrypted) throw unsupported("encrypted files or headers");
		if (volume) throw unsupported("split or multi-volume archive");
		if (solid) throw unsupported("solid archive");
	}

	private boolean header4() throws IOException {
		int start = pos;
		int checksum = u16();
		int type = u8();
		int flags = u16();
		int size = u16();
		if (size < 7 || size > limit - start || (crc(bytes, start + 2, size - 2) & 65535) != checksum) throw invalid();
		limit = start + size;
		if (type == 0x73 && !main) {
			flags((flags & 128) != 0, (flags & 1) != 0, (flags & 8) != 0);
			take(6);
			main = true;
			finishHeader();
		} else if (type == 0x74 && main) {
			flags((flags & 4) != 0, (flags & 3) != 0, (flags & 16) != 0);
			int packed = i32();
			int sizeOut = i32();
			int os = u8();
			int expected = i32();
			take(4);
			int version = u8();
			int method = u8() - 0x30;
			int nameSize = u16();
			int attr = i32();
			if ((flags & 256) != 0 && (i32() != 0 || i32() != 0)) throw unsupported("large files");
			if (method != 0 && version != 29 && version != 36) throw unsupported("old compression version");
			if (os == 3 && (attr & 0xf000) == 0xa000) throw unsupported("symbolic link");
			String path = name(nameSize);
			finishHeader();
			file(false, path, (flags & 0xe0) == 0xe0, method, packed, sizeOut, true, expected);
		} else if (type == 0x7b) {
			flags(false, (flags & 1) != 0, false);
			return true;
		} else {
			throw unsupported("RAR4 header type " + type);
		}
		return false;
	}

	private boolean header5() throws IOException {
		int checksum = i32();
		int start = pos;
		int size = vint();
		if (size > 2 * 1024 * 1024 || size > limit - pos) throw invalid();
		limit = pos + size;
		if (crc(bytes, start, limit - start) != checksum) throw invalid();
		int type = vint();
		int flags = vint();
		flags(type == 4, (flags & 24) != 0, false);
		int extra = (flags & 1) != 0 ? vint() : 0;
		int packed = (flags & 2) != 0 ? vint() : 0;
		if (extra > limit - pos) throw invalid();
		if (type == 1 && !main) {
			int archiveFlags = vint();
			flags(false, (archiveFlags & 3) != 0, (archiveFlags & 4) != 0);
			main = true;
		} else if (type == 2 && main) {
			int fileFlags = vint();
			if ((fileFlags & 8) != 0) throw unsupported("unknown unpacked size");
			int sizeOut = vint();
			vint(); // attributes
			if ((fileFlags & 2) != 0) take(4);
			boolean hasCrc = (fileFlags & 4) != 0;
			int expected = hasCrc ? i32() : 0;
			int info = vint();
			flags(false, false, (info & 64) != 0);
			int method = (info >> 7) & 7;
			if (method != 0 && (info & 63) != 0) throw unsupported("new compression version");
			vint(); // host OS
			String path = name(vint());
			if (pos > limit - extra) throw invalid();
			pos = limit - extra;
			while (pos < limit) {
				int length = vint();
				if (length < 1 || length > limit - pos) throw invalid();
				int next = pos + length;
				int field = vint();
				if (pos > next) throw invalid();
				if (field == 1) throw unsupported("encrypted file");
				if (field == 5) throw unsupported("file redirection");
				pos = next;
			}
			finishHeader();
			file(true, path, (fileFlags & 1) != 0, method, packed, sizeOut, hasCrc, expected);
			return false;
		} else if (type == 5) {
			flags(false, (vint() & 1) != 0, false);
			return true;
		} else if (type != 3) {
			throw unsupported("RAR5 header type " + type);
		}
		finishHeader();
		take(packed); // optional service data
		return false;
	}

	private void finishHeader() {
		pos = limit;
		limit = bytes.length;
	}

	private void file(boolean five, String path, boolean directory, int method, int packed, int size,
			boolean hasCrc, int expected) throws IOException {
		budget.reserve(size);
		int offset = take(packed);
		if (directory) {
			if (packed != 0 || size != 0) throw invalid();
			return;
		}
		if (path.endsWith("/") || files.containsKey(path)) throw invalid();
		if (method < 0 || method > 5) throw unsupported("compression method");
		byte[] data;
		if (method == 0) {
			if (size != packed) throw invalid();
			data = Arrays.copyOfRange(bytes, offset, pos);
		} else {
			if (packed > WebZipPack.MAX_ENTRY_BYTES || packed == 0) throw invalid();
			data = new Decoder(five, bytes, offset, packed, size).decode();
		}
		if (hasCrc && crc(data, 0, size) != expected) throw new IOException("RAR file CRC32 mismatch");
		files.put(path, data);
	}

	/** Canonical Huffman codes, MSB first. Incomplete alphabets are legal for unused slots. */
	private static final class Codes {
		private final int[] count = new int[16];
		private final int[] symbols;

		Codes(int[] lengths, int start, int size) throws IOException {
			symbols = new int[size];
			for (int i = 0; i < size; i++) count[lengths[start + i]]++;
			int free = 1, p = 0;
			for (int bits = 1; bits <= 15; bits++) {
				free = free * 2 - count[bits];
				if (free < 0) throw invalid();
				for (int i = 0; i < size; i++) {
					if (lengths[start + i] == bits) symbols[p++] = i;
				}
			}
		}

		int symbol(Decoder in) throws IOException {
			int code = 0, index = 0;
			for (int bits = 1; bits <= 15; bits++) {
				code = code * 2 + in.read(1);
				if (code < count[bits]) return symbols[index + code];
				code -= count[bits];
				index += count[bits];
			}
			throw invalid();
		}
	}

	private static final class Decoder {
		private final boolean five;
		private final byte[] input, out;
		private final int base, end;
		private int bit, stop, written;
		private final int[] lengths;
		private Codes literal, distance, low, repeat;
		private final int[] recent = new int[4];
		private int lastLength, lowValue, lowRun;

		Decoder(boolean five, byte[] input, int base, int packed, int size) {
			this.five = five;
			this.input = input;
			this.base = base;
			stop = end = packed * 8;
			out = new byte[size];
			lengths = new int[five ? 430 : 404];
		}

		int read(int n) throws IOException {
			if (bit + n > stop) throw invalid();
			int value = 0;
			while (n > 0) {
				int left = 8 - (bit & 7);
				int k = Math.min(n, left);
				value = (value << k) | ((input[base + (bit >> 3)] >> (left - k)) & ((1 << k) - 1));
				bit += k;
				n -= k;
			}
			return value;
		}

		private void tables(boolean delta) throws IOException {
			int[] sizes = new int[20];
			for (int i = 0; i < sizes.length;) {
				int n = read(4);
				int zeros = n == 15 ? read(4) : 0;
				if (zeros == 0) sizes[i++] = n;
				else i += zeros + 2;
			}
			Codes code = new Codes(sizes, 0, 20);
			for (int i = 0; i < lengths.length;) {
				int n = code.symbol(this);
				if (n < 16) {
					lengths[i] = (n + (delta ? lengths[i] : 0)) & 15;
					i++;
				} else {
					int run = (n & 1) == 0 ? 3 + read(3) : 11 + read(7);
					if (n < 18 && i == 0) throw invalid();
					int value = n < 18 ? lengths[i - 1] : 0;
					if (run > lengths.length - i) throw invalid();
					Arrays.fill(lengths, i, i + run, value);
					i += run;
				}
			}
			int a = five ? 306 : 299, b = five ? 64 : 60, c = five ? 16 : 17;
			literal = new Codes(lengths, 0, a);
			distance = new Codes(lengths, a, b);
			low = new Codes(lengths, a + b, c);
			repeat = new Codes(lengths, a + b + c, lengths.length - a - b - c);
			lowRun = lowValue = 0;
		}

		byte[] decode() throws IOException {
			boolean last = false;
			int blocks = 0;
			while (!last) {
				if (++blocks > 65536) throw invalid();
				stop = end;
				if (five) {
					int flags = read(8), check = read(8) ^ flags ^ 0x5a;
					int count = 1 + ((flags >> 3) & 3);
					if (count > 3) throw invalid();
					int size = 0;
					for (int j = 0; j < count; j++) {
						int b = read(8);
						check ^= b;
						size |= b << (j * 8);
					}
					if (check != 0 || size == 0 || size > (end - bit) / 8) throw invalid();
					stop = bit + size * 8 - 7 + (flags & 7);
					last = (flags & 64) != 0;
					if ((flags & 128) != 0) tables(false);
					if (literal == null) throw invalid();
				} else {
					if (read(1) != 0) throw unsupported("PPMd");
					tables(read(1) != 0);
				}
				while (bit < stop) {
					int s = literal.symbol(this);
					if (s < 256) {
						if (written == out.length) throw invalid();
						out[written++] = (byte) s;
					} else if (!five && s == 256) {
						last = read(1) == 0;
						if (last) read(1);
						break;
					} else if (s == (five ? 256 : 257)) {
						throw unsupported("compression filter");
					} else {
						match(s);
					}
				}
				bit = (bit + 7) & ~7;
			}
			if (bit != end || written != out.length) throw invalid();
			return out;
		}

		private int length(int slot) throws IOException {
			if (slot < 8) return slot + 2;
			int bits = (slot >> 2) - 1;
			return 2 + ((4 + (slot & 3)) << bits) + read(bits);
		}

		private int offset() throws IOException {
			int slot = distance.symbol(this);
			if (slot < 4) return 1 + slot;
			int bits = (slot >> 1) - 1;
			if (bits > 24 && five) throw invalid();
			int start;
			if (!five && slot >= 34) {
				// Unpack 29 divides the upper 4 MiB window into two fixed-width ranges.
				bits = slot < 48 ? 16 : 18;
				start = (slot < 48 ? slot - 32 : slot - 44) << bits;
			} else {
				start = (2 + (slot & 1)) << bits;
			}
			if (bits < 4) return start + 1 + read(bits);
			start += read(bits - 4) << 4;
			if (lowRun != 0) {
				lowRun--;
			} else {
				int n = low.symbol(this);
				if (n == 16) lowRun = 15;
				else lowValue = n;
			}
			return start + 1 + lowValue;
		}

		private void match(int symbol) throws IOException {
			int useLast = five ? 257 : 258;
			if (symbol != useLast) {
				int d, index = 3;
				if (symbol <= useLast + 4) {
					index = symbol - useLast - 1;
					d = recent[index];
					lastLength = length(repeat.symbol(this));
				} else if (!five && symbol < 271) {
					int slot = symbol - 263;
					int bits = Math.max(2, Math.min(slot + 1, 6));
					int start = slot == 0 ? 0 : (slot >= 6 ? (slot - 4) * 64 : 1 << bits);
					d = 1 + start + read(bits);
					lastLength = 2;
				} else {
					lastLength = length(symbol - (five ? 262 : 271)) + (five ? 0 : 1);
					d = offset();
					if (five && d > 256) lastLength++;
					if (d >= (five ? 8193 : 8192)) lastLength++;
					if (d >= (five ? 262145 : 262144)) lastLength++;
				}
				for (int i = index; i > 0; i--) recent[i] = recent[i - 1];
				recent[0] = d;
			}
			int distance = recent[0];
			if (distance <= 0 || distance > written || lastLength > out.length - written) throw invalid();
			for (int i = 0; i < lastLength; i++) {
				out[written] = out[written - distance];
				written++;
			}
		}
	}
}
