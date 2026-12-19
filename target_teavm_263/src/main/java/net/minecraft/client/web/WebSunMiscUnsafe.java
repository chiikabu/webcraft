// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

public final class WebSunMiscUnsafe {
	private static final int ARRAY_BASE = 16;
	private static final WebSunMiscUnsafe theUnsafe = new WebSunMiscUnsafe();

	private WebSunMiscUnsafe() {
	}

	public static WebSunMiscUnsafe getUnsafe() {
		return theUnsafe;
	}

	public Object allocateInstance(final Class<?> type) throws InstantiationException {
		return org.teavm.classlib.impl.UnsafeSupport.allocateInstance(type);
	}

	public long objectFieldOffset(final java.lang.reflect.Field f) {
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public long staticFieldOffset(final java.lang.reflect.Field f) {
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public Object staticFieldBase(final java.lang.reflect.Field f) {
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public int arrayBaseOffset(final Class<?> arrayClass) {
		if (arrayClass == null) {
			throw new NullPointerException("arrayClass");
		}
		return ARRAY_BASE;
	}

	public int arrayIndexScale(final Class<?> arrayClass) {
		if (arrayClass == null) {
			throw new NullPointerException("arrayClass");
		}
		if (arrayClass == byte[].class || arrayClass == boolean[].class) {
			return 1;
		}
		if (arrayClass == short[].class || arrayClass == char[].class) {
			return 2;
		}
		if (arrayClass == int[].class || arrayClass == float[].class) {
			return 4;
		}
		if (arrayClass == long[].class || arrayClass == double[].class) {
			return 8;
		}
		if (arrayClass.isArray()) {
			return 4;
		}
		return 0;
	}

	private static int checkIndex(final long offset, final int shift, final int length) {
		final long rel = offset - ARRAY_BASE;
		if (rel < 0L || (rel & ((1L << shift) - 1L)) != 0L) {
			throw new ArrayIndexOutOfBoundsException("Invalid offset: " + offset);
		}
		final int idx = (int) (rel >>> shift);
		if (idx < 0 || idx >= length) {
			throw new ArrayIndexOutOfBoundsException(idx);
		}
		return idx;
	}

	private static int checkByteRange(final long offset, final int size, final int length) {
		final long rel = offset - ARRAY_BASE;
		if (rel < 0L || rel + size > length) {
			throw new ArrayIndexOutOfBoundsException("Invalid byte offset: " + offset);
		}
		return (int) rel;
	}

	public boolean getBoolean(final Object o, final long offset) {
		if (o instanceof boolean[]) {
			final boolean[] a = (boolean[]) o;
			return a[checkIndex(offset, 0, a.length)];
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			return a[checkByteRange(offset, 1, a.length)] != 0;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putBoolean(final Object o, final long offset, final boolean x) {
		if (o instanceof boolean[]) {
			final boolean[] a = (boolean[]) o;
			a[checkIndex(offset, 0, a.length)] = x;
			return;
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			a[checkByteRange(offset, 1, a.length)] = (byte) (x ? 1 : 0);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public byte getByte(final Object o, final long offset) {
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			return a[checkByteRange(offset, 1, a.length)];
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putByte(final Object o, final long offset, final byte x) {
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			a[checkByteRange(offset, 1, a.length)] = x;
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public short getShort(final Object o, final long offset) {
		if (o instanceof short[]) {
			final short[] a = (short[]) o;
			return a[checkIndex(offset, 1, a.length)];
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 2, a.length);
			return (short) ((a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putShort(final Object o, final long offset, final short x) {
		if (o instanceof short[]) {
			final short[] a = (short[]) o;
			a[checkIndex(offset, 1, a.length)] = x;
			return;
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 2, a.length);
			a[i] = (byte) x;
			a[i + 1] = (byte) (x >>> 8);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public char getChar(final Object o, final long offset) {
		if (o instanceof char[]) {
			final char[] a = (char[]) o;
			return a[checkIndex(offset, 1, a.length)];
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 2, a.length);
			return (char) ((a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putChar(final Object o, final long offset, final char x) {
		if (o instanceof char[]) {
			final char[] a = (char[]) o;
			a[checkIndex(offset, 1, a.length)] = x;
			return;
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 2, a.length);
			a[i] = (byte) x;
			a[i + 1] = (byte) (x >>> 8);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public int getInt(final Object o, final long offset) {
		if (o instanceof int[]) {
			final int[] a = (int[]) o;
			return a[checkIndex(offset, 2, a.length)];
		}
		if (o instanceof float[]) {
			final float[] a = (float[]) o;
			return Float.floatToRawIntBits(a[checkIndex(offset, 2, a.length)]);
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 4, a.length);
			return (a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8) | ((a[i + 2] & 0xFF) << 16) | ((a[i + 3] & 0xFF) << 24);
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putInt(final Object o, final long offset, final int x) {
		if (o instanceof int[]) {
			final int[] a = (int[]) o;
			a[checkIndex(offset, 2, a.length)] = x;
			return;
		}
		if (o instanceof float[]) {
			final float[] a = (float[]) o;
			a[checkIndex(offset, 2, a.length)] = Float.intBitsToFloat(x);
			return;
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 4, a.length);
			a[i] = (byte) x;
			a[i + 1] = (byte) (x >>> 8);
			a[i + 2] = (byte) (x >>> 16);
			a[i + 3] = (byte) (x >>> 24);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public long getLong(final Object o, final long offset) {
		if (o instanceof long[]) {
			final long[] a = (long[]) o;
			return a[checkIndex(offset, 3, a.length)];
		}
		if (o instanceof double[]) {
			final double[] a = (double[]) o;
			return Double.doubleToRawLongBits(a[checkIndex(offset, 3, a.length)]);
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 8, a.length);
			final long lo = (a[i] & 0xFFL) | ((a[i + 1] & 0xFFL) << 8) | ((a[i + 2] & 0xFFL) << 16) | ((a[i + 3] & 0xFFL) << 24);
			final long hi = (a[i + 4] & 0xFFL) | ((a[i + 5] & 0xFFL) << 8) | ((a[i + 6] & 0xFFL) << 16) | ((a[i + 7] & 0xFFL) << 24);
			return lo | (hi << 32);
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putLong(final Object o, final long offset, final long x) {
		if (o instanceof long[]) {
			final long[] a = (long[]) o;
			a[checkIndex(offset, 3, a.length)] = x;
			return;
		}
		if (o instanceof double[]) {
			final double[] a = (double[]) o;
			a[checkIndex(offset, 3, a.length)] = Double.longBitsToDouble(x);
			return;
		}
		if (o instanceof byte[]) {
			final byte[] a = (byte[]) o;
			final int i = checkByteRange(offset, 8, a.length);
			for (int k = 0; k < 8; k++) {
				a[i + k] = (byte) (x >>> (k * 8));
			}
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public float getFloat(final Object o, final long offset) {
		if (o instanceof float[]) {
			final float[] a = (float[]) o;
			return a[checkIndex(offset, 2, a.length)];
		}
		if (o instanceof int[]) {
			final int[] a = (int[]) o;
			return Float.intBitsToFloat(a[checkIndex(offset, 2, a.length)]);
		}
		if (o instanceof byte[]) {
			return Float.intBitsToFloat(getInt(o, offset));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putFloat(final Object o, final long offset, final float x) {
		if (o instanceof float[]) {
			final float[] a = (float[]) o;
			a[checkIndex(offset, 2, a.length)] = x;
			return;
		}
		if (o instanceof int[]) {
			final int[] a = (int[]) o;
			a[checkIndex(offset, 2, a.length)] = Float.floatToRawIntBits(x);
			return;
		}
		if (o instanceof byte[]) {
			putInt(o, offset, Float.floatToRawIntBits(x));
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public double getDouble(final Object o, final long offset) {
		if (o instanceof double[]) {
			final double[] a = (double[]) o;
			return a[checkIndex(offset, 3, a.length)];
		}
		if (o instanceof long[]) {
			final long[] a = (long[]) o;
			return Double.longBitsToDouble(a[checkIndex(offset, 3, a.length)]);
		}
		if (o instanceof byte[]) {
			return Double.longBitsToDouble(getLong(o, offset));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putDouble(final Object o, final long offset, final double x) {
		if (o instanceof double[]) {
			final double[] a = (double[]) o;
			a[checkIndex(offset, 3, a.length)] = x;
			return;
		}
		if (o instanceof long[]) {
			final long[] a = (long[]) o;
			a[checkIndex(offset, 3, a.length)] = Double.doubleToRawLongBits(x);
			return;
		}
		if (o instanceof byte[]) {
			putLong(o, offset, Double.doubleToRawLongBits(x));
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public Object getObject(final Object o, final long offset) {
		if (o instanceof Object[]) {
			final Object[] a = (Object[]) o;
			return a[checkIndex(offset, 2, a.length)];
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putObject(final Object o, final long offset, final Object x) {
		if (o instanceof Object[]) {
			final Object[] a = (Object[]) o;
			a[checkIndex(offset, 2, a.length)] = x;
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public boolean getBooleanVolatile(final Object o, final long offset) { return getBoolean(o, offset); }
	public void putBooleanVolatile(final Object o, final long offset, final boolean x) { putBoolean(o, offset, x); }
	public byte getByteVolatile(final Object o, final long offset) { return getByte(o, offset); }
	public void putByteVolatile(final Object o, final long offset, final byte x) { putByte(o, offset, x); }
	public short getShortVolatile(final Object o, final long offset) { return getShort(o, offset); }
	public void putShortVolatile(final Object o, final long offset, final short x) { putShort(o, offset, x); }
	public char getCharVolatile(final Object o, final long offset) { return getChar(o, offset); }
	public void putCharVolatile(final Object o, final long offset, final char x) { putChar(o, offset, x); }
	public int getIntVolatile(final Object o, final long offset) { return getInt(o, offset); }
	public void putIntVolatile(final Object o, final long offset, final int x) { putInt(o, offset, x); }
	public void putOrderedInt(final Object o, final long offset, final int x) { putInt(o, offset, x); }
	public long getLongVolatile(final Object o, final long offset) { return getLong(o, offset); }
	public void putLongVolatile(final Object o, final long offset, final long x) { putLong(o, offset, x); }
	public void putOrderedLong(final Object o, final long offset, final long x) { putLong(o, offset, x); }
	public float getFloatVolatile(final Object o, final long offset) { return getFloat(o, offset); }
	public void putFloatVolatile(final Object o, final long offset, final float x) { putFloat(o, offset, x); }
	public double getDoubleVolatile(final Object o, final long offset) { return getDouble(o, offset); }
	public void putDoubleVolatile(final Object o, final long offset, final double x) { putDouble(o, offset, x); }
	public Object getObjectVolatile(final Object o, final long offset) { return getObject(o, offset); }
	public void putObjectVolatile(final Object o, final long offset, final Object x) { putObject(o, offset, x); }
	public void putOrderedObject(final Object o, final long offset, final Object x) { putObject(o, offset, x); }

	public boolean compareAndSwapInt(final Object o, final long offset, final int expected, final int x) {
		if (getInt(o, offset) != expected) {
			return false;
		}
		putInt(o, offset, x);
		return true;
	}

	public boolean compareAndSwapLong(final Object o, final long offset, final long expected, final long x) {
		if (getLong(o, offset) != expected) {
			return false;
		}
		putLong(o, offset, x);
		return true;
	}

	public boolean compareAndSwapObject(final Object o, final long offset, final Object expected, final Object x) {
		if (getObject(o, offset) != expected) {
			return false;
		}
		putObject(o, offset, x);
		return true;
	}

	public void invokeCleaner(final java.nio.ByteBuffer directBuffer) {
	}

	public void ensureClassInitialized(final Class<?> c) {
	}

	public int addressSize() {
		return 4;
	}

	public int pageSize() {
		return 4096;
	}

	public void loadFence() {
	}

	public void storeFence() {
	}

	public void fullFence() {
	}
}
