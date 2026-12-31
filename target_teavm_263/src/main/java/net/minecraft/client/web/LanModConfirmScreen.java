// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.web.mods.ModJarInspector;
import net.minecraft.client.web.mods.ModrinthClient;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.network.chat.Component;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.browser.Window;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Terraria-style modded LAN confirmation and download screen shown BEFORE entering a LAN world.
 *
 * <p>Displays:
 * <ul>
 *   <li>Host's modpack (if any) and every advertised mod (name, version, size, source, status)</li>
 *   <li>Any extra currently-enabled non-client-only local world mods that will be temporarily
 *       disabled for this LAN session and automatically restored on disconnect (personal
 *       client-only mods like Xaero's Minimap / Zoomify / Sodium stay untouched!)</li>
 *   <li>Strict SHA-512/SHA-1 hash, filename, size, and source verification</li>
 *   <li>Explicit opt-in consent gates for non-Modrinth HTTPS sources and bounded ({@code <= 8 MB})
 *       in-band host-to-guest local JAR transfers ({@code MCWBLB1})</li>
 *   <li>Explicit <b>Confirm &amp; Download</b> vs <b>Deny / Cancel</b> buttons and live progress bar</li>
 * </ul>
 */
public class LanModConfirmScreen extends Screen {
	private static final int COLOR_WHITE = 0xFFFFFFFF;
	private static final int COLOR_MUTED = 0xFFAAAAAA;
	private static final int COLOR_GOLD = 0xFFFFD166;
	private static final int COLOR_GREEN = 0xFF55FF88;
	private static final int COLOR_ENABLE = 0xFFB8FF57;
	private static final int COLOR_CYAN = 0xFF66E0FF;
	private static final int COLOR_AMBER = 0xFFFFAA44;
	private static final int COLOR_RED = 0xFFFF5555;
	private static final int ROW_HEIGHT = 28;
	private static final int HOST_BLOB_TIMEOUT_MS = 20000;

	private enum EntryState {
		SERVER_ONLY,
		INSTALLED_ENABLED,
		INSTALLED_DISABLED,
		WILL_DOWNLOAD,
		HASH_MISMATCH_REDOWNLOAD,
		EXTERNAL_CONSENT_NEEDED,
		HOST_TRANSFER_CONSENT_NEEDED,
		WILL_TEMP_DISABLE,
		UNAVAILABLE
	}

	private static final class ModRow {
		final LanGate.LanModItem item;
		final EntryState state;
		final String localFilename;
		final String sourceLabel;

		ModRow(final LanGate.LanModItem item, final EntryState state, final String localFilename, final String sourceLabel) {
			this.item = item;
			this.state = state;
			this.localFilename = localFilename;
			this.sourceLabel = sourceLabel;
		}
	}

	private final Screen lastScreen;
	private final String worldName;
	private final String address;
	private final String password;
	private final LanGate.LanModManifest manifest;

	private final List<ModRow> rows = new ArrayList<>();
	private final List<String> allowedWorldFiles = new ArrayList<>();
	private int downloadCount;
	private int hostTransferCount;
	private int enableOnlyCount;
	private int installedCount;
	private int serverOnlyCount;
	private int tempDisableCount;
	private int untrustedDownloadCount;
	private int unavailableRequiredCount;
	private long totalDownloadBytes;

	private boolean allowExternalConsent;
	private boolean allowHostTransferConsent;
	private boolean syncing;
	private boolean cancelled;
	private Runnable activeTransferCancel;
	private int scrollPixels;
	private String progressLabel = "";
	private int progressStep;
	private int progressTotal;
	private int progressLoadedBytes;
	private int progressTotalBytes;
	private String errorMessage = "";

	private Button confirmButton;
	private Button skipButton;
	private Button cancelButton;
	private Button consentButton;

	public LanModConfirmScreen(
			final Screen lastScreen,
			final String worldName,
			final String address,
			final String password,
			final LanGate.LanModManifest manifest) {
		super(Component.literal(manifest != null && manifest.modded ? "Modded LAN World" : "LAN Mod Compatibility"));
		this.lastScreen = lastScreen;
		this.worldName = worldName == null || worldName.isEmpty()
			? (manifest != null && !manifest.worldName.isEmpty() ? manifest.worldName : "LAN World")
			: worldName;
		this.address = address == null ? "" : address;
		this.password = password == null ? "" : password;
		this.manifest = manifest == null ? LanGate.LanModManifest.empty(this.worldName) : manifest;
		this.analyzeManifest();
	}

	/** Returns the set of client-relevant mod filenames advertised by {@code manifest}. */
	public static Set<String> allowedFilenamesFor(final LanGate.LanModManifest manifest) {
		Set<String> allowed = new LinkedHashSet<>();
		if (manifest == null || !manifest.modded || LanGate.SYNC_SERVER_ONLY.equals(manifest.syncMode)) {
			return allowed;
		}
		for (LanGate.LanModItem item : manifest.mods) {
			if (item != null && item.clientRequired && !item.serverOnly && item.safeFilename) {
				allowed.add(ModJarInspector.sanitizeFilename(item.filename));
				allowed.add(item.filename);
			}
		}
		return allowed;
	}

	/**
	 * Returns currently-enabled local non-client-only world mods NOT present in the host's manifest
	 * (personal client-only mods like Xaero's Minimap / Zoomify / Sodium are never flagged).
	 */
	public static List<String> findExtraLocalWorldMods(final LanGate.LanModManifest manifest) {
		List<String> extra = WorldModProfile.findConflictingLocalWorldMods(allowedFilenamesFor(manifest));
		return extra == null ? Collections.emptyList() : extra;
	}

	/**
	 * Returns true if the guest needs to confirm downloads, enables, host transfers, blocked entries,
	 * or temporary disabling of conflicting extra local world mods before entering the LAN world.
	 */
	public static boolean needsConfirmation(final LanGate.LanModManifest manifest) {
		if (manifest == null) {
			return false;
		}
		if (manifest.rejectedUnsafeCount > 0) {
			return true;
		}
		if (!isAlreadySatisfied(manifest)) {
			return true;
		}
		return !findExtraLocalWorldMods(manifest).isEmpty();
	}

	/**
	 * Returns true if the client already has every client-required mod installed, hash-verified,
	 * and enabled (ignoring extra local world-mod conflicts, which {@link #needsConfirmation} checks).
	 */
	public static boolean isAlreadySatisfied(final LanGate.LanModManifest manifest) {
		if (manifest == null || !manifest.modded || manifest.mods.isEmpty()) {
			return true;
		}
		if (LanGate.SYNC_SERVER_ONLY.equals(manifest.syncMode)) {
			return true;
		}
		Map<String, WebMods.InstalledMod> installed = indexInstalledMods();
		for (LanGate.LanModItem item : manifest.mods) {
			if (item == null || item.serverOnly || !item.clientRequired) {
				continue;
			}
			WebMods.InstalledMod existing = findExisting(installed, item);
			if (existing == null || !existing.enabled) {
				return false;
			}
			if (!matchesLocalHash(existing, item)) {
				return false;
			}
		}
		return true;
	}

	private static Map<String, WebMods.InstalledMod> indexInstalledMods() {
		Map<String, WebMods.InstalledMod> map = new HashMap<>();
		for (WebMods.InstalledMod m : WebMods.listMods()) {
			if (m == null || m.file == null) {
				continue;
			}
			map.put(m.file.toLowerCase(Locale.ROOT), m);
		}
		return map;
	}

	private static WebMods.InstalledMod findExisting(final Map<String, WebMods.InstalledMod> byFile, final LanGate.LanModItem item) {
		if (item == null || item.filename.isEmpty()) {
			return null;
		}
		String clean = ModJarInspector.sanitizeFilename(item.filename).toLowerCase(Locale.ROOT);
		WebMods.InstalledMod direct = byFile.get(clean);
		if (direct != null) {
			return direct;
		}
		return byFile.get(item.filename.toLowerCase(Locale.ROOT));
	}

	private static boolean matchesLocalHash(final WebMods.InstalledMod existing, final LanGate.LanModItem item) {
		if (!item.validHash) {
			return true;
		}
		byte[] bytes = WebMods.readStoredModBytes(existing.file);
		if (bytes == null || bytes.length == 0) {
			return false;
		}
		return matchesBytesHash(bytes, item);
	}

	private static boolean matchesBytesHash(final byte[] bytes, final LanGate.LanModItem item) {
		if (bytes == null || bytes.length == 0) {
			return false;
		}
		if (!item.sha1.isEmpty()) {
			String actualSha1 = ModJarInspector.sha1Hex(bytes);
			if (!actualSha1.equalsIgnoreCase(item.sha1)) {
				return false;
			}
		}
		if (!item.sha512.isEmpty()) {
			String actualSha512 = sha512Hex(bytes);
			if (actualSha512.isEmpty() || !actualSha512.equalsIgnoreCase(item.sha512)) {
				return false;
			}
		}
		return item.validHash;
	}

	private static String sha512Hex(final byte[] bytes) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-512");
			byte[] digest = md.digest(bytes);
			char[] hex = new char[digest.length * 2];
			final char[] digits = "0123456789abcdef".toCharArray();
			for (int i = 0; i < digest.length; i++) {
				int v = digest[i] & 0xFF;
				hex[i * 2] = digits[v >>> 4];
				hex[i * 2 + 1] = digits[v & 0x0F];
			}
			return new String(hex);
		} catch (Throwable ignored) {
			return "";
		}
	}

	private void analyzeManifest() {
		this.rows.clear();
		this.allowedWorldFiles.clear();
		this.downloadCount = 0;
		this.hostTransferCount = 0;
		this.enableOnlyCount = 0;
		this.installedCount = 0;
		this.serverOnlyCount = 0;
		this.tempDisableCount = 0;
		this.untrustedDownloadCount = 0;
		this.unavailableRequiredCount = 0;
		this.totalDownloadBytes = 0L;

		Map<String, WebMods.InstalledMod> installed = indexInstalledMods();
		for (LanGate.LanModItem item : this.manifest.mods) {
			if (item == null) {
				continue;
			}
			if (item.serverOnly || !item.clientRequired || LanGate.SYNC_SERVER_ONLY.equals(this.manifest.syncMode)) {
				this.serverOnlyCount++;
				this.rows.add(new ModRow(item, EntryState.SERVER_ONLY, "", "Host Server"));
				continue;
			}
			if (item.safeFilename) {
				this.allowedWorldFiles.add(ModJarInspector.sanitizeFilename(item.filename));
			}
			String source = item.trustedSource ? "Modrinth"
				: (!item.downloadUrl.isEmpty() ? "External HTTPS"
					: (item.isHostTransferable() ? "Host Direct (Local JAR)" : "Local Only"));
			WebMods.InstalledMod existing = findExisting(installed, item);
			if (existing != null) {
				if (matchesLocalHash(existing, item)) {
					if (existing.enabled) {
						this.installedCount++;
						this.rows.add(new ModRow(item, EntryState.INSTALLED_ENABLED, existing.file, source));
					} else {
						this.enableOnlyCount++;
						this.rows.add(new ModRow(item, EntryState.INSTALLED_DISABLED, existing.file, source));
					}
					continue;
				}
				if (item.isDownloadable() && item.validHash) {
					this.downloadCount++;
					this.totalDownloadBytes += item.size;
					if (!item.trustedSource) {
						this.untrustedDownloadCount++;
					}
					this.rows.add(new ModRow(item, EntryState.HASH_MISMATCH_REDOWNLOAD, existing.file, source));
					continue;
				}
				if (item.isHostTransferable()) {
					this.downloadCount++;
					this.hostTransferCount++;
					this.totalDownloadBytes += item.size;
					this.rows.add(new ModRow(item, EntryState.HOST_TRANSFER_CONSENT_NEEDED, existing.file, source));
					continue;
				}
			}
			if (item.isHostTransferable()) {
				this.downloadCount++;
				this.hostTransferCount++;
				this.totalDownloadBytes += item.size;
				this.rows.add(new ModRow(item, EntryState.HOST_TRANSFER_CONSENT_NEEDED, "", source));
			} else if (!item.isDownloadable() || !item.validHash) {
				if (item.required && this.manifest.enforcesClientMods()) {
					this.unavailableRequiredCount++;
				}
				this.rows.add(new ModRow(item, EntryState.UNAVAILABLE, "", source));
			} else if (!item.trustedSource) {
				this.downloadCount++;
				this.untrustedDownloadCount++;
				this.totalDownloadBytes += item.size;
				this.rows.add(new ModRow(item, EntryState.EXTERNAL_CONSENT_NEEDED, "", source));
			} else {
				this.downloadCount++;
				this.totalDownloadBytes += item.size;
				this.rows.add(new ModRow(item, EntryState.WILL_DOWNLOAD, "", source));
			}
		}

		// Terraria-style conflict detection: extra local non-client-only world mods will be temp-disabled & restored on leave.
		List<String> extraLocal = findExtraLocalWorldMods(this.manifest);
		for (String extraFile : extraLocal) {
			WebMods.InstalledMod m = installed.get(extraFile.toLowerCase(Locale.ROOT));
			String name = m != null && m.info != null && !m.info.name.isEmpty() ? m.info.name : extraFile;
			String ver = m != null && m.info != null ? m.info.version : "";
			String id = m != null && m.info != null ? m.info.id : "";
			long sz = m != null ? m.byteSize : 0L;
			LanGate.LanModItem synthetic = new LanGate.LanModItem(
				id, name, ver, extraFile, "", "", sz, "", "", "", "*", false, false, false, false);
			this.tempDisableCount++;
			this.rows.add(new ModRow(synthetic, EntryState.WILL_TEMP_DISABLE, extraFile, "Local Mod (Auto-Restored on Leave)"));
		}
	}

	private boolean needsConsentGate() {
		return this.untrustedDownloadCount > 0 || this.hostTransferCount > 0;
	}

	private boolean isConsentSatisfied() {
		if (this.untrustedDownloadCount > 0 && !this.allowExternalConsent) {
			return false;
		}
		if (this.hostTransferCount > 0 && !this.allowHostTransferConsent) {
			return false;
		}
		return true;
	}

	@Override
	protected void init() {
		this.clearWidgets();
		int center = this.width / 2;
		int footerY = this.height - 28;

		this.consentButton = null;
		if (this.needsConsentGate()) {
			this.consentButton = this.addRenderableWidget(Button.builder(this.consentLabel(), b -> {
				boolean next = !this.isConsentSatisfied();
				if (this.untrustedDownloadCount > 0) {
					this.allowExternalConsent = next;
				}
				if (this.hostTransferCount > 0) {
					this.allowHostTransferConsent = next;
				}
				this.consentButton.setMessage(this.consentLabel());
				this.updateButtons();
			}).bounds(center - 165, footerY - 24, 330, 20).build());
		}

		boolean allowOptionalSkip = this.manifest.modded
			&& LanGate.SYNC_OPTIONAL.equals(this.manifest.syncMode)
			&& (this.downloadCount > 0 || this.enableOnlyCount > 0);
		if (allowOptionalSkip) {
			this.confirmButton = this.addRenderableWidget(Button.builder(this.confirmLabel(), b -> this.beginSyncAndJoin())
				.bounds(center - 165, footerY, 130, 20).build());
			this.skipButton = this.addRenderableWidget(Button.builder(Component.literal("Join Without Mods"), b -> this.joinNow(false, false))
				.bounds(center - 30, footerY, 118, 20).build());
			this.cancelButton = this.addRenderableWidget(Button.builder(Component.literal("Deny / Cancel"), b -> this.denyAndClose())
				.bounds(center + 93, footerY, 72, 20).build());
		} else {
			this.confirmButton = this.addRenderableWidget(Button.builder(this.confirmLabel(), b -> this.beginSyncAndJoin())
				.bounds(center - 155, footerY, 160, 20).build());
			this.skipButton = null;
			this.cancelButton = this.addRenderableWidget(Button.builder(Component.literal("Deny / Cancel"), b -> this.denyAndClose())
				.bounds(center + 15, footerY, 140, 20).build());
		}
		this.updateButtons();
	}

	private Component consentLabel() {
		String state = this.isConsentSatisfied() ? "ON" : "OFF";
		if (this.hostTransferCount > 0 && this.untrustedDownloadCount > 0) {
			return Component.literal("Allow Host Local JARs (" + this.hostTransferCount + ") & External URLs ("
				+ this.untrustedDownloadCount + "): " + state);
		}
		if (this.hostTransferCount > 0) {
			return Component.literal("Allow Host Direct Local JAR Transfer (" + this.hostTransferCount + "): " + state);
		}
		return Component.literal("Allow Unverified External Source (" + this.untrustedDownloadCount + "): " + state);
	}

	private Component confirmLabel() {
		if (this.syncing) {
			return Component.literal("Syncing Mods...");
		}
		if (!this.errorMessage.isEmpty()) {
			return Component.literal("Retry Sync");
		}
		if (this.downloadCount > 0) {
			return Component.literal("Confirm & Download");
		}
		if (this.tempDisableCount > 0 && this.enableOnlyCount == 0) {
			return Component.literal("Confirm & Join");
		}
		if (this.enableOnlyCount > 0) {
			return Component.literal("Confirm & Apply");
		}
		return Component.literal("Confirm & Join");
	}

	private void updateButtons() {
		if (this.confirmButton == null) {
			return;
		}
		this.confirmButton.setMessage(this.confirmLabel());
		boolean blockedByConsent = !this.isConsentSatisfied();
		boolean blockedByUnavailable = this.unavailableRequiredCount > 0;
		boolean blockedBySize = this.totalDownloadBytes > LanGate.MAX_TOTAL_SYNC_BYTES;
		this.confirmButton.active = !this.syncing && !blockedByConsent && !blockedByUnavailable && !blockedBySize;
		if (this.skipButton != null) {
			this.skipButton.active = !this.syncing;
		}
		if (this.consentButton != null) {
			this.consentButton.active = !this.syncing;
		}
		if (this.cancelButton != null) {
			this.cancelButton.active = true;
		}
	}

	private void denyAndClose() {
		this.cancelled = true;
		this.syncing = false;
		Runnable cancel = this.activeTransferCancel;
		this.activeTransferCancel = null;
		if (cancel != null) {
			try {
				cancel.run();
			} catch (Throwable ignored) {
			}
		}
		if (LanServers.isP2pAddress(this.address)) {
			LanJoinScreen.closeP2pGuest();
		}
		this.minecraft.gui.setScreen(this.lastScreen);
	}

	private void beginSyncAndJoin() {
		if (this.syncing) {
			return;
		}
		if (this.totalDownloadBytes > LanGate.MAX_TOTAL_SYNC_BYTES) {
			this.errorMessage = "Total download size exceeds " + formatBytes(LanGate.MAX_TOTAL_SYNC_BYTES) + " safety limit";
			this.updateButtons();
			return;
		}
		if (!this.isConsentSatisfied()) {
			this.errorMessage = "Explicitly enable the consent toggle before downloading unverified or host-local JARs";
			this.updateButtons();
			return;
		}
		if (this.unavailableRequiredCount > 0) {
			this.errorMessage = this.unavailableRequiredCount + " required mod(s) cannot be downloaded automatically (missing verified source/hash)";
			this.updateButtons();
			return;
		}

		List<ModrinthClient.SyncModSpec> remoteSpecs = new ArrayList<>();
		List<LanGate.LanModItem> hostTransferItems = new ArrayList<>();
		List<String> enableOnlyFiles = new ArrayList<>();
		for (ModRow row : this.rows) {
			if (row.state == EntryState.WILL_DOWNLOAD
					|| row.state == EntryState.HASH_MISMATCH_REDOWNLOAD
					|| row.state == EntryState.EXTERNAL_CONSENT_NEEDED) {
				LanGate.LanModItem it = row.item;
				if (!it.safeFilename || !it.validHash || !it.isDownloadable()) {
					if (it.required && this.manifest.enforcesClientMods()) {
						this.errorMessage = "Unsafe or unverified required mod blocked: " + it.filename;
						this.updateButtons();
						return;
					}
					continue;
				}
				remoteSpecs.add(new ModrinthClient.SyncModSpec(
					it.projectId,
					it.id,
					it.versionId,
					it.name.isEmpty() ? it.filename : it.name,
					it.filename,
					it.downloadUrl,
					it.sha1,
					it.sha512,
					it.size,
					it.required));
			} else if (row.state == EntryState.HOST_TRANSFER_CONSENT_NEEDED) {
				hostTransferItems.add(row.item);
			} else if (row.state == EntryState.INSTALLED_DISABLED && !row.localFilename.isEmpty()) {
				enableOnlyFiles.add(row.localFilename);
			}
		}

		if (remoteSpecs.isEmpty() && hostTransferItems.isEmpty()) {
			this.applyLocalOverridesAndJoin(enableOnlyFiles);
			return;
		}

		this.syncing = true;
		this.cancelled = false;
		this.errorMessage = "";
		this.progressStep = 0;
		this.progressTotal = remoteSpecs.size() + hostTransferItems.size();
		this.progressLoadedBytes = 0;
		this.progressTotalBytes = (int)Math.min(Integer.MAX_VALUE, this.totalDownloadBytes);
		this.updateButtons();

		if (remoteSpecs.isEmpty()) {
			this.downloadHostBlobsSequentially(hostTransferItems, 0, new ArrayList<>(), enableOnlyFiles);
			return;
		}

		this.progressLabel = "Downloading " + remoteSpecs.size() + " verified mod(s)...";
		ModrinthClient.installVerifiedModList(
			remoteSpecs,
			true,
			(label, stepIndex, totalSteps, loadedBytes, totalBytes) -> {
				if (this.cancelled) {
					return;
				}
				this.progressLabel = label == null ? "Syncing..." : label;
				this.progressStep = stepIndex;
				this.progressTotal = Math.max(1, totalSteps + hostTransferItems.size());
				this.progressLoadedBytes = loadedBytes;
				this.progressTotalBytes = totalBytes;
			},
			(ok, message) -> {
				if (this.cancelled) {
					return;
				}
				if (!Boolean.TRUE.equals(ok)) {
					this.failSync((message == null || message.isEmpty())
						? "Failed to download or verify required mods" : message);
					return;
				}
				if (hostTransferItems.isEmpty()) {
					this.applyLocalOverridesAndJoin(enableOnlyFiles);
				} else {
					this.downloadHostBlobsSequentially(hostTransferItems, 0, new ArrayList<>(), enableOnlyFiles);
				}
			});
	}

	private static final class VerifiedBlob {
		final String filename;
		final byte[] bytes;

		VerifiedBlob(final String filename, final byte[] bytes) {
			this.filename = filename;
			this.bytes = bytes;
		}
	}

	private void downloadHostBlobsSequentially(
			final List<LanGate.LanModItem> items,
			final int index,
			final List<VerifiedBlob> downloaded,
			final List<String> enableOnlyFiles) {
		if (this.cancelled) {
			return;
		}
		if (index >= items.size()) {
			// Install all verified host-transferred local JARs atomically inside ONE batch!
			this.progressLabel = "Applying " + downloaded.size() + " verified host-transferred mod(s)...";
			WebMods.beginBatch();
			try {
				for (VerifiedBlob blob : downloaded) {
					WebMods.accept(blob.filename, blob.bytes);
				}
			} finally {
				WebMods.endBatch();
			}
			this.applyLocalOverridesAndJoin(enableOnlyFiles);
			return;
		}
		final LanGate.LanModItem item = items.get(index);
		this.progressLabel = "Host transfer (" + (index + 1) + "/" + items.size() + "): "
			+ (item.name.isEmpty() ? item.filename : item.name);
		this.progressStep = index;
		this.progressTotal = items.size();
		this.progressLoadedBytes = 0;
		this.progressTotalBytes = (int)Math.min(Integer.MAX_VALUE, item.size);

		this.fetchHostBlob(item, (bytes, err) -> {
			if (this.cancelled) {
				return;
			}
			if (err != null && !err.isEmpty()) {
				this.failSync("Host transfer failed for " + item.filename + ": " + err);
				return;
			}
			if (bytes == null || bytes.length == 0 || bytes.length > LanGate.MAX_HOST_TRANSFER_FILE_BYTES) {
				this.failSync("Host transfer size out of bounds for " + item.filename);
				return;
			}
			if (!matchesBytesHash(bytes, item)) {
				this.failSync("SHA-512/SHA-1 hash mismatch on host transfer: " + item.filename);
				return;
			}
			downloaded.add(new VerifiedBlob(ModJarInspector.sanitizeFilename(item.filename), bytes));
			this.downloadHostBlobsSequentially(items, index + 1, downloaded, enableOnlyFiles);
		});
	}

	@FunctionalInterface
	private interface BlobResultCallback {
		void done(byte[] bytes, String error);
	}

	private static final class JsObjectRef {
		JSObject value;
	}

	private void fetchHostBlob(final LanGate.LanModItem item, final BlobResultCallback cb) {
		ServerAddress parsed = ServerAddress.parseString(this.address);
		String host = parsed.getHost();
		int port = parsed.getPort();
		boolean isP2p = LanServers.isP2pAddress(host, port);
		final byte[] req = LanGate.encodeModBlobRequest(host, port, LanGate.hash(this.password), item.filename);
		final LanGate.VarIntFrameUnwrapper frameUnwrapper = new LanGate.VarIntFrameUnwrapper(LanGate.MAX_HOST_TRANSFER_FILE_BYTES + 64);
		final int headerLen = LanGate.BLOB_MAGIC.length + 4;
		final byte[] headerBuf = new byte[headerLen];
		final int[] headerFilled = { 0 };
		final int[] expectedPayloadBytes = { -1 };
		final boolean[] isErrorEnvelope = { false };
		final ByteArrayOutputStream acc = new ByteArrayOutputStream((int)Math.min(Math.max(item.size, 4096L), 262144L));
		final boolean[] done = { false };
		final int[] streamIdHolder = { -1 };
		final JsObjectRef p2pHolder = new JsObjectRef();
		final int[] timeoutHolder = { -1 };

		final Runnable cleanup = () -> {
			if (timeoutHolder[0] >= 0) {
				Window.clearTimeout(timeoutHolder[0]);
				timeoutHolder[0] = -1;
			}
			if (streamIdHolder[0] >= 0) {
				WebRelayRpc.forgetBinaryStream(streamIdHolder[0]);
				streamIdHolder[0] = -1;
			}
			if (p2pHolder.value != null) {
				p2pGuestDetachJs(p2pHolder.value);
				p2pHolder.value = null;
			}
		};
		final Runnable cancelTransfer = () -> {
			if (!done[0]) {
				done[0] = true;
			}
			cleanup.run();
		};
		final Runnable clearAndCleanup = () -> {
			if (this.activeTransferCancel == cancelTransfer) {
				this.activeTransferCancel = null;
			}
			cleanup.run();
		};
		this.activeTransferCancel = cancelTransfer;

		timeoutHolder[0] = Window.setTimeout(() -> {
			if (!done[0]) {
				done[0] = true;
				clearAndCleanup.run();
				cb.done(null, "Timed out waiting for host JAR transfer");
			}
		}, HOST_BLOB_TIMEOUT_MS);

		final java.util.function.Consumer<byte[]> onChunk = rawChunk -> {
			if (done[0] || this.cancelled || rawChunk == null || rawChunk.length == 0) {
				return;
			}
			final byte[] chunk;
			try {
				chunk = frameUnwrapper.feed(rawChunk);
			} catch (IllegalStateException e) {
				done[0] = true;
				clearAndCleanup.run();
				cb.done(null, "Corrupt host transfer wire frame");
				return;
			}
			if (chunk.length == 0) {
				return;
			}
			int off = 0;
			// Parse the 12-byte MCWBLB1 / MCWMOD1-error header ONCE to keep transfer O(N) with zero chunk-copy churn.
			if (expectedPayloadBytes[0] < 0) {
				int need = headerLen - headerFilled[0];
				int take = Math.min(need, chunk.length);
				System.arraycopy(chunk, 0, headerBuf, headerFilled[0], take);
				headerFilled[0] += take;
				off += take;
				if (!LanGate.isBlobResponsePrefix(headerBuf, 0, headerFilled[0])
						&& !LanGate.isManifestResponsePrefix(headerBuf, 0, headerFilled[0])) {
					done[0] = true;
					clearAndCleanup.run();
					cb.done(null, "Invalid host transfer response header");
					return;
				}
				if (headerFilled[0] < headerLen) {
					return;
				}
				if (LanGate.isManifestResponsePrefix(headerBuf, 0, headerLen)) {
					int expTotal = LanGate.expectedManifestResponseBytes(headerBuf);
					if (expTotal < 0) {
						done[0] = true;
						clearAndCleanup.run();
						cb.done(null, "Host refused mod transfer");
						return;
					}
					isErrorEnvelope[0] = true;
					expectedPayloadBytes[0] = expTotal - headerLen;
					acc.write(headerBuf, 0, headerLen);
				} else {
					int expTotal = LanGate.expectedBlobResponseBytes(headerBuf);
					if (expTotal < 0) {
						done[0] = true;
						clearAndCleanup.run();
						cb.done(null, "Host transfer header declares invalid size");
						return;
					}
					expectedPayloadBytes[0] = expTotal - headerLen;
					this.progressTotalBytes = expectedPayloadBytes[0];
				}
			}

			int rem = chunk.length - off;
			if (rem > 0) {
				int maxAllowed = isErrorEnvelope[0] ? (LanGate.MAX_MANIFEST_BYTES + headerLen) : expectedPayloadBytes[0];
				if (acc.size() + rem > maxAllowed) {
					done[0] = true;
					clearAndCleanup.run();
					cb.done(null, "Host transfer exceeded declared/8 MB safety cap");
					return;
				}
				acc.write(chunk, off, rem);
			}
			if (isErrorEnvelope[0]) {
				if (acc.size() >= headerLen + expectedPayloadBytes[0]) {
					LanGate.LanModManifest errM = LanGate.decodeModManifestResponse(acc.toByteArray());
					done[0] = true;
					clearAndCleanup.run();
					cb.done(null, errM != null && !errM.message.isEmpty() ? errM.message : "Host refused mod transfer");
				}
				return;
			}
			this.progressLoadedBytes = acc.size();
			if (acc.size() >= expectedPayloadBytes[0]) {
				done[0] = true;
				clearAndCleanup.run();
				cb.done(acc.toByteArray(), "");
			}
		};

		if (isP2p) {
			p2pHolder.value = attachP2pGuestJs((kind, data, reason) -> {
				if (done[0]) {
					return;
				}
				if (kind == 0) {
					if (p2pHolder.value != null) {
						p2pGuestSendJs(p2pHolder.value, Int8Array.copyFromJavaArray(req));
					}
				} else if (kind == 1 && data != null) {
					onChunk.accept(data.copyToJavaArray());
				} else {
					done[0] = true;
					clearAndCleanup.run();
					cb.done(null, reason == null || reason.isEmpty() ? "P2P channel closed during transfer" : reason);
				}
			});
			if (p2pHolder.value == null) {
				done[0] = true;
				clearAndCleanup.run();
				cb.done(null, "Direct P2P session unavailable");
			}
			return;
		}

		final int streamId = WebRelayRpc.allocateStreamId();
		streamIdHolder[0] = streamId;
		final WispTransitSession session = new WispTransitSession(
			new WispTransitSession.Socket() {
				@Override
				public void send(final byte[] frame) {
					WebRelayRpc.sendBinary(streamId, frame);
				}

				@Override
				public void close() {
					WebRelayRpc.forgetBinaryStream(streamId);
				}
			},
			new WispTransitSession.Sink() {
				@Override
				public void data(final byte[] mcBytes) {
					onChunk.accept(mcBytes);
				}

				@Override
				public void closed(final int reason) {
					if (!done[0]) {
						done[0] = true;
						clearAndCleanup.run();
						cb.done(null, "Host closed transfer stream early (reason " + reason + ")");
					}
				}
			},
			streamId, host, port);

		WebRelayRpc.registerBinaryStream(streamId, (kind, data, reason) -> {
			if (done[0]) {
				return;
			}
			switch (kind) {
				case WebRelayRpc.BINARY_OPENED -> {
					session.start();
					session.send(req);
				}
				case WebRelayRpc.BINARY_FRAME -> {
					if (data != null) {
						session.onFrame(data.copyToJavaArray());
					}
				}
				case WebRelayRpc.BINARY_CLOSED -> {
					if (!done[0]) {
						done[0] = true;
						clearAndCleanup.run();
						cb.done(null, reason == null || reason.isEmpty() ? "Relay stream closed during transfer" : reason);
					}
				}
				default -> {
				}
			}
		});
	}

	private void applyLocalOverridesAndJoin(final List<String> enableOnlyFiles) {
		this.syncing = false;
		if (this.tempDisableCount > 0 || !this.allowedWorldFiles.isEmpty()) {
			// Apply Terraria-style session override: enables world/modpack mods & temp-disables extra local world mods
			// (leaving personal client-only mods untouched); auto-restored when JsWispTransport closes on disconnect!
			LanServers.beginLanModSession(this.allowedWorldFiles, this.manifest.hasModpack() ? this.allowedWorldFiles : null);
		} else if (!enableOnlyFiles.isEmpty()) {
			WebMods.enableModsBatch(enableOnlyFiles);
		}
		if (WebMods.engineSetDiffers(null) && !"off".equals(WebMods.engineMode())) {
			// Java mods start with the page: come back with this server's mods running, then join again.
			if (WebMods.engineReloadWith(null, null)) {
				this.errorMessage = "Reloading to start this server's mods - join again afterwards";
				this.updateButtons();
				return;
			}
		}
		this.joinNow(true, true);
	}

	private void failSync(final String message) {
		this.syncing = false;
		this.errorMessage = message == null || message.isEmpty() ? "Mod sync failed" : message;
		this.analyzeManifest();
		this.updateButtons();
	}

	private void joinNow(final boolean sendManifestHash, final boolean keepSessionOverride) {
		if (!keepSessionOverride) {
			LanServers.endLanModSession(0L);
		}
		if (sendManifestHash && !this.manifest.sha256Prefix.isEmpty()) {
			LanServers.useManifestHash(this.address, this.manifest.sha256Prefix);
		}
		LanJoinScreen.connectDirect(this.lastScreen, this.worldName, this.address, this.password);
	}

	@Override
	public void onClose() {
		this.denyAndClose();
	}

	@Override
	public boolean mouseScrolled(final double mouseX, final double mouseY, final double scrollX, final double scrollY) {
		int maxScroll = this.maxScrollPixels();
		if (maxScroll > 0) {
			this.scrollPixels = Math.max(0, Math.min(maxScroll, this.scrollPixels - (int)(scrollY * 22.0)));
			return true;
		}
		return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
	}

	private int listTop() {
		int y = 46;
		if (this.manifest.hasModpack()) {
			y += 14;
		}
		if (this.manifest.rejectedUnsafeCount > 0 || this.untrustedDownloadCount > 0
				|| this.hostTransferCount > 0 || this.unavailableRequiredCount > 0 || this.tempDisableCount > 0) {
			y += 14;
		}
		return y;
	}

	private int listBottom() {
		int bottom = this.height - 54;
		if (this.needsConsentGate()) {
			bottom -= 24;
		}
		return Math.max(this.listTop() + ROW_HEIGHT, bottom);
	}

	private int maxScrollPixels() {
		int content = this.rows.size() * ROW_HEIGHT + 6;
		int view = this.listBottom() - this.listTop();
		return Math.max(0, content - view);
	}

	@Override
	public void extractRenderState(final GuiGraphicsExtractor graphics) {
		int mouseX = graphics.mouseX();
		int mouseY = graphics.mouseY();
		super.extractRenderState(graphics);
		int center = this.width / 2;
		int y = 12;

		String heading = this.manifest.modded ? ("Modded LAN World: " + this.worldName) : ("Vanilla LAN World: " + this.worldName);
		graphics.centeredText(this.font, Component.literal(fit(heading, this.width - 32)), center, y, COLOR_WHITE);
		y += 13;

		if (this.manifest.hasModpack()) {
			String mp = "Modpack: " + (this.manifest.modpackName.isEmpty() ? this.manifest.modpackSlug : this.manifest.modpackName)
				+ (this.manifest.modpackVersion.isEmpty() ? "" : " v" + this.manifest.modpackVersion);
			graphics.centeredText(this.font, Component.literal(fit(mp, this.width - 40)), center, y, COLOR_GOLD);
			y += 14;
		}

		String summary = this.buildSummaryText();
		graphics.centeredText(this.font, Component.literal(fit(summary, this.width - 40)), center, y, COLOR_MUTED);
		y += 14;

		if (this.manifest.rejectedUnsafeCount > 0) {
			graphics.centeredText(this.font, Component.literal(
				"Security: blocked " + this.manifest.rejectedUnsafeCount + " unsafe manifest entry(s) (path/size/URL)"),
				center, y, COLOR_RED);
			y += 14;
		} else if (this.unavailableRequiredCount > 0) {
			graphics.centeredText(this.font, Component.literal(
				this.unavailableRequiredCount + " required mod(s) lack a verified download source or hash"),
				center, y, COLOR_RED);
			y += 14;
		} else if (this.hostTransferCount > 0) {
			graphics.centeredText(this.font, Component.literal(
				this.hostTransferCount + " host-local JAR(s) offered via SHA-512 verified direct transfer (consent required)"),
				center, y, COLOR_AMBER);
			y += 14;
		} else if (this.untrustedDownloadCount > 0) {
			graphics.centeredText(this.font, Component.literal(
				"Warning: " + this.untrustedDownloadCount + " mod(s) use non-Modrinth HTTPS URLs (consent required)"),
				center, y, COLOR_AMBER);
			y += 14;
		} else if (this.tempDisableCount > 0) {
			graphics.centeredText(this.font, Component.literal(
				this.tempDisableCount + " extra local world mod(s) will be temp-disabled (restored on leave; client-only stay on)"),
				center, y, COLOR_AMBER);
			y += 14;
		}

		int panelW = Math.min(460, this.width - 32);
		int panelLeft = center - panelW / 2;
		int panelRight = panelLeft + panelW;
		int top = this.listTop();
		int bottom = this.listBottom();
		this.scrollPixels = Math.max(0, Math.min(this.maxScrollPixels(), this.scrollPixels));

		graphics.fill(panelLeft, top, panelRight, bottom, 0xA010141A);
		graphics.fill(panelLeft, top, panelRight, top + 1, 0xFF3A4454);
		graphics.fill(panelLeft, bottom - 1, panelRight, bottom, 0xFF3A4454);

		graphics.enableScissor(panelLeft + 1, top + 1, panelRight - 1, bottom - 1);
		int rowY = top + 4 - this.scrollPixels;
		for (int i = 0; i < this.rows.size(); i++) {
			ModRow row = this.rows.get(i);
			if (rowY + ROW_HEIGHT >= top && rowY <= bottom) {
				int bg = (i % 2 == 0) ? 0x22FFFFFF : 0x12FFFFFF;
				graphics.fill(panelLeft + 4, rowY, panelRight - 4, rowY + ROW_HEIGHT - 2, bg);

				String badge = badgeText(row.state);
				int badgeColor = badgeColor(row.state);
				int badgeW = this.font.width(badge);
				int rightEdge = panelRight - 10;
				graphics.text(this.font, badge, rightEdge - badgeW, rowY + 4, badgeColor);

				String title = row.item.name.isEmpty() ? row.item.filename : row.item.name;
				if (!row.item.version.isEmpty()) {
					title = title + " (" + row.item.version + ")";
				}
				int maxTitleW = Math.max(40, (rightEdge - badgeW - 10) - (panelLeft + 10));
				graphics.text(this.font, fit(title, maxTitleW), panelLeft + 10, rowY + 4, COLOR_WHITE);

				String hashSuffix = (row.state == EntryState.SERVER_ONLY || row.state == EntryState.WILL_TEMP_DISABLE)
					? "" : (row.item.validHash ? " · verified hash" : " · NO HASH");
				String meta = row.item.filename
					+ (row.item.size > 0 ? " · " + formatBytes(row.item.size) : "")
					+ " · " + row.sourceLabel + hashSuffix;
				graphics.text(this.font, fit(meta, panelW - 20), panelLeft + 10, rowY + 15, COLOR_MUTED);
			}
			rowY += ROW_HEIGHT;
		}
		if (this.rows.isEmpty()) {
			graphics.centeredText(this.font, Component.literal("No client mod changes required."), center, (top + bottom) / 2 - 4, COLOR_GREEN);
		}
		graphics.disableScissor();

		int maxScroll = this.maxScrollPixels();
		if (maxScroll > 0) {
			int trackH = Math.max(10, bottom - top - 8);
			int thumbH = Math.max(16, (int)((double)trackH * (bottom - top) / (this.rows.size() * ROW_HEIGHT + 6)));
			int thumbY = top + 4 + (int)((double)(trackH - thumbH) * this.scrollPixels / maxScroll);
			graphics.fill(panelRight - 5, top + 4, panelRight - 2, bottom - 4, 0x44FFFFFF);
			graphics.fill(panelRight - 5, thumbY, panelRight - 2, thumbY + thumbH, 0xBBFFFFFF);
		}

		int statusY = bottom + 6;
		if (this.syncing) {
			int barW = Math.min(340, this.width - 60);
			int barX = center - barW / 2;
			int barY = statusY + 11;
			graphics.centeredText(this.font, Component.literal(fit(this.progressLabel, this.width - 40)), center, statusY, COLOR_GOLD);
			graphics.fill(barX, barY, barX + barW, barY + 6, 0xFF1A1E26);
			double frac = 0.0;
			if (this.progressTotalBytes > 0 && this.progressLoadedBytes > 0) {
				frac = Math.min(1.0, (double)this.progressLoadedBytes / (double)this.progressTotalBytes);
			} else if (this.progressTotal > 0) {
				frac = Math.min(1.0, (double)this.progressStep / (double)this.progressTotal);
			}
			int fillW = (int)Math.round((barW - 2) * frac);
			if (fillW > 0) {
				graphics.fill(barX + 1, barY + 1, barX + 1 + fillW, barY + 5, COLOR_GREEN);
			} else {
				int seg = Math.max(24, barW / 5);
				int pos = (int)((System.currentTimeMillis() / 12L) % Math.max(1, barW - seg));
				graphics.fill(barX + 1 + pos, barY + 1, Math.min(barX + barW - 1, barX + 1 + pos + seg), barY + 5, COLOR_GOLD);
			}
		} else if (!this.errorMessage.isEmpty()) {
			graphics.centeredText(this.font, Component.literal(fit(this.errorMessage, this.width - 36)), center, statusY + 4, COLOR_RED);
		} else {
			String hint = this.downloadCount > 0
				? "Mods are SHA-512/SHA-1 verified, downloaded, and applied in one batch. Client-only mods stay local."
				: (this.tempDisableCount > 0
					? "Temporarily disabled extra world mods are automatically restored when you disconnect."
					: (this.serverOnlyCount > 0 && this.enableOnlyCount == 0
						? "Server-only mods run on the host — no client download needed."
						: "Click Confirm to apply and join."));
			graphics.centeredText(this.font, Component.literal(fit(hint, this.width - 36)), center, statusY + 4, COLOR_MUTED);
		}
	}

	private String buildSummaryText() {
		StringBuilder sb = new StringBuilder();
		if (this.downloadCount > 0) {
			sb.append(this.downloadCount).append(" to download");
			if (this.totalDownloadBytes > 0) {
				sb.append(" (").append(formatBytes(this.totalDownloadBytes)).append(")");
			}
		}
		if (this.enableOnlyCount > 0) {
			if (sb.length() > 0) {
				sb.append(" · ");
			}
			sb.append(this.enableOnlyCount).append(" to enable");
		}
		if (this.tempDisableCount > 0) {
			if (sb.length() > 0) {
				sb.append(" · ");
			}
			sb.append(this.tempDisableCount).append(" to temp-disable");
		}
		if (this.installedCount > 0) {
			if (sb.length() > 0) {
				sb.append(" · ");
			}
			sb.append(this.installedCount).append(" installed");
		}
		if (this.serverOnlyCount > 0) {
			if (sb.length() > 0) {
				sb.append(" · ");
			}
			sb.append(this.serverOnlyCount).append(" server-only");
		}
		if (sb.length() == 0) {
			sb.append("No client mods required");
		}
		if (this.manifest.modded) {
			sb.append(" · Policy: ").append(this.manifest.syncMode);
		}
		return sb.toString();
	}

	private static String badgeText(final EntryState state) {
		switch (state) {
			case SERVER_ONLY:
				return "[Server-Only]";
			case INSTALLED_ENABLED:
				return "[Installed]";
			case INSTALLED_DISABLED:
				return "[Will Enable]";
			case WILL_DOWNLOAD:
				return "[Download]";
			case HASH_MISMATCH_REDOWNLOAD:
				return "[Re-Download]";
			case EXTERNAL_CONSENT_NEEDED:
				return "[External Source]";
			case HOST_TRANSFER_CONSENT_NEEDED:
				return "[Host Transfer]";
			case WILL_TEMP_DISABLE:
				return "[Will Temp-Disable]";
			default:
				return "[Unavailable]";
		}
	}

	private static int badgeColor(final EntryState state) {
		switch (state) {
			case SERVER_ONLY:
				return COLOR_CYAN;
			case INSTALLED_ENABLED:
				return COLOR_GREEN;
			case INSTALLED_DISABLED:
				return COLOR_ENABLE;
			case WILL_DOWNLOAD:
				return COLOR_GOLD;
			case HASH_MISMATCH_REDOWNLOAD:
			case EXTERNAL_CONSENT_NEEDED:
			case HOST_TRANSFER_CONSENT_NEEDED:
			case WILL_TEMP_DISABLE:
				return COLOR_AMBER;
			default:
				return COLOR_RED;
		}
	}

	private String fit(final String text, final int maxWidth) {
		if (text == null || text.isEmpty() || maxWidth <= 12) {
			return "";
		}
		if (this.font.width(text) <= maxWidth) {
			return text;
		}
		String ellipsis = "...";
		int target = Math.max(0, maxWidth - this.font.width(ellipsis));
		String cut = this.font.plainSubstrByWidth(text, target);
		return cut + ellipsis;
	}

	private static String formatBytes(final long bytes) {
		if (bytes < 1024L) {
			return bytes + " B";
		}
		if (bytes < 1024L * 1024L) {
			return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
		}
		return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
	}

	@JSFunctor
	private interface P2pBlobEvents extends JSObject {
		void event(int kind, Int8Array data, String reason);
	}

	@JSBody(params = { "cb" }, script = ""
		+ "if (!globalThis.__minecraftP2pLan) { return null; }"
		+ "return globalThis.__minecraftP2pLan.attachGuestTransport(cb);")
	private static native JSObject attachP2pGuestJs(P2pBlobEvents cb);

	@JSBody(params = { "handle", "bytes" }, script = "if (handle && handle.send) { handle.send(bytes); }")
	private static native void p2pGuestSendJs(JSObject handle, Int8Array bytes);

	@JSBody(params = { "handle" }, script = "if (handle && handle.close) { handle.close(); }")
	private static native void p2pGuestDetachJs(JSObject handle);
}
