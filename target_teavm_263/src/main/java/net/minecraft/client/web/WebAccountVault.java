// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.authlib.exceptions.AuthenticationException;
import com.mojang.authlib.exceptions.AuthenticationUnavailableException;
import com.mojang.authlib.exceptions.InvalidCredentialsException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

/**
 * Capability-scoped Java bridge to the sealed JS Microsoft Account / Session ID Protection Vault
 * ({@code minecraft-web-auth-vault.js}).
 *
 * <p>Real Microsoft OAuth, Xbox Live, XSTS, Minecraft bearer JWT, and Vex Relay account blobs
 * NEVER enter Java memory, {@code User.accessToken}, or browser {@code localStorage}. They remain
 * strictly inside the sealed JS closure and (in secure contexts) encrypted at rest with a
 * non-extractable WebCrypto AES-GCM-256 key in an isolated IndexedDB store.
 */
public final class WebAccountVault {
	public static final String SENTINEL_PREFIX = "webcraft-protected-session";

	public static final int DIRECT_IDLE = 0;
	public static final int DIRECT_PENDING = 1;
	public static final int DIRECT_LINKED = 2;

	private static final Pattern SERVER_ID_PATTERN = Pattern.compile("^-?[0-9a-fA-F]{1,40}$");
	private static final Pattern JWT_PATTERN = Pattern.compile(
		"eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"
	);
	private static final Pattern BEARER_PATTERN = Pattern.compile(
		"(?i)\\b(Bearer\\s+)[A-Za-z0-9._~+/=-]{12,}"
	);
	private static final Pattern XBL_PATTERN = Pattern.compile(
		"(?i)\\bXBL3\\.0\\s+x=[^\\s\"'`<>]{6,}"
	);
	private static final Pattern PEM_KEY_PATTERN = Pattern.compile(
		"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"
	);
	private static final Pattern MS_TOKEN_PATTERN = Pattern.compile(
		"\\b(?:M\\.R\\d_[A-Za-z0-9._-]{16,}|M\\.C\\d_[A-Za-z0-9._-]{16,}|Ew[A-Za-z0-9+/=_-]{36,})\\b"
	);
	private static final Pattern MC_SESSION_PATTERN = Pattern.compile(
		"\\btoken:([^:\\s\"'`]{8,}):([0-9a-fA-F-]{32,36})\\b"
	);

	// Private sealed JS capability handle claimed ONCE during early boot before any mod loads.
	// Never exposed by any getter or public field.
	@Nullable
	private static JSObject internalHandle;
	private static boolean initialized;
	private static long localAuthEpoch = 1L;
	@Nullable
	private static Runnable uiListener;
	private static final List<Runnable> signOutListeners = new ArrayList<>();

	private WebAccountVault() {
	}

	/**
	 * Claims the one-time internal vault capability handle during early client startup
	 * (called from {@link WebProfile#load()} before any mod loads).
	 */
	public static void init() {
		if (initialized) {
			return;
		}
		initialized = true;
		internalHandle = claimInternalJs();
		installStateListenerJs(() -> {
			localAuthEpoch++;
			if (hasSession()) {
				WebProfile.syncActiveSession();
			}
			Runnable l = uiListener;
			if (l != null) {
				l.run();
			}
		});
	}

	public static boolean isProtected() {
		init();
		return isProtectedJs();
	}

	public static boolean isReady() {
		init();
		return isReadyJs();
	}

	public static boolean hasSession() {
		init();
		return hasSessionJs();
	}

	public static boolean hasDirectSession() {
		init();
		return internalHandle != null && hasDirectSessionJs(internalHandle);
	}

	public static boolean hasRelayAccount() {
		init();
		return internalHandle != null && hasRelayAccountJs(internalHandle);
	}

	public static boolean isDirectSocketsAvailable() {
		init();
		return isDirectSocketsAvailableJs();
	}

	public static boolean isPersistedEncrypted() {
		init();
		return isPersistedJs();
	}

	public static boolean isRuntimeIdbSealed() {
		init();
		return isRuntimeIdbSealedJs();
	}

	public static boolean isCrossRealmGuardActive() {
		init();
		return isCrossRealmGuardActiveJs();
	}

	public static String authMode() {
		init();
		String m = authModeJs();
		return m == null ? "none" : m;
	}

	public static String linkedName() {
		init();
		String name = linkedNameJs();
		return name == null ? "" : name;
	}

	@Nullable
	public static UUID linkedUuid() {
		init();
		String raw = linkedUuidJs();
		if (raw == null || raw.isEmpty()) {
			return null;
		}
		try {
			return UUID.fromString(raw);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	public static String linkedSkinUrl() {
		init();
		String u = linkedSkinUrlJs();
		return u == null ? "" : u;
	}

	public static boolean linkedSkinSlim() {
		init();
		return "slim".equals(linkedSkinModelJs());
	}

	/**
	 * Returns an opaque non-bearer sentinel token ({@code "webcraft-protected-session:<nonce>"})
	 * when signed in, or {@code ""} when unlinked. Never returns a real Mojang/Microsoft token.
	 */
	public static String sessionSentinel() {
		init();
		String s = sessionSentinelJs();
		return s == null ? "" : s;
	}

	public static long authEpoch() {
		init();
		long jsEpoch = internalHandle != null ? (long) getAuthEpochJs(internalHandle) : 0L;
		return localAuthEpoch + jsEpoch;
	}

	public static String protectionSummary() {
		if (!isProtected()) {
			return "Session Vault Initializing";
		}
		String mode = authMode();
		String transport = "direct-iwa".equals(mode) ? "Direct IWA"
			: ("direct".equals(mode) ? "Direct" : ("relay".equals(mode) ? "Relay" : "Active"));
		String store = isRuntimeIdbSealed() ? "Sealed Vault"
			: (isPersistedEncrypted() ? "Encrypted Vault" : "Memory Vault");
		return "Session Protected (" + transport + " / " + store + ")";
	}

	public static void setListener(@Nullable final Runnable onChange) {
		uiListener = onChange;
	}

	public static void addSignOutListener(final Runnable listener) {
		if (listener != null && !signOutListeners.contains(listener)) {
			signOutListeners.add(listener);
		}
	}

	/**
	 * Waits for encrypted vault hydration from IndexedDB (sync-safe: invokes {@code onReady}
	 * immediately if already hydrated).
	 */
	public static void restore(@Nullable final Runnable onReady) {
		init();
		if (isReadyJs()) {
			if (onReady != null) {
				onReady.run();
			}
			return;
		}
		whenReadyJs(() -> {
			if (onReady != null) {
				onReady.run();
			}
		});
	}

	public static void prepareForReload(final Runnable done) {
		init();
		prepareForReloadJs(internalHandle, done::run);
	}

	public static void signOut() {
		init();
		localAuthEpoch++;
		for (int i = 0; i < signOutListeners.size(); i++) {
			try {
				signOutListeners.get(i).run();
			} catch (Throwable ignored) {
			}
		}
		signOutJs();
		Runnable l = uiListener;
		if (l != null) {
			l.run();
		}
	}

	// =========================================================================
	// Direct Relayless Microsoft Auth (Device Code -> XBL -> XSTS -> MC)
	// =========================================================================

	public static int directLinkState() {
		init();
		String st = directStateJs();
		if ("pending".equals(st)) {
			return DIRECT_PENDING;
		}
		if ("linked".equals(st) && hasDirectSession()) {
			return DIRECT_LINKED;
		}
		return DIRECT_IDLE;
	}

	public static String directUserCode() {
		init();
		String s = directFieldJs("userCode");
		return s == null ? "" : s;
	}

	public static String directVerificationUri() {
		init();
		String s = directFieldJs("verificationUri");
		return s == null ? "" : s;
	}

	public static String directVerificationUriComplete() {
		init();
		String s = directFieldJs("verificationUriComplete");
		return s == null ? "" : s;
	}

	public static String directError() {
		init();
		String s = directFieldJs("error");
		return s == null ? "" : scrub(s);
	}

	public static String directCorsStep() {
		init();
		String s = directFieldJs("step");
		return s == null ? "" : s;
	}

	public static boolean directWasCorsBlocked() {
		init();
		return directCorsBlockedJs();
	}

	/**
	 * Starts a direct relayless Microsoft device-code login inside the sealed vault.
	 * If browser CORS blocks the request AND {@code onCorsFallback} is non-null (i.e. a Relay is
	 * configured), invokes {@code onCorsFallback} seamlessly.
	 */
	public static void startDirectLink(@Nullable final Runnable onCorsFallback) {
		init();
		if (internalHandle == null) {
			if (onCorsFallback != null) {
				onCorsFallback.run();
			}
			return;
		}
		startDirectLinkJs(internalHandle, (ok, corsBlocked, error) -> {
			if (!ok && corsBlocked && onCorsFallback != null) {
				onCorsFallback.run();
				return;
			}
			Runnable l = uiListener;
			if (l != null) {
				l.run();
			}
		});
	}

	public static void tickDirectLink() {
		if (!initialized || internalHandle == null) {
			return;
		}
		if (directLinkState() != DIRECT_PENDING) {
			return;
		}
		pollDirectLinkJs(internalHandle, (ok, corsBlocked, error) -> {
			if (ok && WebProfile.microsoftMode()) {
				String name = linkedName();
				if (!name.isEmpty()) {
					WebProfile.applySession(name);
				}
			}
			Runnable l = uiListener;
			if (l != null) {
				l.run();
			}
		});
	}

	public static void cancelDirectLink() {
		if (!initialized || internalHandle == null) {
			return;
		}
		cancelDirectLinkJs(internalHandle);
		Runnable l = uiListener;
		if (l != null) {
			l.run();
		}
	}

	// =========================================================================
	// Capability-Scoped Mojang Session Server Join
	// =========================================================================

	@FunctionalInterface
	public interface JoinCallback {
		void done(boolean ok, int status, boolean corsBlocked, String error);
	}

	public static boolean isValidServerId(@Nullable final String serverId) {
		return serverId != null && SERVER_ID_PATTERN.matcher(serverId.trim()).matches();
	}

	public static boolean isAllowedSessionEndpoint(@Nullable final String url) {
		return "https://sessionserver.mojang.com/session/minecraft/join".equals(url);
	}

	public static void joinServer(final UUID profileId, final String serverId, @Nullable final JoinCallback callback) {
		init();
		if (profileId == null || !isValidServerId(serverId)) {
			if (callback != null) {
				callback.done(false, 400, false, "Invalid profileId or serverId");
			}
			return;
		}
		joinServerJs(internalHandle, serverId.trim(), profileId.toString(), (ok, status, corsBlocked, error) -> {
			if (callback != null) {
				callback.done(ok, status, corsBlocked, scrub(error));
			}
		});
	}

	/**
	 * Synchronous guard/dispatch entry point for {@link com.mojang.authlib.minecraft.SessionService#joinServer}.
	 * Validates serverId/profileId and triggers vault-protected Mojang join without ever exposing a bearer token.
	 */
	public static void joinServerSyncOrThrow(final UUID profileId, final String serverId) throws AuthenticationException {
		init();
		if (!isProtected()) {
			throw new AuthenticationUnavailableException("Account protection vault is not active");
		}
		if (profileId == null || !isValidServerId(serverId)) {
			throw new InvalidCredentialsException("Invalid session join parameters");
		}
		if (!hasSession()) {
			throw new InvalidCredentialsException("Not signed in with a Microsoft account");
		}
		UUID active = linkedUuid();
		if (active != null && !active.equals(profileId)) {
			throw new InvalidCredentialsException("Profile UUID does not match vaulted account");
		}
		if (hasDirectSession()) {
			joinServer(profileId, serverId, null);
		}
	}

	// =========================================================================
	// Sealed Relay Auth RPC (for WebRelayAuth.java)
	// =========================================================================

	/**
	 * Executes an allowlisted relay auth RPC ({@code /auth/device/start}, {@code /auth/device/poll},
	 * {@code /auth/join}, {@code /auth/certificates}, {@code /auth/skin}) strictly inside the
	 * sealed JS vault closure over snapshotted network transport. Injects and rotates the secret
	 * relay {@code account} blob inside JS and strips all credentials before invoking {@code handler}.
	 */
	public static void relayPost(
		final String relaySocketUrl,
		final String path,
		final String publicBodyJson,
		final WebRelayRpc.ResponseHandler handler
	) {
		init();
		if (internalHandle == null) {
			handler.response(0, "{\"message\":\"Auth vault internal handle unavailable\"}");
			return;
		}
		relayAuthRpcJs(internalHandle, relaySocketUrl, path, publicBodyJson == null ? "{}" : publicBodyJson, handler::response);
	}

	// =========================================================================
	// Secret Scrubbing (Java + JS Defense-in-Depth)
	// =========================================================================

	public static String scrub(@Nullable final String input) {
		if (input == null || input.isEmpty()) {
			return "";
		}
		String s = scrubJs(input);
		if (s == null) {
			s = input;
		}
		s = PEM_KEY_PATTERN.matcher(s).replaceAll("[REDACTED-PRIVATE-KEY]");
		s = JWT_PATTERN.matcher(s).replaceAll("[REDACTED-JWT]");
		s = BEARER_PATTERN.matcher(s).replaceAll("$1[REDACTED]");
		s = XBL_PATTERN.matcher(s).replaceAll("XBL3.0 [REDACTED]");
		s = MS_TOKEN_PATTERN.matcher(s).replaceAll("[REDACTED-MS-TOKEN]");
		if (s.contains("token:") && !s.contains("token:" + SENTINEL_PREFIX)) {
			s = MC_SESSION_PATTERN.matcher(s).replaceAll("token:[REDACTED-SESSION]:$2");
		}
		return s;
	}

	// =========================================================================
	// Strict ES5 @JSBody Bridges (var / function only!)
	// =========================================================================

	@JSFunctor
	private interface VoidCallback extends JSObject {
		void run();
	}

	@JSFunctor
	private interface DirectResultCallback extends JSObject {
		void done(boolean ok, boolean corsBlocked, String error);
	}

	@JSFunctor
	private interface JoinJsCallback extends JSObject {
		void done(boolean ok, int status, boolean corsBlocked, String error);
	}

	@JSFunctor
	private interface RelayRpcJsCallback extends JSObject {
		void done(int status, String bodyJson);
	}

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.claimInternal !== 'function') { return null; }"
		+ "return v.claimInternal();")
	private static native JSObject claimInternalJs();

	@JSBody(params = { "h", "cb" }, script = ""
		+ "if (!h || typeof h.prepareForReload !== 'function') { cb(); return; }"
		+ "var finish = function() { cb(); };"
		+ "try { h.thenSafe(h.prepareForReload(), finish, finish); } catch (e) { finish(); }")
	private static native void prepareForReloadJs(JSObject h, VoidCallback cb);

	@JSBody(params = { "cb" }, script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (v && typeof v.onStateChange === 'function') { v.onStateChange(function() { cb(); }); }")
	private static native void installStateListenerJs(VoidCallback cb);

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault, g = globalThis.__webcraftAuthGuard;"
		+ "return !!(v && g && typeof v.isProtected === 'function' && v.isProtected() && typeof g.isSessionProtected === 'function' && g.isSessionProtected());")
	private static native boolean isProtectedJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "return !!(v && typeof v.isReady === 'function' && v.isReady());")
	private static native boolean isReadyJs();

	@JSBody(params = { "cb" }, script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.whenReady !== 'function') { cb(); return; }"
		+ "v.whenReady(function() { cb(); });")
	private static native void whenReadyJs(VoidCallback cb);

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "return !!(v && typeof v.hasSession === 'function' && v.hasSession());")
	private static native boolean hasSessionJs();

	@JSBody(params = { "h" }, script = "return !!(h && typeof h.hasDirectSession === 'function' && h.hasDirectSession());")
	private static native boolean hasDirectSessionJs(JSObject h);

	@JSBody(params = { "h" }, script = "return !!(h && typeof h.hasRelayAccount === 'function' && h.hasRelayAccount());")
	private static native boolean hasRelayAccountJs(JSObject h);

	@JSBody(params = { "h" }, script = "return (h && typeof h.getAuthEpoch === 'function') ? Number(h.getAuthEpoch()) : 0;")
	private static native double getAuthEpochJs(JSObject h);

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return false; }"
		+ "var p = v.getPublicProfile(); return !!(p && p.directSocketsAvailable);")
	private static native boolean isDirectSocketsAvailableJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return false; }"
		+ "var p = v.getPublicProfile(); return !!(p && p.persisted);")
	private static native boolean isPersistedJs();

	@JSBody(script = ""
		+ "var g = globalThis.__webcraftAuthGuard;"
		+ "if (!g || typeof g.getAuditStats !== 'function') { return false; }"
		+ "var s = g.getAuditStats(); return !!(s && s.runtimeIdbSealed);")
	private static native boolean isRuntimeIdbSealedJs();

	@JSBody(script = ""
		+ "var g = globalThis.__webcraftAuthGuard;"
		+ "if (!g || typeof g.getAuditStats !== 'function') { return false; }"
		+ "var s = g.getAuditStats(); return !!(s && s.crossRealmGuardActive);")
	private static native boolean isCrossRealmGuardActiveJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return 'none'; }"
		+ "var p = v.getPublicProfile(); return (p && p.authMode) ? String(p.authMode) : 'none';")
	private static native String authModeJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return ''; }"
		+ "var p = v.getPublicProfile(); return (p && p.username) ? String(p.username) : '';")
	private static native String linkedNameJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return ''; }"
		+ "var p = v.getPublicProfile(); return (p && p.uuid) ? String(p.uuid) : '';")
	private static native String linkedUuidJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return ''; }"
		+ "var p = v.getPublicProfile(); return (p && p.skinUrl) ? String(p.skinUrl) : '';")
	private static native String linkedSkinUrlJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getPublicProfile !== 'function') { return 'classic'; }"
		+ "var p = v.getPublicProfile(); return (p && p.skinModel) ? String(p.skinModel) : 'classic';")
	private static native String linkedSkinModelJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "return (v && typeof v.getSessionSentinel === 'function') ? String(v.getSessionSentinel() || '') : '';")
	private static native String sessionSentinelJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (v && typeof v.signOut === 'function') { v.signOut(); }")
	private static native void signOutJs();

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getDirectLinkStatus !== 'function') { return 'unlinked'; }"
		+ "var s = v.getDirectLinkStatus(); return (s && s.state) ? String(s.state) : 'unlinked';")
	private static native String directStateJs();

	@JSBody(params = { "field" }, script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getDirectLinkStatus !== 'function') { return ''; }"
		+ "var s = v.getDirectLinkStatus(); var val = s ? s[field] : '';"
		+ "return val === null || val === undefined ? '' : String(val);")
	private static native String directFieldJs(String field);

	@JSBody(script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.getDirectLinkStatus !== 'function') { return false; }"
		+ "var s = v.getDirectLinkStatus(); return !!(s && s.corsBlocked);")
	private static native boolean directCorsBlockedJs();

	@JSBody(params = { "h", "cb" }, script = ""
		+ "if (!h || typeof h.startDirectLink !== 'function') { cb(false, false, 'Vault unavailable'); return; }"
		+ "var p = h.startDirectLink();"
		+ "var onOk = function(r) {"
		+ "  cb(!!(r && r.ok), !!(r && r.corsBlocked), (r && r.error) ? String(r.error) : '');"
		+ "};"
		+ "var onErr = function(e) { cb(false, false, String(e || 'Direct link failed')); };"
		+ "if (typeof h.thenSafe === 'function') { h.thenSafe(p, onOk, onErr); } else { p.then(onOk, onErr); }")
	private static native void startDirectLinkJs(JSObject h, DirectResultCallback cb);

	@JSBody(params = { "h", "cb" }, script = ""
		+ "if (!h || typeof h.pollDirectLink !== 'function') { return; }"
		+ "var p = h.pollDirectLink();"
		+ "var onOk = function(r) {"
		+ "  if (!r || r.state === 'pending') { return; }"
		+ "  cb(r.state === 'linked', !!(r && r.corsBlocked), (r && r.error) ? String(r.error) : '');"
		+ "};"
		+ "var onErr = function(e) { cb(false, false, String(e || 'Poll failed')); };"
		+ "if (typeof h.thenSafe === 'function') { h.thenSafe(p, onOk, onErr); } else { p.then(onOk, onErr); }")
	private static native void pollDirectLinkJs(JSObject h, DirectResultCallback cb);

	@JSBody(params = { "h" }, script = ""
		+ "if (h && typeof h.cancelDirectLink === 'function') { h.cancelDirectLink(); }")
	private static native void cancelDirectLinkJs(JSObject h);

	@JSBody(params = { "h", "serverId", "uuid", "cb" }, script = ""
		+ "var v = globalThis.__webcraftAuthVault;"
		+ "if (!v || typeof v.joinServer !== 'function') { cb(false, 0, false, 'Auth vault unavailable'); return; }"
		+ "var p = v.joinServer(serverId, uuid);"
		+ "var onOk = function(r) {"
		+ "  cb(!!(r && r.ok), (r && r.status) ? (r.status | 0) : 0, !!(r && r.corsBlocked), (r && r.error) ? String(r.error) : '');"
		+ "};"
		+ "var onErr = function(e) { cb(false, 0, false, String(e || 'joinServer failed')); };"
		+ "if (h && typeof h.thenSafe === 'function') { h.thenSafe(p, onOk, onErr); } else { p.then(onOk, onErr); }")
	private static native void joinServerJs(JSObject h, String serverId, String uuid, JoinJsCallback cb);

	@JSBody(params = { "h", "relaySocketUrl", "path", "bodyJson", "cb" }, script = ""
		+ "if (!h || typeof h.relayAuthRpc !== 'function') { cb(0, '{\"message\":\"Auth vault unavailable\"}'); return; }"
		+ "var p = h.relayAuthRpc(relaySocketUrl, path, bodyJson);"
		+ "var onOk = function(r) {"
		+ "  cb((r && r.status) ? (r.status | 0) : 0, (r && r.bodyJson) ? String(r.bodyJson) : '{}');"
		+ "};"
		+ "var onErr = function(e) { cb(0, '{\"message\":\"Relay auth failed\"}'); };"
		+ "if (typeof h.thenSafe === 'function') { h.thenSafe(p, onOk, onErr); } else { p.then(onOk, onErr); }")
	private static native void relayAuthRpcJs(JSObject h, String relaySocketUrl, String path, String bodyJson, RelayRpcJsCallback cb);

	@JSBody(params = { "text" }, script = ""
		+ "var g = globalThis.__webcraftAuthGuard;"
		+ "return (g && typeof g.scrubText === 'function') ? String(g.scrubText(text)) : String(text);")
	private static native String scrubJs(String text);
}
