// minecraft-web by chiikabu (https://github.com/chiikabu)

package sun.misc;

public final class Unsafe {
	private static final int ARRAY_BASE = 16;
	private static final Unsafe theUnsafe = new Unsafe();

	public static Unsafe getUnsafe() { return theUnsafe; }

	public Object allocateInstance(Class<?> type) throws InstantiationException {
		return org.teavm.classlib.impl.UnsafeSupport.allocateInstance(type);
	}

	public long objectFieldOffset(java.lang.reflect.Field f) {
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public long staticFieldOffset(java.lang.reflect.Field f) {
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public Object staticFieldBase(java.lang.reflect.Field f) {
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public int arrayBaseOffset(Class<?> arrayClass) {
		if (arrayClass == null) {
			throw new NullPointerException("arrayClass");
		}
		return ARRAY_BASE;
	}

	public int arrayIndexScale(Class<?> arrayClass) {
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

	public int addressSize() { return 4; }

	public int pageSize() { return 4096; }

	private static int checkIndex(long offset, int shift, int length) {
		long rel = offset - ARRAY_BASE;
		if (rel < 0L || (rel & ((1L << shift) - 1L)) != 0L) {
			throw new ArrayIndexOutOfBoundsException("Invalid offset: " + offset);
		}
		int idx = (int) (rel >>> shift);
		if (idx < 0 || idx >= length) {
			throw new ArrayIndexOutOfBoundsException(idx);
		}
		return idx;
	}

	private static int checkByteRange(long offset, int size, int length) {
		long rel = offset - ARRAY_BASE;
		if (rel < 0L || rel + size > length) {
			throw new ArrayIndexOutOfBoundsException("Invalid byte offset: " + offset);
		}
		return (int) rel;
	}

	public boolean getBoolean(Object o, long offset) {
		if (o instanceof boolean[]) {
			boolean[] a = (boolean[]) o;
			return a[checkIndex(offset, 0, a.length)];
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			return a[checkByteRange(offset, 1, a.length)] != 0;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putBoolean(Object o, long offset, boolean x) {
		if (o instanceof boolean[]) {
			boolean[] a = (boolean[]) o;
			a[checkIndex(offset, 0, a.length)] = x;
			return;
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			a[checkByteRange(offset, 1, a.length)] = (byte) (x ? 1 : 0);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public byte getByte(Object o, long offset) {
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			return a[checkByteRange(offset, 1, a.length)];
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putByte(Object o, long offset, byte x) {
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			a[checkByteRange(offset, 1, a.length)] = x;
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public short getShort(Object o, long offset) {
		if (o instanceof short[]) {
			short[] a = (short[]) o;
			return a[checkIndex(offset, 1, a.length)];
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 2, a.length);
			return (short) ((a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putShort(Object o, long offset, short x) {
		if (o instanceof short[]) {
			short[] a = (short[]) o;
			a[checkIndex(offset, 1, a.length)] = x;
			return;
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 2, a.length);
			a[i] = (byte) x;
			a[i + 1] = (byte) (x >>> 8);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public char getChar(Object o, long offset) {
		if (o instanceof char[]) {
			char[] a = (char[]) o;
			return a[checkIndex(offset, 1, a.length)];
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 2, a.length);
			return (char) ((a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putChar(Object o, long offset, char x) {
		if (o instanceof char[]) {
			char[] a = (char[]) o;
			a[checkIndex(offset, 1, a.length)] = x;
			return;
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 2, a.length);
			a[i] = (byte) x;
			a[i + 1] = (byte) (x >>> 8);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public int getInt(Object o, long offset) {
		if (o instanceof int[]) {
			int[] a = (int[]) o;
			return a[checkIndex(offset, 2, a.length)];
		}
		if (o instanceof float[]) {
			float[] a = (float[]) o;
			return Float.floatToRawIntBits(a[checkIndex(offset, 2, a.length)]);
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 4, a.length);
			return (a[i] & 0xFF) | ((a[i + 1] & 0xFF) << 8) | ((a[i + 2] & 0xFF) << 16) | ((a[i + 3] & 0xFF) << 24);
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putInt(Object o, long offset, int x) {
		if (o instanceof int[]) {
			int[] a = (int[]) o;
			a[checkIndex(offset, 2, a.length)] = x;
			return;
		}
		if (o instanceof float[]) {
			float[] a = (float[]) o;
			a[checkIndex(offset, 2, a.length)] = Float.intBitsToFloat(x);
			return;
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 4, a.length);
			a[i] = (byte) x;
			a[i + 1] = (byte) (x >>> 8);
			a[i + 2] = (byte) (x >>> 16);
			a[i + 3] = (byte) (x >>> 24);
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public long getLong(Object o, long offset) {
		if (o instanceof long[]) {
			long[] a = (long[]) o;
			return a[checkIndex(offset, 3, a.length)];
		}
		if (o instanceof double[]) {
			double[] a = (double[]) o;
			return Double.doubleToRawLongBits(a[checkIndex(offset, 3, a.length)]);
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 8, a.length);
			long lo = (a[i] & 0xFFL) | ((a[i + 1] & 0xFFL) << 8) | ((a[i + 2] & 0xFFL) << 16) | ((a[i + 3] & 0xFFL) << 24);
			long hi = (a[i + 4] & 0xFFL) | ((a[i + 5] & 0xFFL) << 8) | ((a[i + 6] & 0xFFL) << 16) | ((a[i + 7] & 0xFFL) << 24);
			return lo | (hi << 32);
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putLong(Object o, long offset, long x) {
		if (o instanceof long[]) {
			long[] a = (long[]) o;
			a[checkIndex(offset, 3, a.length)] = x;
			return;
		}
		if (o instanceof double[]) {
			double[] a = (double[]) o;
			a[checkIndex(offset, 3, a.length)] = Double.longBitsToDouble(x);
			return;
		}
		if (o instanceof byte[]) {
			byte[] a = (byte[]) o;
			int i = checkByteRange(offset, 8, a.length);
			for (int k = 0; k < 8; k++) {
				a[i + k] = (byte) (x >>> (k * 8));
			}
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public float getFloat(Object o, long offset) {
		if (o instanceof float[]) {
			float[] a = (float[]) o;
			return a[checkIndex(offset, 2, a.length)];
		}
		if (o instanceof int[]) {
			int[] a = (int[]) o;
			return Float.intBitsToFloat(a[checkIndex(offset, 2, a.length)]);
		}
		if (o instanceof byte[]) {
			return Float.intBitsToFloat(getInt(o, offset));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putFloat(Object o, long offset, float x) {
		if (o instanceof float[]) {
			float[] a = (float[]) o;
			a[checkIndex(offset, 2, a.length)] = x;
			return;
		}
		if (o instanceof int[]) {
			int[] a = (int[]) o;
			a[checkIndex(offset, 2, a.length)] = Float.floatToRawIntBits(x);
			return;
		}
		if (o instanceof byte[]) {
			putInt(o, offset, Float.floatToRawIntBits(x));
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public double getDouble(Object o, long offset) {
		if (o instanceof double[]) {
			double[] a = (double[]) o;
			return a[checkIndex(offset, 3, a.length)];
		}
		if (o instanceof long[]) {
			long[] a = (long[]) o;
			return Double.longBitsToDouble(a[checkIndex(offset, 3, a.length)]);
		}
		if (o instanceof byte[]) {
			return Double.longBitsToDouble(getLong(o, offset));
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putDouble(Object o, long offset, double x) {
		if (o instanceof double[]) {
			double[] a = (double[]) o;
			a[checkIndex(offset, 3, a.length)] = x;
			return;
		}
		if (o instanceof long[]) {
			long[] a = (long[]) o;
			a[checkIndex(offset, 3, a.length)] = Double.doubleToRawLongBits(x);
			return;
		}
		if (o instanceof byte[]) {
			putLong(o, offset, Double.doubleToRawLongBits(x));
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public Object getObject(Object o, long offset) {
		if (o instanceof Object[]) {
			Object[] a = (Object[]) o;
			return a[checkIndex(offset, 2, a.length)];
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public void putObject(Object o, long offset, Object x) {
		if (o instanceof Object[]) {
			Object[] a = (Object[]) o;
			a[checkIndex(offset, 2, a.length)] = x;
			return;
		}
		throw new UnsupportedOperationException("Unsafe unavailable in browser");
	}

	public boolean getBooleanVolatile(Object o, long offset) { return getBoolean(o, offset); }
	public void putBooleanVolatile(Object o, long offset, boolean x) { putBoolean(o, offset, x); }
	public byte getByteVolatile(Object o, long offset) { return getByte(o, offset); }
	public void putByteVolatile(Object o, long offset, byte x) { putByte(o, offset, x); }
	public short getShortVolatile(Object o, long offset) { return getShort(o, offset); }
	public void putShortVolatile(Object o, long offset, short x) { putShort(o, offset, x); }
	public char getCharVolatile(Object o, long offset) { return getChar(o, offset); }
	public void putCharVolatile(Object o, long offset, char x) { putChar(o, offset, x); }
	public int getIntVolatile(Object o, long offset) { return getInt(o, offset); }
	public void putIntVolatile(Object o, long offset, int x) { putInt(o, offset, x); }
	public void putOrderedInt(Object o, long offset, int x) { putInt(o, offset, x); }
	public long getLongVolatile(Object o, long offset) { return getLong(o, offset); }
	public void putLongVolatile(Object o, long offset, long x) { putLong(o, offset, x); }
	public void putOrderedLong(Object o, long offset, long x) { putLong(o, offset, x); }
	public float getFloatVolatile(Object o, long offset) { return getFloat(o, offset); }
	public void putFloatVolatile(Object o, long offset, float x) { putFloat(o, offset, x); }
	public double getDoubleVolatile(Object o, long offset) { return getDouble(o, offset); }
	public void putDoubleVolatile(Object o, long offset, double x) { putDouble(o, offset, x); }
	public Object getObjectVolatile(Object o, long offset) { return getObject(o, offset); }
	public void putObjectVolatile(Object o, long offset, Object x) { putObject(o, offset, x); }
	public void putOrderedObject(Object o, long offset, Object x) { putObject(o, offset, x); }

	public boolean compareAndSwapInt(Object o, long offset, int expected, int x) {
		if (getInt(o, offset) != expected) {
			return false;
		}
		putInt(o, offset, x);
		return true;
	}

	public boolean compareAndSwapLong(Object o, long offset, long expected, long x) {
		if (getLong(o, offset) != expected) {
			return false;
		}
		putLong(o, offset, x);
		return true;
	}

	public boolean compareAndSwapObject(Object o, long offset, Object expected, Object x) {
		if (getObject(o, offset) != expected) {
			return false;
		}
		putObject(o, offset, x);
		return true;
	}

	public void invokeCleaner(java.nio.ByteBuffer directBuffer) {
	}

	public void ensureClassInitialized(Class<?> c) {
	}

	public void loadFence() {
	}

	public void storeFence() {
	}

	public void fullFence() {
	}
}
