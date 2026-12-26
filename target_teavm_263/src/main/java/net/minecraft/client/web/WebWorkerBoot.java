// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.nio.charset.StandardCharsets;

public final class WebWorkerBoot {
	public static final String CHANNEL = "BOOT";

	public static final int IGNORE = 0;
	public static final int ACCEPT_READY = 1;
	public static final int ACCEPT_FAILED = 2;

	private static final byte READY = 1;
	private static final byte FAILED = 2;
	private static final byte TIMEOUT = 3;
	private static final byte CLIENT_TITLE = 4;
	// Only the server-side mod loader sends these two ordered milestones.
	// A repeated message cannot extend the deadline.
	private static final byte MOD_PROGRESS = 5;
	private static final byte STAGE = 6;
	private static final int MOD_PHASES = 2;
	private static final int MAX_DETAIL_CHARS = 240;
	static final int TIMEOUT_MS = 180000;

	private boolean waiting;
	private int phase;
	private long lastProgress;
	private String lastStage = "";

	public void begin() {
		begin(System.nanoTime());
	}

	void begin(long nowNanos) {
		this.waiting = true;
		this.phase = 0;
		this.lastProgress = nowNanos;
		this.lastStage = "";
	}

	public void reset() {
		this.waiting = false;
		this.lastStage = "";
	}

	public boolean waiting() {
		return this.waiting;
	}

	public String lastStage() {
		return this.lastStage;
	}

	int remainingMillis(long nowNanos) {
		if (!this.waiting) return 0;
		long elapsed = Math.max(0L, nowNanos - this.lastProgress) / 1_000_000L;
		return elapsed >= TIMEOUT_MS ? 0 : TIMEOUT_MS - (int) elapsed;
	}

	public int receive(final byte[] message) {
		return receive(message, System.nanoTime(), System.currentTimeMillis());
	}

	int receive(final byte[] message, long nowNanos, long nowMillis) {
		if (!this.waiting || message == null || message.length < 1) {
			return IGNORE;
		}
		if (message[0] == STAGE) {
			if (message.length > 1) {
				String s = sanitizeDetail(new String(message, 1, message.length - 1, StandardCharsets.UTF_8));
				if (!s.isEmpty()) {
					this.lastStage = s;
				}
			}
			return IGNORE;
		}
		if (message[0] == MOD_PROGRESS) {
			if (message.length != 8 || this.phase >= MOD_PHASES || message[1] != this.phase + 1) return IGNORE;
			// The page may be blocked on client registration while the worker
			// loads. Charge delivery latency against the NEXT interval. Only
			// compare wall clocks to recover the age of a queued message.
			long sent = 0;
			for (int i = 7; i >= 2; --i) sent = (sent << 8) | (message[i] & 255);
			long age = nowMillis - sent;
			if (sent == 0 || age < 0 || age >= (MOD_PHASES + 1L) * TIMEOUT_MS) return IGNORE;
			long completed = nowNanos - age * 1_000_000L;
			if (completed - this.lastProgress < 0 || remainingMillis(completed) == 0) return IGNORE;
			++this.phase;
			this.lastProgress = completed;
			this.lastStage = this.phase == 1 ? "preparing server mods" : "loading server mods";
			return IGNORE;
		}
		if (message[0] == READY) {
			this.waiting = false;
			return ACCEPT_READY;
		}
		if (message[0] == FAILED || message[0] == TIMEOUT) {
			this.waiting = false;
			return ACCEPT_FAILED;
		}
		return IGNORE;
	}

	public static int opOf(final byte[] message) {
		return message != null && message.length >= 1 ? message[0] : -1;
	}

	public static byte[] ready() {
		return new byte[] { READY };
	}

	public static byte[] clientTitle() {
		return new byte[] { CLIENT_TITLE };
	}

	public static boolean isClientTitle(final byte[] message) {
		return opOf(message) == CLIENT_TITLE;
	}

	public static byte[] stage(final String label) {
		String clean = sanitizeDetail(label);
		if (clean.isEmpty()) {
			return new byte[] { STAGE };
		}
		byte[] text = clean.getBytes(StandardCharsets.UTF_8);
		int length = Math.min(text.length, 127);
		byte[] message = new byte[length + 1];
		message[0] = STAGE;
		System.arraycopy(text, 0, message, 1, length);
		return message;
	}

	public static byte[] failed() {
		return new byte[] { FAILED };
	}

	public static byte[] failed(final String detail) {
		if (detail == null || detail.isEmpty()) {
			return failed();
		}
		byte[] text = detail.getBytes(StandardCharsets.UTF_8);
		int length = Math.min(text.length, 511);
		byte[] message = new byte[length + 1];
		message[0] = FAILED;
		System.arraycopy(text, 0, message, 1, length);
		return message;
	}

	public static String failureDetail(final byte[] message) {
		if (isFailed(message) && message.length > 1) {
			return new String(message, 1, message.length - 1, StandardCharsets.UTF_8);
		}
		if (isTimeout(message)) {
			String stage = message.length > 1
				? new String(message, 1, message.length - 1, StandardCharsets.UTF_8)
				: "";
			return timeoutDetail(stage);
		}
		return "";
	}

	public static byte[] timeout() {
		return new byte[] { TIMEOUT };
	}

	public static byte[] timeout(final String lastStage) {
		String clean = sanitizeDetail(lastStage);
		if (clean.isEmpty()) {
			return timeout();
		}
		byte[] text = clean.getBytes(StandardCharsets.UTF_8);
		int length = Math.min(text.length, 127);
		byte[] message = new byte[length + 1];
		message[0] = TIMEOUT;
		System.arraycopy(text, 0, message, 1, length);
		return message;
	}

	public static String timeoutDetail(final String lastStage) {
		String clean = sanitizeDetail(lastStage);
		return clean.isEmpty()
			? "Worker READY timeout (no startup stage reported)."
			: "Worker READY timeout (last stage: " + clean + ").";
	}

	public static boolean isFailed(final byte[] message) {
		return opOf(message) == FAILED;
	}

	public static boolean isTimeout(final byte[] message) {
		return opOf(message) == TIMEOUT;
	}

	public static String sanitizeDetail(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		StringBuilder norm = new StringBuilder(Math.min(raw.length(), 320));
		boolean prevSpace = true;
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c < 0x20 || c == 0x7F || Character.isWhitespace(c)) {
				if (!prevSpace) {
					norm.append(' ');
					prevSpace = true;
				}
			} else {
				norm.append(c);
				prevSpace = false;
			}
		}
		int len = norm.length();
		while (len > 0 && norm.charAt(len - 1) == ' ') {
			len--;
		}
		if (len == 0) {
			return "";
		}
		String text = norm.substring(0, len);
		StringBuilder out = new StringBuilder(text.length());
		boolean redactNext = false;
		int pos = 0;
		while (pos < text.length()) {
			int end = text.indexOf(' ', pos);
			if (end < 0) {
				end = text.length();
			}
			String tok = text.substring(pos, end);
			if (out.length() > 0) {
				out.append(' ');
			}
			if (redactNext) {
				out.append(redactTokenValue(tok));
				redactNext = false;
			} else {
				String cleanTok = sanitizeToken(tok);
				out.append(cleanTok);
				String lower = stripEdgePunct(cleanTok).toLowerCase(java.util.Locale.ROOT);
				if ("bearer".equals(lower) || "basic".equals(lower)) {
					redactNext = true;
				}
			}
			pos = end + 1;
		}
		String result = out.toString().trim();
		if (result.length() > MAX_DETAIL_CHARS) {
			return result.substring(0, MAX_DETAIL_CHARS - 3).trim() + "...";
		}
		return result;
	}

	private static String redactTokenValue(final String tok) {
		int end = tok.length();
		while (end > 0 && isTrailingPunct(tok.charAt(end - 1))) {
			end--;
		}
		return "[redacted]" + tok.substring(end);
	}

	private static String sanitizeToken(final String tok) {
		int start = 0;
		int end = tok.length();
		while (start < end && isLeadingPunct(tok.charAt(start))) {
			start++;
		}
		while (end > start && isTrailingPunct(tok.charAt(end - 1))) {
			end--;
		}
		if (start >= end) {
			return tok;
		}
		String prefix = tok.substring(0, start);
		String core = tok.substring(start, end);
		String suffix = tok.substring(end);
		String lower = core.toLowerCase(java.util.Locale.ROOT);
		if (lower.startsWith("blob:")) {
			return prefix + "blob:worker" + suffix;
		}
		if (lower.startsWith("file://")) {
			String noQuery = stripQueryAndFragment(core);
			int slash = noQuery.lastIndexOf('/');
			String base = slash >= 0 && slash + 1 < noQuery.length() ? noQuery.substring(slash + 1) : "local-file";
			return prefix + base + suffix;
		}
		if (lower.startsWith("http://") || lower.startsWith("https://")
				|| lower.startsWith("ws://") || lower.startsWith("wss://")) {
			return prefix + stripQueryAndFragment(core) + suffix;
		}
		int sep = findSecretSeparator(core, lower);
		if (sep >= 0) {
			return prefix + core.substring(0, sep + 1) + "[redacted]" + suffix;
		}
		return tok;
	}

	private static String stripQueryAndFragment(final String url) {
		int q = url.indexOf('?');
		int h = url.indexOf('#');
		int cut = q < 0 ? h : (h < 0 ? q : Math.min(q, h));
		return cut >= 0 ? url.substring(0, cut) : url;
	}

	private static int findSecretSeparator(final String core, final String lower) {
		int eq = core.indexOf('=');
		int col = core.indexOf(':');
		int sep = eq < 0 ? col : (col < 0 ? eq : Math.min(eq, col));
		if (sep <= 0 || sep + 1 >= core.length()) {
			return -1;
		}
		String key = lower.substring(0, sep);
		if (key.equals("token") || key.equals("access_token") || key.equals("refresh_token")
				|| key.equals("id_token") || key.equals("auth_token") || key.equals("apikey")
				|| key.equals("api_key") || key.equals("secret") || key.equals("password")
				|| key.equals("passwd") || key.equals("authorization") || key.equals("cookie")
				|| key.equals("session") || key.equals("jwt")) {
			return sep;
		}
		return -1;
	}

	private static String stripEdgePunct(final String tok) {
		int start = 0;
		int end = tok.length();
		while (start < end && isLeadingPunct(tok.charAt(start))) {
			start++;
		}
		while (end > start && isTrailingPunct(tok.charAt(end - 1))) {
			end--;
		}
		return tok.substring(start, end);
	}

	private static boolean isLeadingPunct(final char c) {
		return c == '(' || c == '[' || c == '{' || c == '"' || c == '\'';
	}

	private static boolean isTrailingPunct(final char c) {
		return c == ')' || c == ']' || c == '}' || c == ',' || c == ';' || c == '.' || c == '"' || c == '\'';
	}
}
