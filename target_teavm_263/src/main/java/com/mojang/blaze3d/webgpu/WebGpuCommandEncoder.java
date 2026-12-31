// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.webgpu;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.bytes.ByteList;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.teavm.jso.JSObject;

final class WebGpuCommandEncoder implements CommandEncoderBackend {
	final WebGpuDevice device;
	private final WebGpuTransientMemory transientMemory;
	private final WebGpuRenderPass reusablePass;
	private final String[][] colorFormatsByLen = new String[9][];
	private final boolean[] passColorClear = new boolean[9];
	private final float[] passColorR = new float[9];
	private final float[] passColorG = new float[9];
	private final float[] passColorB = new float[9];
	private final float[] passColorA = new float[9];
	private final List<WebGpuBuffer> dirtyBuffers = new ArrayList<>(16);
	private final List<WebGpuTexture> pendingClears = new ArrayList<>(4);
	private final List<WebGpuTextureView> passAttachments = new ArrayList<>(8);
	private final WebGpuTextureView[] subpassColorViews = new WebGpuTextureView[9];
	private WebGpuRenderPass current;
	final CommandStream cmds = new CommandStream();
	int frameIndex = 1;
	private int drawsThisFrame;
	private int copiesThisFrame;
	private WebGpuBuffer fanIndices;
	private int fanVertices;
	WebGpuBuffer lastStagedBlock;
	int lastStagedOffset;

	WebGpuCommandEncoder(WebGpuDevice device) {
		this.device = device;
		this.transientMemory = new WebGpuTransientMemory(device);
		this.reusablePass = new WebGpuRenderPass(this);
	}

	boolean frameHasDraws() {
		return drawsThisFrame > 0;
	}

	boolean frameHasGpuWork() {
		return drawsThisFrame > 0 || copiesThisFrame > 0;
	}

	boolean passOpen() {
		return passOpen;
	}

	private boolean passOpen;

	void countDraw() {
		drawsThisFrame++;
	}

	void countDraws(int count) {
		drawsThisFrame += count;
	}

	void countCopy() {
		copiesThisFrame++;
	}

	void switchActivePass(
		int[] colorViews, String[] colorFmts, int colorCount,
		int depthView, String depthFmt,
		boolean clearColor, float r, float g, float b, float a,
		boolean clearDepth, float depthClear
	) {
		if (current != null) {
			current.switchPhysicalPass(colorViews, colorFmts, colorCount, depthView, depthFmt, clearColor, r, g, b, a, clearDepth, depthClear);
			return;
		}
		if (!clearColor && !clearDepth) {
			return;
		}
		flushPendingClears();
		WebGpuNatives.passBegin();
		for (int i = 0; i < colorCount; i++) {
			int vh = colorViews != null && i < colorViews.length ? colorViews[i] : 0;
			String fmt = colorFmts != null && i < colorFmts.length ? colorFmts[i] : null;
			WebGpuNatives.passColorHandle(vh, fmt, clearColor, r, g, b, a);
		}
		if (depthView > 0) {
			WebGpuNatives.passDepthHandle(depthView, clearDepth, depthClear);
		}
		WebGpuNatives.passStart("pack-clear", depthView > 0 ? depthFmt : null);
		WebGpuNatives.passEnd();
		copiesThisFrame++;
	}

	void endActivePhysicalPass() {
		if (current != null) {
			current.endPhysicalPass();
		} else {
			WebGpuNatives.passEnd();
		}
	}

	void setActivePassScissor(int x, int y, int w, int h) {
		if (current != null) {
			current.setOverrideScissor(x, y, w, h);
		}
	}

	void clearActivePassScissor() {
		if (current != null) {
			current.clearOverrideScissor();
		}
	}

	void flushPendingEncoder() {
		if (current != null) {
			current.endPhysicalPass();
		}
		flushPendingClears();
		flushDirtyBuffers();
		transientMemory.flushPending();
		WebGpuNatives.flushEncoder();
	}

	void abortFrameForRecovery() {
		passOpen = false;
		cmds.reset();
		if (current != null) {
			current.release();
			current = null;
		}
		for (int i = 0; i < pendingClears.size(); i++) {
			pendingClears.get(i).pendingClear = false;
		}
		pendingClears.clear();
		lastStagedBlock = null;
		transientMemory.rotate();
		WebGpuNatives.abortFrame();
	}

	void markDirty(WebGpuBuffer buf, int start, int end) {
		buf.markDirtyRange(start, end);
		if (!buf.dirtyQueued) {
			buf.dirtyQueued = true;
			dirtyBuffers.add(buf);
		}
	}

	private void flushDirtyBuffers() {
		int n = dirtyBuffers.size();
		if (n == 0) {
			return;
		}
		for (int i = 0; i < n; i++) {
			WebGpuBuffer b = dirtyBuffers.get(i);
			b.dirtyQueued = false;
			if (!b.isClosed() && b.isDirty()) {
				b.flushDirtyNow();
			} else {
				b.clearDirty();
			}
		}
		dirtyBuffers.clear();
	}

	private void deferColorClear(WebGpuTexture tex, Vector4fc c) {
		tex.clearR = c.x();
		tex.clearG = c.y();
		tex.clearB = c.z();
		tex.clearA = c.w();
		tex.pendingClearIsDepth = false;
		if (!tex.pendingClear) {
			tex.pendingClear = true;
			pendingClears.add(tex);
		}
	}

	private void deferDepthClear(WebGpuTexture tex, float depth) {
		tex.clearDepth = depth;
		tex.pendingClearIsDepth = true;
		if (!tex.pendingClear) {
			tex.pendingClear = true;
			pendingClears.add(tex);
		}
	}

	void flushPendingClear(WebGpuTexture tex) {
		if (!tex.pendingClear) {
			return;
		}
		tex.pendingClear = false;
		if (tex.isClosed()) {
			return;
		}
		tex.lastUsedFrame = frameIndex;
		if (tex.pendingClearIsDepth) {
			WebGpuNatives.clearDepth(tex.handle, tex.clearDepth);
		} else {
			WebGpuNatives.clearColor(tex.handle, tex.clearR, tex.clearG, tex.clearB, tex.clearA);
		}
		copiesThisFrame++;
	}

	void flushPendingClears() {
		int n = pendingClears.size();
		if (n == 0) {
			return;
		}
		for (int i = 0; i < n; i++) {
			WebGpuTexture t = pendingClears.get(i);
			if (!t.pendingClear || t.isClosed()) {
				t.pendingClear = false;
				continue;
			}
			if (!t.pendingClearIsDepth) {
				WebGpuTexture pairedDepth = null;
				for (int j = i + 1; j < n; j++) {
					WebGpuTexture cand = pendingClears.get(j);
					if (cand.pendingClear && cand.pendingClearIsDepth && !cand.isClosed()
						&& cand.getMipLevels() == t.getMipLevels()
						&& cand.getWidth(0) == t.getWidth(0)
						&& cand.getHeight(0) == t.getHeight(0)) {
						pairedDepth = cand;
						break;
					}
				}
				t.pendingClear = false;
				t.lastUsedFrame = frameIndex;
				if (pairedDepth != null) {
					pairedDepth.pendingClear = false;
					pairedDepth.lastUsedFrame = frameIndex;
					WebGpuNatives.clearColorAndDepth(t.handle, t.clearR, t.clearG, t.clearB, t.clearA, pairedDepth.handle, pairedDepth.clearDepth);
				} else {
					WebGpuNatives.clearColor(t.handle, t.clearR, t.clearG, t.clearB, t.clearA);
				}
				copiesThisFrame++;
			} else {
				WebGpuTexture pairedColor = null;
				for (int j = i + 1; j < n; j++) {
					WebGpuTexture cand = pendingClears.get(j);
					if (cand.pendingClear && !cand.pendingClearIsDepth && !cand.isClosed()
						&& cand.getMipLevels() == t.getMipLevels()
						&& cand.getWidth(0) == t.getWidth(0)
						&& cand.getHeight(0) == t.getHeight(0)) {
						pairedColor = cand;
						break;
					}
				}
				t.pendingClear = false;
				t.lastUsedFrame = frameIndex;
				if (pairedColor != null) {
					pairedColor.pendingClear = false;
					pairedColor.lastUsedFrame = frameIndex;
					WebGpuNatives.clearColorAndDepth(pairedColor.handle, pairedColor.clearR, pairedColor.clearG, pairedColor.clearB, pairedColor.clearA, t.handle, t.clearDepth);
				} else {
					WebGpuNatives.clearDepth(t.handle, t.clearDepth);
				}
				copiesThisFrame++;
			}
		}
		pendingClears.clear();
	}

	void stagedWrite(WebGpuBuffer buf, int offset, byte[] bytes, int off, int len) {
		WebGpuBuffer blk = transientMemory.allocScratch(len, 4);
		int dstOff = transientMemory.lastOffset;
		if (blk.cpu != 0) {
			WebGpuDevice.copyBytesInFast(bytes, off, blk.cpu + dstOff, len);
		} else {
			System.arraycopy(bytes, off, blk.shadow, dstOff, len);
		}
		WebGpuNatives.copyBuffer(blk.handle, dstOff, buf.handle, offset, len);
		buf.stagedFrame = frameIndex;
		copiesThisFrame++;
	}

	void stagedWriteLinear(WebGpuBuffer buf, int offset, long addr, int len) {
		WebGpuBuffer blk = transientMemory.allocScratch(len, 4);
		int dstOff = transientMemory.lastOffset;
		long dst = blk.cpu + dstOff;
		MemoryUtil.memCopy(addr, dst, len);
		WebGpuNatives.copyBuffer(blk.handle, dstOff, buf.handle, offset, len);
		buf.stagedFrame = frameIndex;
		copiesThisFrame++;
	}

	void stageUniformSlice(WebGpuBuffer src, int off, int len, int alignment) {
		int padded = Math.max(16, (len + 15) & ~15);
		WebGpuBuffer dst = transientMemory.allocScratch(padded, alignment);
		int dstOff = transientMemory.lastOffset;
		if (dst.cpu != 0) {
			if (src.cpu != 0) {
				MemoryUtil.memCopy(src.cpu + off, dst.cpu + dstOff, len);
			} else {
				WebGpuDevice.copyBytesInFast(src.shadow, off, dst.cpu + dstOff, len);
			}
			if (padded > len) {
				MemoryUtil.memSet(dst.cpu + dstOff + len, 0, padded - len);
			}
		} else {
			if (src.cpu != 0) {
				MemoryUtil.copyOut(src.cpu + off, dst.shadow, dstOff, len);
			} else {
				System.arraycopy(src.shadow, off, dst.shadow, dstOff, len);
			}
			if (padded > len) {
				java.util.Arrays.fill(dst.shadow, dstOff + len, dstOff + padded, (byte) 0);
			}
		}
		this.lastStagedBlock = dst;
		this.lastStagedOffset = dstOff;
	}

	@Override
	public void submit() {
		flushPendingClears();
		flushDirtyBuffers();
		transientMemory.flushPending();
		WebGpuNatives.submit();
		transientMemory.rotate();
		lastStagedBlock = null;
		drawsThisFrame = 0;
		copiesThisFrame = 0;
		frameIndex++;
	}

	@Override
	public TransientMemory transientMemory() {
		return transientMemory;
	}

	void beginSubpass(WebGpuRenderPass rp, int subpassIndex) {
		rp.finishDeferredClearIfUntouched();
		rp.flush();
		WebGpuNatives.passEnd();
		RenderPassLayout.Subpass sub = rp.passLayout.subpass(subpassIndex);
		ByteList colorIndices = sub.colorAttachments();
		int colorCount = colorIndices.size();
		String[] formats;
		if (colorCount < colorFormatsByLen.length) {
			formats = colorFormatsByLen[colorCount];
			if (formats == null) {
				formats = new String[colorCount];
				colorFormatsByLen[colorCount] = formats;
			}
		} else {
			formats = new String[colorCount];
		}
		int attCount = passAttachments.size();
		WebGpuNatives.passBegin();
		for (int i = 0; i < colorCount; i++) {
			int ai = colorIndices.getByte(i);
			if (ai == RenderPassLayout.ATTACHMENT_UNUSED || ai < 0 || ai >= attCount) {
				formats[i] = null;
				WebGpuNatives.passColorNull();
				continue;
			}
			WebGpuTextureView view = passAttachments.get(ai);
			view.tex.lastUsedFrame = frameIndex;
			formats[i] = view.tex.wgpuFormat;
			WebGpuNatives.passColor(view.attachmentHandle(), view.tex.handle, false, 0, 0, 0, 0);
		}
		String depthFormat = null;
		int depthIdx = sub.depthStencilAttachment();
		if (depthIdx != RenderPassLayout.ATTACHMENT_UNUSED && depthIdx >= 0 && depthIdx < attCount) {
			WebGpuTextureView view = passAttachments.get(depthIdx);
			view.tex.lastUsedFrame = frameIndex;
			depthFormat = view.tex.wgpuFormat;
			WebGpuNatives.passDepth(view.attachmentHandle(), false, 0f);
		}
		JSObject passHandle = WebGpuNatives.passStart(rp.passLabel + "#" + subpassIndex, depthFormat);
		rp.onSubpassStarted(passHandle, depthFormat, formats, colorCount);
	}

	@Override
	public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
		RenderPassLayout layout = descriptor.layout();
		List<RenderPassDescriptor.Attachment> attachments = descriptor.attachments();
		int attCount = attachments.size();
		passAttachments.clear();
		for (int i = 0; i < attCount; i++) {
			passAttachments.add((WebGpuTextureView) attachments.get(i).textureView());
		}
		RenderPassLayout.Subpass sub0 = layout.subpass(0);
		ByteList colorIndices = sub0.colorAttachments();
		int colorCount = colorIndices.size();
		int depthAttIdx = sub0.depthStencilAttachment();
		String[] formats;
		if (colorCount < colorFormatsByLen.length) {
			formats = colorFormatsByLen[colorCount];
			if (formats == null) {
				formats = new String[colorCount];
				colorFormatsByLen[colorCount] = formats;
			}
		} else {
			formats = new String[colorCount];
		}
		WebGpuTextureView[] colorViews = colorCount <= subpassColorViews.length ? subpassColorViews : new WebGpuTextureView[colorCount];
		boolean[] colorClear = colorCount <= passColorClear.length ? passColorClear : new boolean[colorCount];
		float[] colorR = colorCount <= passColorR.length ? passColorR : new float[colorCount];
		float[] colorG = colorCount <= passColorG.length ? passColorG : new float[colorCount];
		float[] colorB = colorCount <= passColorB.length ? passColorB : new float[colorCount];
		float[] colorA = colorCount <= passColorA.length ? passColorA : new float[colorCount];
		int width = 0;
		int height = 0;
		if (attCount > 0) {
			WebGpuTextureView first = passAttachments.get(0);
			width = first.getWidth(0);
			height = first.getHeight(0);
		}
		long sub0Mask = 0L;
		for (int i = 0; i < colorCount; i++) {
			int ai = colorIndices.getByte(i);
			if (ai >= 0 && ai < attCount && ai < 64) {
				sub0Mask |= 1L << ai;
			}
		}
		if (depthAttIdx >= 0 && depthAttIdx < attCount && depthAttIdx < 64) {
			sub0Mask |= 1L << depthAttIdx;
		}
		// Clear any attachment not bound in subpass 0 up front (only relevant for multi-subpass passes).
		for (int j = 0; j < attCount; j++) {
			if (j < 64 && (sub0Mask & (1L << j)) != 0L) {
				continue;
			}
			RenderPassDescriptor.Attachment a = attachments.get(j);
			WebGpuTextureView view = passAttachments.get(j);
			WebGpuTexture tex = view.tex;
			tex.lastUsedFrame = frameIndex;
			RenderPassDescriptor.Attachment.ClearValue cv = a.clearValue();
			if (cv != null) {
				tex.pendingClear = false;
				GpuFormat fmt = tex.getFormat();
				if (fmt.hasColorAspect()) {
					Vector4fc c = cv.color();
					WebGpuNatives.clearColor(tex.handle, c.x(), c.y(), c.z(), c.w());
					copiesThisFrame++;
				} else {
					if (fmt.hasDepthAspect()) {
						WebGpuNatives.clearDepth(tex.handle, cv.depth());
						copiesThisFrame++;
					}
					if (fmt.hasStencilAspect()) {
						WebGpuNatives.clearStencil(tex.handle, cv.stencil() & 0xFF);
						copiesThisFrame++;
					}
				}
			}
		}
		boolean deferPhysical = WebGpuPackBridge.hasActiveWorldHook() && layout.subpasses().size() == 1;
		for (int i = 0; i < colorCount; i++) {
			int ai = colorIndices.getByte(i);
			if (ai == RenderPassLayout.ATTACHMENT_UNUSED || ai < 0 || ai >= attCount) {
				formats[i] = null;
				colorViews[i] = null;
				colorClear[i] = false;
				continue;
			}
			RenderPassDescriptor.Attachment a = attachments.get(ai);
			WebGpuTextureView view = passAttachments.get(ai);
			WebGpuTexture tex = view.tex;
			tex.lastUsedFrame = frameIndex;
			formats[i] = tex.wgpuFormat;
			colorViews[i] = view;
			if (width == 0) {
				width = view.getWidth(0);
				height = view.getHeight(0);
			}
			RenderPassDescriptor.Attachment.ClearValue cv = a.clearValue();
			if (cv != null) {
				Vector4fc c = cv.color();
				colorClear[i] = true;
				colorR[i] = c.x();
				colorG[i] = c.y();
				colorB[i] = c.z();
				colorA[i] = c.w();
				tex.pendingClear = false;
			} else if (!deferPhysical && tex.pendingClear && !tex.pendingClearIsDepth && view.baseMipLevel() == 0) {
				colorClear[i] = true;
				colorR[i] = tex.clearR;
				colorG[i] = tex.clearG;
				colorB[i] = tex.clearB;
				colorA[i] = tex.clearA;
				tex.pendingClear = false;
			} else {
				colorClear[i] = false;
			}
		}
		String depthFormat = null;
		boolean depthClear = false;
		float depthClearVal = 0f;
		boolean stencilClear = false;
		int stencilClearVal = 0;
		WebGpuTextureView depthView = null;
		if (depthAttIdx != RenderPassLayout.ATTACHMENT_UNUSED && depthAttIdx >= 0 && depthAttIdx < attCount) {
			RenderPassDescriptor.Attachment a = attachments.get(depthAttIdx);
			depthView = passAttachments.get(depthAttIdx);
			WebGpuTexture tex = depthView.tex;
			tex.lastUsedFrame = frameIndex;
			depthFormat = tex.wgpuFormat;
			if (width == 0) {
				width = depthView.getWidth(0);
				height = depthView.getHeight(0);
			}
			RenderPassDescriptor.Attachment.ClearValue cv = a.clearValue();
			if (cv != null) {
				GpuFormat fmt = tex.getFormat();
				if (fmt.hasDepthAspect()) {
					depthClear = true;
					depthClearVal = cv.depth();
				}
				if (fmt.hasStencilAspect()) {
					stencilClear = true;
					stencilClearVal = cv.stencil() & 0xFF;
				}
				tex.pendingClear = false;
			} else if (!deferPhysical && tex.pendingClear && tex.pendingClearIsDepth && depthView.baseMipLevel() == 0) {
				depthClear = true;
				depthClearVal = tex.clearDepth;
				tex.pendingClear = false;
			}
		}
		// Flush any pending clears on textures NOT attached to this pass so they are cleared before being sampled.
		flushPendingClears();
		passOpen = true;
		String label = descriptor.label() == null ? "pass" : descriptor.label().get();
		if (deferPhysical) {
			reusablePass.reset(null, layout, depthFormat, formats, colorCount, width, height);
			reusablePass.passLabel = label;
			reusablePass.setDeferredInitial(label, colorViews, colorClear, colorR, colorG, colorB, colorA, colorCount, depthView, depthFormat, depthClear, depthClearVal, stencilClear, stencilClearVal);
		} else {
			WebGpuNatives.passBegin();
			for (int i = 0; i < colorCount; i++) {
				WebGpuTextureView view = colorViews[i];
				if (view == null) {
					WebGpuNatives.passColorNull();
					continue;
				}
				if (colorClear[i]) {
					WebGpuNatives.passColor(view.attachmentHandle(), view.tex.handle, true, colorR[i], colorG[i], colorB[i], colorA[i]);
				} else {
					WebGpuNatives.passColor(view.attachmentHandle(), view.tex.handle, false, 0, 0, 0, 0);
				}
			}
			if (depthView != null) {
				WebGpuTextureView view = depthView;
				WebGpuNatives.passDepth(view.attachmentHandle(), depthClear, depthClearVal);
				if (stencilClear) {
					WebGpuNatives.passStencil(true, stencilClearVal);
				}
			}
			JSObject passHandle = WebGpuNatives.passStart(label, depthFormat);
			reusablePass.reset(passHandle, layout, depthFormat, formats, colorCount, width, height);
			reusablePass.passLabel = label;
		}
		if (colorViews == subpassColorViews) {
			java.util.Arrays.fill(subpassColorViews, 0, colorCount, null);
		}
		current = reusablePass;
		RenderPass.RenderArea area = descriptor.renderArea();
		if (area != null) {
			current.setDefaultScissor(area.x(), area.y(), area.width(), area.height());
		}
		return current;
	}

	@Override
	public void submitRenderPass() {
		passOpen = false;
		passAttachments.clear();
		if (current != null) {
			current.flush();
			WebGpuPackBridge.WorldHook hook = WebGpuPackBridge.worldHook;
			if (hook != null) {
				hook.onPassClosing(current);
			}
			current.finishDeferredClearIfUntouched();
			current.release();
		}
		WebGpuNatives.passEnd();
		current = null;
		if (WebGpuNatives.shouldIsolatePasses()) {
			flushDirtyBuffers();
			transientMemory.flushPending();
			WebGpuNatives.flushEncoder();
		}
	}

	@Override
	public void clearColorTexture(GpuTexture colorTexture, Vector4fc clearColor) {
		if (colorTexture instanceof WebGpuTexture tex && !tex.isClosed()) {
			if (!passOpen && tex.getMipLevels() == 1 && tex.getDepthOrLayers() == 1) {
				deferColorClear(tex, clearColor);
				return;
			}
			tex.pendingClear = false;
			tex.lastUsedFrame = frameIndex;
			WebGpuNatives.clearColor(tex.handle, clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w());
			copiesThisFrame++;
		}
	}

	@Override
	public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth) {
		if (colorTexture.isClosed() || depthTexture.isClosed()) {
			return;
		}
		if (!passOpen && colorTexture instanceof WebGpuTexture color && depthTexture instanceof WebGpuTexture depth
			&& color.getMipLevels() == 1 && color.getDepthOrLayers() == 1
			&& depth.getMipLevels() == 1 && depth.getDepthOrLayers() == 1) {
			deferColorClear(color, clearColor);
			deferDepthClear(depth, (float) clearDepth);
			return;
		}
		if (colorTexture instanceof WebGpuTexture color && depthTexture instanceof WebGpuTexture depth
			&& color.getMipLevels() == depth.getMipLevels()
			&& color.getWidth(0) == depth.getWidth(0)
			&& color.getHeight(0) == depth.getHeight(0)) {
			color.pendingClear = false;
			depth.pendingClear = false;
			color.lastUsedFrame = frameIndex;
			depth.lastUsedFrame = frameIndex;
			WebGpuNatives.clearColorAndDepth(color.handle, clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w(), depth.handle, (float) clearDepth);
			copiesThisFrame++;
		} else {
			clearColorTexture(colorTexture, clearColor);
			clearDepthTexture(depthTexture, clearDepth);
		}
	}

	public void clearColorAndDepthTextures(
		GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth, int regionX, int regionY, int regionWidth, int regionHeight,
		int mipLevel
	) {
		if (colorTexture.isClosed() || depthTexture.isClosed()) {
			return;
		}
		if (colorTexture instanceof WebGpuTexture tex && depthTexture instanceof WebGpuTexture depth) {
			if (mipLevel == 0 && regionX == 0 && regionY == 0
					&& tex.getMipLevels() == 1 && depth.getMipLevels() == 1
					&& tex.getDepthOrLayers() == 1 && depth.getDepthOrLayers() == 1
					&& regionWidth == tex.getWidth(0) && regionHeight == tex.getHeight(0)
					&& regionWidth == depth.getWidth(0) && regionHeight == depth.getHeight(0)) {
				clearColorAndDepthTextures(tex, clearColor, depth, clearDepth);
				return;
			}
			flushPendingClear(tex);
			flushPendingClear(depth);
			tex.lastUsedFrame = frameIndex;
			depth.lastUsedFrame = frameIndex;
			WebGpuNatives.clearRegion(tex.handle, depth.handle, clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w(), (float) clearDepth,
				regionX, regionY, regionWidth, regionHeight, mipLevel);
			copiesThisFrame++;
		} else {
			clearColorAndDepthTextures(colorTexture, clearColor, depthTexture, clearDepth);
		}
	}

	@Override
	public void clearDepthTexture(GpuTexture depthTexture, double clearDepth) {
		if (depthTexture instanceof WebGpuTexture tex && !tex.isClosed()) {
			if (!passOpen && tex.getMipLevels() == 1 && tex.getDepthOrLayers() == 1) {
				deferDepthClear(tex, (float) clearDepth);
				return;
			}
			tex.pendingClear = false;
			tex.lastUsedFrame = frameIndex;
			WebGpuNatives.clearDepth(tex.handle, (float) clearDepth);
			copiesThisFrame++;
		}
	}

	@Override
	public void clearStencilTexture(GpuTexture stencilTexture, byte clearStencil) {
		if (stencilTexture instanceof WebGpuTexture tex && !tex.isClosed()) {
			flushPendingClear(tex);
			tex.lastUsedFrame = frameIndex;
			WebGpuNatives.clearStencil(tex.handle, clearStencil & 0xFF);
			copiesThisFrame++;
		}
	}

	@Override
	public void writeToBuffer(GpuBufferSlice destination, ByteBuffer data) {
		if (destination.buffer() instanceof WebGpuBuffer buf) {
			WebGpuDevice.write(buf, (int) destination.offset(), data);
		}
	}

	@Override
	public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
		if (!(source.buffer() instanceof WebGpuBuffer src) || !(target.buffer() instanceof WebGpuBuffer dst)) {
			return;
		}
		int len = (int) source.length();
		int so = (int) source.offset();
		int to = (int) target.offset();
		if (len <= 0) {
			return;
		}
		dst.writeGen++;
		if (src.cpu != 0) {
			if (dst.handle == null) {
				if (dst.cpu != 0) {
					MemoryUtil.memCopy(src.cpu + so, dst.cpu + to, len);
				} else if (dst.shadow != null) {
					MemoryUtil.copyOut(src.cpu + so, dst.shadow, to, len);
				}
				return;
			}
			if (src.handle == null || passOpen || (so & 3) != 0 || (to & 3) != 0 || (len & 3) != 0) {
				WebGpuDevice.uploadLinear(dst, to, src.cpu + so, len);
			} else {
				if (src.coalesceWrites && src.isDirty()) {
					src.flushDirtyNow();
				}
				if (dst.coalesceWrites && dst.isDirty()) {
					dst.flushDirtyNow();
				}
				if (dst.cpu != 0) {
					MemoryUtil.memCopy(src.cpu + so, dst.cpu + to, len);
				} else if (dst.shadow != null) {
					MemoryUtil.copyOut(src.cpu + so, dst.shadow, to, len);
				}
				src.lastReadFrame = frameIndex;
				dst.lastReadFrame = frameIndex;
				dst.stagedFrame = frameIndex;
				WebGpuNatives.copyBuffer(src.handle, so, dst.handle, to, len);
				copiesThisFrame++;
			}
			return;
		}
		if (src.shadow != null) {
			WebGpuDevice.upload(dst, to, src.shadow, so, len);
			return;
		}
		if (dst.mirrored()) {
			// Every valid COPY_SRC has an authoritative mirror before its initial upload.
			throw new IllegalStateException("Cannot copy an unmirrored source into a CPU-visible buffer");
		}
		if (src.handle != null && dst.handle != null && (so & 3) == 0 && (to & 3) == 0 && (len & 3) == 0) {
			if (src.coalesceWrites && src.isDirty()) {
				src.flushDirtyNow();
			}
			if (dst.coalesceWrites && dst.isDirty()) {
				dst.flushDirtyNow();
			}
			src.lastReadFrame = frameIndex;
			dst.lastReadFrame = frameIndex;
			dst.stagedFrame = frameIndex;
			WebGpuNatives.copyBuffer(src.handle, so, dst.handle, to, len);
			copiesThisFrame++;
		} else {
			WebGpuDevice.warnOnce("unaligned copyToBuffer skipped (offset " + so + "/" + to + ", len " + len + ")");
		}
	}

	@Override
	public void writeToTexture(GpuTexture destination, ByteBuffer source, int mipLevel, int depthOrLayer, int destX, int destY, int width, int height) {
		if (destination instanceof WebGpuTexture tex && width > 0 && height > 0) {
			flushPendingClear(tex);
			if (tex.lastUsedFrame == frameIndex && !passOpen) {
				stageWriteTexture(tex, source, mipLevel, depthOrLayer, destX, destY, width, height);
				return;
			}
			WebGpuDevice.writeTex(tex, source, mipLevel, depthOrLayer, destX, destY, width, height);
		}
	}

	private void stageWriteTexture(WebGpuTexture tex, ByteBuffer source, int mip, int layer, int x, int y, int w, int h) {
		int bpp = Math.max(1, tex.getFormat().blockSize());
		int rowBytes = w * bpp;
		int paddedRow = (rowBytes + 255) & ~255;
		int totalBytes = paddedRow * h;
		WebGpuBuffer dst = transientMemory.allocScratch(totalBytes, Math.max(16, bpp));
		int dstOff = transientMemory.lastOffset;
		long srcAddr = source.hasArray() ? -1L : MemoryUtil.memLinearAddress(source);
		if (srcAddr >= 0) {
			if (dst.cpu != 0) {
				long dstBase = dst.cpu + dstOff;
				if (rowBytes == paddedRow) {
					MemoryUtil.memCopy(srcAddr, dstBase, totalBytes);
				} else {
					for (int row = 0; row < h; row++) {
						MemoryUtil.memCopy(srcAddr + (long) row * rowBytes, dstBase + (long) row * paddedRow, rowBytes);
					}
				}
			} else {
				for (int row = 0; row < h; row++) {
					MemoryUtil.copyOut(srcAddr + (long) row * rowBytes, dst.shadow, dstOff + row * paddedRow, rowBytes);
				}
			}
		} else {
			byte[] arr;
			int arrOff;
			if (source.hasArray()) {
				arr = source.array();
				arrOff = source.arrayOffset() + source.position();
			} else {
				arr = new byte[rowBytes * h];
				source.duplicate().get(arr);
				arrOff = 0;
			}
			if (dst.cpu != 0) {
				long dstBase = dst.cpu + dstOff;
				if (rowBytes == paddedRow) {
					WebGpuDevice.copyBytesInFast(arr, arrOff, dstBase, totalBytes);
				} else {
					for (int row = 0; row < h; row++) {
						WebGpuDevice.copyBytesInFast(arr, arrOff + row * rowBytes, dstBase + (long) row * paddedRow, rowBytes);
					}
				}
			} else {
				if (rowBytes == paddedRow) {
					System.arraycopy(arr, arrOff, dst.shadow, dstOff, totalBytes);
				} else {
					for (int row = 0; row < h; row++) {
						System.arraycopy(arr, arrOff + row * rowBytes, dst.shadow, dstOff + row * paddedRow, rowBytes);
					}
				}
			}
		}
		tex.lastUsedFrame = frameIndex;
		WebGpuNatives.copyBufferToTexture(dst.handle, dstOff, paddedRow, h, tex.handle, mip, x, y, layer, w, h);
		copiesThisFrame++;
	}

	private void stageCopyBufferToTexture(
		WebGpuBuffer src, int base, int sourceX, int sourceY, int sourceWidth, WebGpuTexture tex, int destinationX, int destinationY,
		int copyWidth, int copyHeight, int mipLevel, int arrayLayer, int bpp
	) {
		int rowBytes = copyWidth * bpp;
		int paddedRow = (rowBytes + 255) & ~255;
		int totalBytes = paddedRow * copyHeight;
		WebGpuBuffer dst = transientMemory.allocScratch(totalBytes, Math.max(16, bpp));
		int dstOff = transientMemory.lastOffset;
		int srcStride = sourceWidth * bpp;
		if (src.cpu != 0) {
			long srcBase = src.cpu + base + ((long) sourceY * sourceWidth + sourceX) * bpp;
			if (dst.cpu != 0) {
				long dstBase = dst.cpu + dstOff;
				if (sourceX == 0 && srcStride == paddedRow && srcStride == rowBytes) {
					MemoryUtil.memCopy(srcBase, dstBase, totalBytes);
				} else {
					for (int row = 0; row < copyHeight; row++) {
						MemoryUtil.memCopy(srcBase + (long) row * srcStride, dstBase + (long) row * paddedRow, rowBytes);
					}
				}
			} else {
				for (int row = 0; row < copyHeight; row++) {
					MemoryUtil.copyOut(srcBase + (long) row * srcStride, dst.shadow, dstOff + row * paddedRow, rowBytes);
				}
			}
		} else {
			int srcBase = base + (sourceY * sourceWidth + sourceX) * bpp;
			if (dst.cpu != 0) {
				long dstBase = dst.cpu + dstOff;
				if (sourceX == 0 && srcStride == paddedRow && srcStride == rowBytes) {
					WebGpuDevice.copyBytesInFast(src.shadow, srcBase, dstBase, totalBytes);
				} else {
					for (int row = 0; row < copyHeight; row++) {
						WebGpuDevice.copyBytesInFast(src.shadow, srcBase + row * srcStride, dstBase + (long) row * paddedRow, rowBytes);
					}
				}
			} else {
				if (sourceX == 0 && srcStride == paddedRow && srcStride == rowBytes) {
					System.arraycopy(src.shadow, srcBase, dst.shadow, dstOff, totalBytes);
				} else {
					for (int row = 0; row < copyHeight; row++) {
						System.arraycopy(src.shadow, srcBase + row * srcStride, dst.shadow, dstOff + row * paddedRow, rowBytes);
					}
				}
			}
		}
		tex.lastUsedFrame = frameIndex;
		WebGpuNatives.copyBufferToTexture(dst.handle, dstOff, paddedRow, copyHeight, tex.handle, mipLevel, destinationX, destinationY, arrayLayer, copyWidth, copyHeight);
		copiesThisFrame++;
	}

	@Override
	public void copyBufferToTexture(
		GpuBufferSlice source,
		int sourceX,
		int sourceY,
		int sourceWidth,
		int sourceHeight,
		GpuTexture destination,
		int destinationX,
		int destinationY,
		int copyWidth,
		int copyHeight,
		int mipLevel,
		int arrayLayer
	) {
		if (!(source.buffer() instanceof WebGpuBuffer src) || !(destination instanceof WebGpuTexture tex) || copyWidth <= 0 || copyHeight <= 0) {
			return;
		}
		flushPendingClear(tex);
		int bpp = Math.max(1, tex.getFormat().blockSize());
		int base = (int) source.offset();
		if (tex.lastUsedFrame == frameIndex && !passOpen) {
			if (src.cpu != 0 || src.shadow != null) {
				stageCopyBufferToTexture(src, base, sourceX, sourceY, sourceWidth, tex, destinationX, destinationY, copyWidth, copyHeight, mipLevel, arrayLayer, bpp);
				return;
			}
			int srcStride = sourceWidth * bpp;
			if (src.handle != null && sourceX == 0 && (srcStride & 255) == 0) {
				int off = base + sourceY * srcStride;
				if ((off % bpp) == 0) {
					src.lastReadFrame = frameIndex;
					tex.lastUsedFrame = frameIndex;
					WebGpuNatives.copyBufferToTexture(src.handle, off, srcStride, copyHeight, tex.handle, mipLevel, destinationX, destinationY, arrayLayer, copyWidth, copyHeight);
					copiesThisFrame++;
					return;
				}
			}
			WebGpuDevice.warnOnce("copyBufferToTexture from a buffer without a shadow (" + tex.getLabel() + ") skipped");
			return;
		}
		if (src.cpu != 0) {
			long addr = src.cpu + base + ((long) sourceY * sourceWidth + sourceX) * bpp;
			WebGpuNatives.writeTextureMem(tex.handle, mipLevel, destinationX, destinationY, arrayLayer, copyWidth, copyHeight, (int) addr, sourceWidth * bpp);
			return;
		}
		if (src.shadow == null) {
			int srcStride = sourceWidth * bpp;
			if (src.handle != null && !passOpen && sourceX == 0 && (srcStride & 255) == 0) {
				int off = base + sourceY * srcStride;
				if ((off % bpp) == 0) {
					src.lastReadFrame = frameIndex;
					tex.lastUsedFrame = frameIndex;
					WebGpuNatives.copyBufferToTexture(src.handle, off, srcStride, copyHeight, tex.handle, mipLevel, destinationX, destinationY, arrayLayer, copyWidth, copyHeight);
					copiesThisFrame++;
					return;
				}
			}
			WebGpuDevice.warnOnce("copyBufferToTexture from a buffer without a shadow (" + tex.getLabel() + ") skipped");
			return;
		}
		if (sourceX == 0 && sourceWidth == copyWidth) {
			int start = base + sourceY * sourceWidth * bpp;
			ByteBuffer view = ByteBuffer.wrap(src.shadow, start, copyWidth * copyHeight * bpp).slice();
			WebGpuDevice.writeTex(tex, view, mipLevel, arrayLayer, destinationX, destinationY, copyWidth, copyHeight);
			return;
		}
		byte[] packed = new byte[copyWidth * copyHeight * bpp];
		int rowBytes = copyWidth * bpp;
		for (int r = 0; r < copyHeight; r++) {
			int from = base + ((sourceY + r) * sourceWidth + sourceX) * bpp;
			System.arraycopy(src.shadow, from, packed, r * rowBytes, rowBytes);
		}
		WebGpuDevice.writeTex(tex, ByteBuffer.wrap(packed), mipLevel, arrayLayer, destinationX, destinationY, copyWidth, copyHeight);
	}

	@Override
	public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset, int mipLevel, int x, int y, int width, int height) {
		if (!(source instanceof WebGpuTexture tex) || !(destination instanceof WebGpuBuffer dst)) {
			return;
		}
		flushPendingClear(tex);
		tex.lastUsedFrame = frameIndex;
		copiesThisFrame++;
		int bpp = Math.max(1, tex.getFormat().blockSize());
		int off = (int) offset;
		WebGpuNatives.readTexture(tex.handle, mipLevel, x, y, width, height, bpp, data -> {
			if (MemoryUtil.LINEAR) {
				int n = Math.min(data.getLength(), (int) dst.size() - off);
				if (n > 0) {
					WebGpuNatives.copyToMem((int) (dst.mirror() + off), data, n);
				}
				return;
			}
			byte[] shadow = dst.shadow();
			int n = Math.min(data.getLength(), shadow.length - off);
			for (int i = 0; i < n; i++) {
				shadow[off + i] = data.get(i);
			}
		});
	}

	@Override
	public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel, int destX, int destY, int sourceX, int sourceY, int width, int height) {
		if (source instanceof WebGpuTexture src && destination instanceof WebGpuTexture dst) {
			flushPendingClear(src);
			flushPendingClear(dst);
			src.lastUsedFrame = frameIndex;
			dst.lastUsedFrame = frameIndex;
			WebGpuNatives.copyTexture(src.handle, mipLevel, sourceX, sourceY, dst.handle, mipLevel, destX, destY, width, height);
			copiesThisFrame++;
		}
	}

	@Override
	public GpuFence createFence() {
		return new WebGpuFence();
	}

	@Override
	public void writeTimestamp(GpuQueryPool pool, int index) {
	}

	WebGpuBuffer fanIndices(int vertices) {
		if (fanIndices == null || fanVertices < vertices) {
			int n = Math.max(vertices, Math.max(64, fanVertices * 2));
			ByteBuffer data = ByteBuffer.allocate((n - 2) * 3 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
			for (int i = 0; i < n - 2; i++) {
				data.putInt(0).putInt(i + 1).putInt(i + 2);
			}
			data.flip();
			if (fanIndices != null) {
				fanIndices.close();
			}
			fanIndices = (WebGpuBuffer) device.createBuffer(() -> "fan indices", GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, data);
			fanVertices = n;
		}
		return fanIndices;
	}

	void close() {
		dirtyBuffers.clear();
		pendingClears.clear();
		passAttachments.clear();
		java.util.Arrays.fill(subpassColorViews, null);
		if (fanIndices != null) {
			fanIndices.close();
			fanIndices = null;
			fanVertices = 0;
		}
		cmds.close();
		transientMemory.close();
		reusablePass.closeScratch();
		lastStagedBlock = null;
		current = null;
	}
}

final class CommandStream {
	private static final int CAPACITY = 16384;
	private long base = MemoryUtil.nmemAlloc(CAPACITY * 4L);
	private int n;

	void reserve(JSObject pass, int ints) {
		if (n + ints > CAPACITY) {
			flush(pass);
		}
	}

	void put(int v) {
		MemoryUtil.memPutInt(base + ((long) n << 2), v);
		n++;
	}

	void flush(JSObject pass) {
		if (n > 0) {
			WebGpuNatives.replay(pass, (int) base, n);
			n = 0;
		}
	}

	void reset() {
		n = 0;
	}

	void close() {
		n = 0;
		if (base != 0L) {
			MemoryUtil.nmemFree(base);
			base = 0L;
		}
	}
}

final class WebGpuTransientMemory implements TransientMemory {
	private static final int BLOCK = 4 << 20;
	private static final int LOW_END_BLOCK = 1 << 20;
	private static final int RING_SLOTS = 3;
	private static final int IDLE_FRAMES = 600;
	private static final int LOW_END_IDLE_FRAMES = 240;

	private static final class Slot {
		final List<WebGpuBuffer> blocks = new ArrayList<>();
		private int[] offsets = new int[8];
		private int[] flushedOffsets = new int[8];
		private int[] lastUsed = new int[8];
	}

	private final WebGpuDevice device;
	private final int blockSize;
	private final int idleFrames;
	private final Slot[] slots = new Slot[] { new Slot(), new Slot(), new Slot() };
	private int frameSlot;
	private int frame;
	int lastOffset;
	private int lastSlot;
	private int lastBlockIndex;

	private static final int MAPPED_CLOSE_POOL_SIZE = 4;
	private final MappedClose[] closePool = new MappedClose[MAPPED_CLOSE_POOL_SIZE];

	private final class MappedClose implements Runnable {
		private WebGpuBuffer block;
		private int offset;
		private int len;
		private int slotIndex;
		private int blockIndex;
		private boolean inUse;

		MappedClose(WebGpuBuffer block, int offset, int len, int slotIndex, int blockIndex, boolean pooled) {
			this.block = block;
			this.offset = offset;
			this.len = len;
			this.slotIndex = slotIndex;
			this.blockIndex = blockIndex;
			this.inUse = pooled;
		}

		void reset(WebGpuBuffer block, int offset, int len, int slotIndex, int blockIndex) {
			this.block = block;
			this.offset = offset;
			this.len = len;
			this.slotIndex = slotIndex;
			this.blockIndex = blockIndex;
			this.inUse = true;
		}

		@Override
		public void run() {
			WebGpuBuffer blk = this.block;
			int off = this.offset;
			int l = this.len;
			int sIdx = this.slotIndex;
			int bIdx = this.blockIndex;
			this.block = null;
			this.inUse = false;
			if (blk != null) {
				Slot s = slots[sIdx];
				if (bIdx < s.blocks.size() && s.blocks.get(bIdx) == blk && off < s.flushedOffsets[bIdx]) {
					flushRange(blk, off, align(l, 4));
				}
			}
		}
	}

	private MappedClose acquireMappedClose(WebGpuBuffer block, int offset, int len, int slotIndex, int blockIndex) {
		for (int i = 0; i < MAPPED_CLOSE_POOL_SIZE; i++) {
			MappedClose c = closePool[i];
			if (c == null) {
				c = new MappedClose(block, offset, len, slotIndex, blockIndex, true);
				closePool[i] = c;
				return c;
			}
			if (!c.inUse) {
				c.reset(block, offset, len, slotIndex, blockIndex);
				return c;
			}
		}
		return new MappedClose(block, offset, len, slotIndex, blockIndex, false);
	}

	WebGpuTransientMemory(WebGpuDevice device) {
		this.device = device;
		boolean lowEnd = WebGpuNatives.isLowEnd();
		this.blockSize = lowEnd ? LOW_END_BLOCK : BLOCK;
		this.idleFrames = lowEnd ? LOW_END_IDLE_FRAMES : IDLE_FRAMES;
	}

	void close() {
		for (Slot s : slots) {
			for (WebGpuBuffer b : s.blocks) {
				b.close();
				b.shadow = null;
				if (b.cpu != 0L) {
					MemoryUtil.nmemFree(b.cpu);
					b.cpu = 0L;
				}
				WebGpuNatives.destroy(b.handle);
			}
			s.blocks.clear();
			java.util.Arrays.fill(s.offsets, 0);
			java.util.Arrays.fill(s.flushedOffsets, 0);
			java.util.Arrays.fill(s.lastUsed, 0);
		}
	}

	void flushPending() {
		Slot s = slots[frameSlot];
		int count = s.blocks.size();
		for (int i = 0; i < count; i++) {
			int off = s.offsets[i];
			int flushed = s.flushedOffsets[i];
			if (off > flushed) {
				int start = flushed & ~3;
				int end = (off + 3) & ~3;
				int len = end - start;
				if (len > 0) {
					flushRange(s.blocks.get(i), start, len);
				}
				s.flushedOffsets[i] = end;
			}
		}
	}

	void rotate() {
		frame++;
		frameSlot = (frameSlot + 1) % RING_SLOTS;
		Slot s = slots[frameSlot];
		int count = s.blocks.size();
		for (int i = 0; i < count; i++) {
			s.offsets[i] = 0;
			s.flushedOffsets[i] = 0;
		}
		for (int i = count - 1; i >= 0; i--) {
			if ((i > 0 || s.blocks.get(0).size() > blockSize) && frame - s.lastUsed[i] > idleFrames) {
				WebGpuBuffer b = s.blocks.remove(i);
				int tail = s.blocks.size() - i;
				if (tail > 0) {
					System.arraycopy(s.offsets, i + 1, s.offsets, i, tail);
					System.arraycopy(s.flushedOffsets, i + 1, s.flushedOffsets, i, tail);
					System.arraycopy(s.lastUsed, i + 1, s.lastUsed, i, tail);
				}
				b.close();
				b.shadow = null;
				if (b.cpu != 0) {
					MemoryUtil.nmemFree(b.cpu);
					b.cpu = 0;
				}
				WebGpuNatives.destroy(b.handle);
				System.out.println("[26.3-web] transient block released: " + (b.size() >> 20) + " MB, " + s.blocks.size() + " left in slot " + frameSlot);
			}
		}
	}

	private static int align(int value, long alignment) {
		int a = (int) Math.max(4, alignment);
		return (a & (a - 1)) == 0 ? (value + a - 1) & ~(a - 1) : (value + a - 1) / a * a;
	}

	WebGpuBuffer allocScratch(long size, long alignment) {
		int need = align((int) Math.max(1, size), 4);
		Slot s = slots[frameSlot];
		int count = s.blocks.size();
		for (int i = 0; i < count; i++) {
			WebGpuBuffer b = s.blocks.get(i);
			int start = align(s.offsets[i], alignment);
			if (start + need <= b.size()) {
				s.offsets[i] = start + need;
				s.lastUsed[i] = frame;
				this.lastOffset = start;
				this.lastSlot = frameSlot;
				this.lastBlockIndex = i;
				return b;
			}
		}
		int cap = Math.max(blockSize, align(need, 256));
		JSObject handle = WebGpuNatives.createBuffer(
			cap,
			WebGpuNatives.BUF_COPY_DST | WebGpuNatives.BUF_COPY_SRC | WebGpuNatives.BUF_VERTEX | WebGpuNatives.BUF_INDEX | WebGpuNatives.BUF_UNIFORM | WebGpuNatives.BUF_STORAGE | WebGpuNatives.BUF_INDIRECT,
			"transient s" + frameSlot + "b" + count
		);
		int usage = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM
			| GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_MAP_WRITE;
		WebGpuBuffer block = new WebGpuBuffer(usage, cap, handle, false, MemoryUtil.LINEAR ? null : new byte[cap]);
		if (MemoryUtil.LINEAR) {
			block.cpu = MemoryUtil.nmemAlloc(cap);
		}
		if (count == s.offsets.length) {
			int nextLen = s.offsets.length * 2;
			s.offsets = java.util.Arrays.copyOf(s.offsets, nextLen);
			s.flushedOffsets = java.util.Arrays.copyOf(s.flushedOffsets, nextLen);
			s.lastUsed = java.util.Arrays.copyOf(s.lastUsed, nextLen);
		}
		s.blocks.add(block);
		s.offsets[count] = need;
		s.flushedOffsets[count] = 0;
		s.lastUsed[count] = frame;
		this.lastOffset = 0;
		this.lastSlot = frameSlot;
		this.lastBlockIndex = count;
		return block;
	}

	private static void flushRange(WebGpuBuffer block, int offset, int len) {
		if (block.cpu != 0) {
			WebGpuNatives.writeBufferMem(block.handle, offset, (int) (block.cpu + offset), len);
			return;
		}
		WebGpuNatives.writeBuffer(block.handle, offset, WebGpuDevice.toJs(block.shadow, offset, len));
	}

	private static ByteBuffer cpuView(WebGpuBuffer block, int off, int size) {
		if (block.cpu != 0) {
			return MemoryUtil.memByteBuffer(block.cpu + off, size);
		}
		return ByteBuffer.wrap(block.shadow, off, size).slice().order(java.nio.ByteOrder.LITTLE_ENDIAN);
	}

	private static void copyBufferIntoBlock(ByteBuffer b, WebGpuBuffer blk, int dstOff, int n) {
		if (n <= 0) {
			return;
		}
		long srcAddr = b.hasArray() ? -1L : MemoryUtil.memLinearAddress(b);
		if (srcAddr >= 0L) {
			if (blk.cpu != 0) {
				MemoryUtil.memCopy(srcAddr, blk.cpu + dstOff, n);
			} else {
				MemoryUtil.copyOut(srcAddr, blk.shadow, dstOff, n);
			}
			return;
		}
		if (b.hasArray()) {
			int arrOff = b.arrayOffset() + b.position();
			if (blk.cpu != 0) {
				WebGpuDevice.copyBytesInFast(b.array(), arrOff, blk.cpu + dstOff, n);
			} else {
				System.arraycopy(b.array(), arrOff, blk.shadow, dstOff, n);
			}
			return;
		}
		MemoryUtil.memCopy(b.duplicate(), cpuView(blk, dstOff, n));
	}

	@Override
	public ByteBuffer allocateCpu(long size, long alignment, long minimumAllocation, long elementSize) {
		return ByteBuffer.allocate((int) Math.max(size, 1)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
	}

	@Override
	public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, int usage, long minimumAllocation, long elementSize) {
		WebGpuBuffer blk = allocScratch(size, alignment);
		int off = lastOffset;
		int slotIdx = lastSlot;
		int blockIdx = lastBlockIndex;
		int len = (int) size;
		ByteBuffer view = cpuView(blk, off, len);
		return new GpuBufferSlice.MappedView(new GpuBufferSlice(blk, off, size), view, acquireMappedClose(blk, off, len, slotIdx, blockIdx));
	}

	@Override
	public GpuBufferSlice allocateGpu(long size, long alignment, int usage, long minimumAllocation, long elementSize) {
		WebGpuBuffer blk = allocScratch(size, alignment);
		return new GpuBufferSlice(blk, lastOffset, size);
	}

	@Override
	public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, int usage, long minimumAllocation, long elementSize) {
		return allocateStaging(size, alignment, usage, minimumAllocation, elementSize);
	}

	@Override
	public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment, int usage, long minimumAllocation, long elementSize) {
		return uploadGpu(data, alignment, usage, minimumAllocation, elementSize);
	}

	private GpuBufferSlice uploadGpuSingle(ByteBuffer b, long alignment) {
		int n = b.remaining();
		WebGpuBuffer blk = allocScratch(Math.max(n, 4), alignment);
		int baseOff = lastOffset;
		copyBufferIntoBlock(b, blk, baseOff, n);
		return new GpuBufferSlice(blk, baseOff, n);
	}

	@Override
	public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment, int usage, long minimumAllocation, long elementSize) {
		int count = data.size();
		if (count == 1) {
			return uploadGpuSingle(data.get(0), alignment);
		}
		int total = 0;
		for (int i = 0; i < count; i++) {
			total = align(total + data.get(i).remaining(), alignment);
		}
		WebGpuBuffer blk = allocScratch(Math.max(total, 4), alignment);
		int baseOff = lastOffset;
		int off = 0;
		for (int i = 0; i < count; i++) {
			ByteBuffer b = data.get(i);
			int n = b.remaining();
			copyBufferIntoBlock(b, blk, baseOff + off, n);
			off = align(off + n, alignment);
		}
		return new GpuBufferSlice(blk, baseOff, total);
	}

	@Override
	public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data, long alignment, int usage) {
		return multiUploadGpu(data, alignment, usage);
	}

	@Override
	public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data, long alignment, int usage) {
		int count = data.size();
		List<GpuBufferSlice> out = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			out.add(uploadGpuSingle(data.get(i), alignment));
		}
		return out;
	}
}

final class WebGpuRenderPass implements RenderPassBackend {
	static final class BindGroup {
		private static final GpuBuffer[] EMPTY_BUFS = new GpuBuffer[0];
		private static final WebGpuTextureView[] EMPTY_VIEWS = new WebGpuTextureView[0];
		private static final WebGpuSampler[] EMPTY_SAMPS = new WebGpuSampler[0];

		final JSObject group;
		final GpuBuffer[] buffers;
		final WebGpuTextureView[] views;
		final WebGpuSampler[] samplers;

		final int id;
		int[] parts;
		int partsLen;
		long key;
		GroupCache cache;
		BindGroup older;
		BindGroup newer;

		BindGroup(JSObject group, List<GpuBuffer> buffers, List<WebGpuTextureView> views, List<WebGpuSampler> samplers) {
			this.group = group;
			this.buffers = buffers.isEmpty() ? EMPTY_BUFS : buffers.toArray(new GpuBuffer[buffers.size()]);
			this.views = views.isEmpty() ? EMPTY_VIEWS : views.toArray(new WebGpuTextureView[views.size()]);
			this.samplers = samplers.isEmpty() ? EMPTY_SAMPS : samplers.toArray(new WebGpuSampler[samplers.size()]);
			this.id = WebGpuNatives.put(group);
		}

		int verifiedBufGen = -1;
		int verifiedViewGen = -1;
		int verifiedSampGen = -1;

		boolean alive() {
			boolean bufChanged = buffers.length > 0 && verifiedBufGen != WebGpuIds.bufferRevision;
			boolean viewChanged = views.length > 0 && verifiedViewGen != WebGpuIds.viewRevision;
			boolean sampChanged = samplers.length > 0 && verifiedSampGen != WebGpuIds.samplerRevision;
			if (!bufChanged && !viewChanged && !sampChanged) {
				return true;
			}
			return aliveSlow(bufChanged, viewChanged, sampChanged);
		}

		private boolean aliveSlow(boolean bufChanged, boolean viewChanged, boolean sampChanged) {
			if (bufChanged) {
				for (int i = 0, n = buffers.length; i < n; i++) {
					if (buffers[i].isClosed()) {
						return false;
					}
				}
				verifiedBufGen = WebGpuIds.bufferRevision;
			}
			if (viewChanged) {
				for (int i = 0, n = views.length; i < n; i++) {
					if (views[i].isClosed()) {
						return false;
					}
				}
				verifiedViewGen = WebGpuIds.viewRevision;
			}
			if (sampChanged) {
				for (int i = 0, n = samplers.length; i < n; i++) {
					if (samplers[i].isClosed()) {
						return false;
					}
				}
				verifiedSampGen = WebGpuIds.samplerRevision;
			}
			return true;
		}
	}

	// One LRU per variant, reachable through its last group. No global references survive
	// Variant.clearGroups(), and no map iterator is retained across insertions or rehashes.
	private static final class GroupCache {
		private static final int LIMIT = 2048;
		private static final int CHECKS_PER_FRAME = 16;
		private BindGroup oldest;
		private BindGroup newest;
		private BindGroup cursor;
		private int checkedFrame = -1;
		private int generation = WebGpuIds.closeGeneration;
		private int remaining;

		private void unlink(BindGroup group) {
			if (cursor == group) cursor = group.newer;
			if (group.older == null) oldest = group.newer;
			else group.older.newer = group.newer;
			if (group.newer == null) newest = group.older;
			else group.newer.older = group.older;
		}

		void touch(BindGroup group) {
			if (group == newest) return;
			if (group.cache != null) unlink(group);
			group.cache = this;
			group.older = newest;
			group.newer = null;
			if (newest == null) oldest = group;
			else newest.newer = group;
			newest = group;
		}

		void remove(WebGpuPipeline.Variant v, BindGroup group) {
			unlink(group);
			v.groups.remove(group.key);
			if (v.lastGroup == group) {
				v.lastGroup = null;
				v.lastPartsLen = 0;
			}
			WebGpuNatives.dropLater(group.id);
		}

		void prune(WebGpuPipeline.Variant v, int frame) {
			if (checkedFrame == frame) return;
			checkedFrame = frame;
			if (generation != WebGpuIds.closeGeneration) {
				generation = WebGpuIds.closeGeneration;
				remaining = v.groups.size();
			}
			for (int i = 0; i < CHECKS_PER_FRAME && remaining > 0 && oldest != null; i++, remaining--) {
				BindGroup group = cursor == null ? oldest : cursor;
				cursor = group.newer;
				if (!group.alive()) remove(v, group);
			}
		}
	}

	private final WebGpuCommandEncoder encoder;
	private final WebGpuDevice device;
	private final int uniformAlignment;
	private final int alignMask;
	private JSObject pass;
	RenderPassLayout passLayout;
	private int currentSubpassIndex;
	String depthFormat;
	String[] colorFormats;
	int colorCount;
	int width;
	int height;
	private boolean hasViewport;
	private int vx, vy, vw, vh;
	private boolean hasLastViewport;
	private int lastVx, lastVy, lastVw, lastVh;
	private boolean viewportDirty;
	private int lastStencilRef = -1;
	private boolean hasDefaultScissor;
	private int defSx, defSy, defSw, defSh;
	private boolean hasScissor;
	private int sx, sy, sw, sh;
	private boolean hasLastScissor;
	private int lastSx, lastSy, lastSw, lastSh;
	private boolean hasOverrideScissor;
	private int ovSx, ovSy, ovSw, ovSh;
	private boolean scissorDirty = true;
	@Nullable
	private WebGpuPipeline pipeline;
	private WebGpuPipeline.Variant bound;
	private Object[] uniformValues = new Object[16];
	private int uniformLen;
	private final GpuBufferSlice[] vertexBuffers = new GpuBufferSlice[16];
	private final int[] boundVbId = new int[16];
	private final int[] boundVbOff = new int[16];
	private final int[] boundVbLen = new int[16];
	private int vbPendingMask;
	@Nullable
	private GpuBuffer indexBuffer;
	private IndexType indexType = IndexType.SHORT;
	private boolean indexDirty = true;
	private boolean bindingsDirty = true;
	private final int[] offsets = new int[64];
	private int lastBoundGroupId = -1;
	private int lastBoundDyn = -1;
	private final int[] lastBoundOffsets = new int[64];
	private final int[] keyParts = new int[256];
	private WebGpuBuffer[] stagedUniformBufs = new WebGpuBuffer[32];
	private int texturesVersion;
	private int maskVersion = -1;
	private WebGpuPipeline maskPipeline;
	private long cachedDepthMask;
	private int lastBoundPipeId = -1;
	private final int[] hookTexHandles = new int[2];
	private final int[] hookSampHandles = new int[2];
	private final int[] hookUboHandles = new int[3];
	private final int[] hookUboOffsets = new int[3];
	private final int[] hookUboSizes = new int[3];
	private final int[] hookOutResult = new int[6];
	private boolean hookCacheValid;
	private WebGpuPackBridge.WorldHook lastHook;
	private int lastHookVersion;
	private int lastHookCloseGen;
	private int hookConstVbId;
	private int hookConstVbSlot;
	private boolean hookStagedAnyUbo;
	private int lastHookFrame = -1;
	private final WebGpuBuffer[] lastHookUboSrcBuf = new WebGpuBuffer[3];
	private final int[] lastHookUboSrcGen = new int[3];
	private static final int STAGED_UBO_CACHE_SIZE = 8;
	private final int[] stagedUboSrcJsId = new int[STAGED_UBO_CACHE_SIZE];
	private final int[] stagedUboSrcOff = new int[STAGED_UBO_CACHE_SIZE];
	private final int[] stagedUboSrcLen = new int[STAGED_UBO_CACHE_SIZE];
	private final int[] stagedUboSrcGen = new int[STAGED_UBO_CACHE_SIZE];
	private final int[] stagedUboFrame = new int[] { -1, -1, -1, -1, -1, -1, -1, -1 };
	private final int[] stagedUboOff = new int[STAGED_UBO_CACHE_SIZE];
	private final WebGpuBuffer[] stagedUboBuf = new WebGpuBuffer[STAGED_UBO_CACHE_SIZE];
	private int stagedUboCursor;
	private final List<GpuBuffer> tmpGroupBufs = new ArrayList<>(4);
	private final List<WebGpuTextureView> tmpGroupViews = new ArrayList<>(4);
	private final List<WebGpuSampler> tmpGroupSamps = new ArrayList<>(4);
	private long bgScratchPtr;
	private int bgScratchCap;

	private long ensureBgScratch(int entryCount) {
		int need = Math.max(1, entryCount) * 20;
		if (bgScratchPtr == 0L || bgScratchCap < need) {
			if (bgScratchPtr != 0L) {
				MemoryUtil.nmemFree(bgScratchPtr);
			}
			int cap = Math.max(320, need);
			bgScratchPtr = MemoryUtil.nmemAlloc(cap);
			bgScratchCap = cap;
		}
		return bgScratchPtr;
	}

	void closeScratch() {
		if (bgScratchPtr != 0L) {
			MemoryUtil.nmemFree(bgScratchPtr);
			bgScratchPtr = 0L;
			bgScratchCap = 0;
		}
	}
	private final int[] activeColorViews = new int[9];
	private int activeColorCount;
	private int activeDepthView;
	private boolean targetsSwitched;
	private final String[][] switchedColorFormatsByLen = new String[9][];
	private boolean hasDeferredInitial;
	private boolean deferredHasClear;
	String passLabel = "";
	private String deferredLabel;
	private final WebGpuTextureView[] deferredColorViews = new WebGpuTextureView[9];
	private final boolean[] deferredColorClear = new boolean[9];
	private final float[] deferredColorR = new float[9];
	private final float[] deferredColorG = new float[9];
	private final float[] deferredColorB = new float[9];
	private final float[] deferredColorA = new float[9];
	private int deferredColorCount;
	private WebGpuTextureView deferredDepthView;
	private String deferredDepthFormat;
	private boolean deferredDepthClear;
	private float deferredDepthClearVal;
	private boolean deferredStencilClear;
	private int deferredStencilClearVal;

	WebGpuRenderPass(WebGpuCommandEncoder encoder) {
		this.encoder = encoder;
		this.device = encoder.device;
		int align = encoder.device.uniformAlignment;
		this.uniformAlignment = align;
		this.alignMask = align > 0 && (align & (align - 1)) == 0 ? (align - 1) : -1;
	}

	void reset(JSObject pass, RenderPassLayout layout, String depthFormat, String[] colorFormats, int colorCount, int width, int height) {
		this.pass = pass;
		this.passLayout = layout;
		this.currentSubpassIndex = 0;
		this.depthFormat = depthFormat;
		this.colorFormats = colorFormats;
		this.colorCount = colorCount;
		this.width = width;
		this.height = height;
		this.hasViewport = false;
		this.vx = 0;
		this.vy = 0;
		this.vw = 0;
		this.vh = 0;
		this.hasLastViewport = false;
		this.lastVx = 0;
		this.lastVy = 0;
		this.lastVw = 0;
		this.lastVh = 0;
		this.viewportDirty = false;
		this.lastStencilRef = -1;
		this.hasDefaultScissor = false;
		this.defSx = 0;
		this.defSy = 0;
		this.defSw = 0;
		this.defSh = 0;
		this.hasScissor = false;
		this.sx = 0;
		this.sy = 0;
		this.sw = 0;
		this.sh = 0;
		this.hasLastScissor = false;
		this.lastSx = 0;
		this.lastSy = 0;
		this.lastSw = 0;
		this.lastSh = 0;
		this.hasOverrideScissor = false;
		this.ovSx = 0;
		this.ovSy = 0;
		this.ovSw = 0;
		this.ovSh = 0;
		this.scissorDirty = true;
		this.pipeline = null;
		this.bound = null;
		this.lastBoundPipeId = -1;
		if (this.uniformLen > 0) {
			java.util.Arrays.fill(this.uniformValues, 0, this.uniformLen, null);
			this.uniformLen = 0;
		}
		java.util.Arrays.fill(this.vertexBuffers, null);
		java.util.Arrays.fill(this.stagedUniformBufs, null);
		java.util.Arrays.fill(this.boundVbId, -1);
		this.vbPendingMask = 0;
		this.indexBuffer = null;
		this.indexType = IndexType.SHORT;
		this.indexDirty = true;
		this.bindingsDirty = true;
		this.hookCacheValid = false;
		this.lastHook = null;
		this.lastBoundGroupId = -1;
		this.lastBoundDyn = -1;
		this.maskPipeline = null;
		this.maskVersion = -1;
		this.cachedDepthMask = 0L;
		this.texturesVersion++;
		this.activeColorCount = 0;
		this.activeDepthView = 0;
		this.targetsSwitched = false;
		this.hasDeferredInitial = false;
		this.deferredHasClear = false;
		this.deferredLabel = null;
		this.deferredColorCount = 0;
		this.deferredDepthView = null;
		this.deferredDepthFormat = null;
		this.deferredDepthClear = false;
		this.deferredDepthClearVal = 0f;
		this.deferredStencilClear = false;
		this.deferredStencilClearVal = 0;
		java.util.Arrays.fill(this.deferredColorViews, null);
	}

	void setDeferredInitial(
		String label,
		WebGpuTextureView[] colorViews,
		boolean[] colorClear, float[] colorR, float[] colorG, float[] colorB, float[] colorA, int colorCount,
		@Nullable WebGpuTextureView depthView, @Nullable String depthFmt, boolean depthClear, float depthClearVal,
		boolean stencilClear, int stencilClearVal
	) {
		int n = Math.min(colorCount, deferredColorViews.length);
		this.deferredLabel = label;
		this.deferredColorCount = n;
		boolean anyClear = depthClear || stencilClear;
		for (int i = 0; i < n; i++) {
			deferredColorViews[i] = colorViews[i];
			deferredColorClear[i] = colorClear[i];
			deferredColorR[i] = colorR[i];
			deferredColorG[i] = colorG[i];
			deferredColorB[i] = colorB[i];
			deferredColorA[i] = colorA[i];
			if (colorClear[i]) {
				anyClear = true;
			}
		}
		this.deferredDepthView = depthView;
		this.deferredDepthFormat = depthFmt;
		this.deferredDepthClear = depthClear;
		this.deferredDepthClearVal = depthClearVal;
		this.deferredStencilClear = stencilClear;
		this.deferredStencilClearVal = stencilClearVal;
		this.hasDeferredInitial = true;
		this.deferredHasClear = anyClear;
	}

	void onSubpassStarted(JSObject passHandle, @Nullable String depthFmt, String[] formats, int colorCount) {
		this.pass = passHandle;
		this.depthFormat = depthFmt;
		this.colorFormats = formats;
		this.colorCount = colorCount;
		this.targetsSwitched = false;
		this.hasDeferredInitial = false;
		this.deferredHasClear = false;
		this.pipeline = null;
		resetPhysicalPassState();
	}

	void finishDeferredClearIfUntouched() {
		if (pass == null && !targetsSwitched && deferredHasClear) {
			ensurePhysicalPass();
		}
	}

	private void resetPhysicalPassState() {
		bound = null;
		lastBoundPipeId = -1;
		lastBoundGroupId = -1;
		lastBoundDyn = -1;
		lastStencilRef = -1;
		bindingsDirty = true;
		hookCacheValid = false;
		java.util.Arrays.fill(boundVbId, -1);
		int mask = 0;
		for (int i = 0; i < 16; i++) {
			if (vertexBuffers[i] != null) {
				mask |= 1 << i;
			}
		}
		vbPendingMask = mask;
		indexDirty = true;
		if (hasViewport && !targetsSwitched) {
			hasLastViewport = false;
			viewportDirty = true;
		} else {
			hasLastViewport = true;
			lastVx = 0;
			lastVy = 0;
			lastVw = width;
			lastVh = height;
			viewportDirty = false;
		}
		if (hasOverrideScissor || (hasScissor && !(targetsSwitched && hasDefaultScissor && sx == defSx && sy == defSy && sw == defSw && sh == defSh))) {
			hasLastScissor = false;
			scissorDirty = true;
		} else {
			hasLastScissor = true;
			lastSx = 0;
			lastSy = 0;
			lastSw = width;
			lastSh = height;
			scissorDirty = false;
		}
	}

	private void ensurePhysicalPass() {
		if (pass != null) {
			return;
		}
		if (targetsSwitched) {
			openSwitchedPass(false, 0f, 0f, 0f, 0f, false, 0f);
			return;
		}
		if (hasDeferredInitial) {
			deferredHasClear = false;
			WebGpuNatives.passBegin();
			for (int i = 0; i < deferredColorCount; i++) {
				WebGpuTextureView v = deferredColorViews[i];
				if (v == null) {
					WebGpuNatives.passColorNull();
					continue;
				}
				if (deferredColorClear[i]) {
					WebGpuNatives.passColor(v.attachmentHandle(), v.tex.handle, true, deferredColorR[i], deferredColorG[i], deferredColorB[i], deferredColorA[i]);
					deferredColorClear[i] = false;
				} else {
					WebGpuNatives.passColor(v.attachmentHandle(), v.tex.handle, false, 0, 0, 0, 0);
				}
			}
			if (deferredDepthView != null) {
				WebGpuNatives.passDepth(deferredDepthView.attachmentHandle(), deferredDepthClear, deferredDepthClearVal);
				deferredDepthClear = false;
				if (deferredStencilClear) {
					WebGpuNatives.passStencil(true, deferredStencilClearVal);
					deferredStencilClear = false;
				}
			}
			pass = WebGpuNatives.passStart(deferredLabel != null ? deferredLabel : "pass", deferredDepthFormat);
			resetPhysicalPassState();
		}
	}

	private boolean sameActiveTargets(int[] colorViewHandles, int count, int depthViewHandle) {
		if (!targetsSwitched || activeColorCount != count || activeDepthView != depthViewHandle) {
			return false;
		}
		for (int i = 0; i < count; i++) {
			int vh = colorViewHandles != null && i < colorViewHandles.length ? colorViewHandles[i] : 0;
			if (activeColorViews[i] != vh) {
				return false;
			}
		}
		return true;
	}

	private void openSwitchedPass(boolean clearColor, float r, float g, float b, float a, boolean clearDepth, float depthClear) {
		WebGpuNatives.passBegin();
		for (int i = 0; i < activeColorCount; i++) {
			WebGpuNatives.passColorHandle(activeColorViews[i], colorFormats[i], clearColor, r, g, b, a);
		}
		if (activeDepthView > 0) {
			WebGpuNatives.passDepthHandle(activeDepthView, clearDepth, depthClear);
		}
		pass = WebGpuNatives.passStart("pack-pass", depthFormat);
		resetPhysicalPassState();
	}

	void switchPhysicalPass(
		int[] colorViewHandles, String[] colorFmts, int colorCount,
		int depthViewHandle, String depthFmt,
		boolean clearColor, float r, float g, float b, float a,
		boolean clearDepth, float depthClear
	) {
		int n = Math.max(0, Math.min(colorCount, activeColorViews.length));
		if (pass != null && !clearColor && !clearDepth && sameActiveTargets(colorViewHandles, n, depthViewHandle)) {
			return;
		}
		if (pass != null) {
			flush();
		}
		WebGpuNatives.passEnd();
		pass = null;
		targetsSwitched = true;
		hasOverrideScissor = false;
		hasDeferredInitial = false;
		deferredHasClear = false;
		activeColorCount = n;
		activeDepthView = depthViewHandle;
		String[] fmts;
		if (n < switchedColorFormatsByLen.length) {
			fmts = switchedColorFormatsByLen[n];
			if (fmts == null) {
				fmts = new String[n];
				switchedColorFormatsByLen[n] = fmts;
			}
		} else {
			fmts = new String[n];
		}
		int firstView = 0;
		for (int i = 0; i < n; i++) {
			int vh = colorViewHandles != null && i < colorViewHandles.length ? colorViewHandles[i] : 0;
			activeColorViews[i] = vh;
			fmts[i] = colorFmts != null && i < colorFmts.length ? colorFmts[i] : null;
			if (firstView == 0 && vh > 0) {
				firstView = vh;
			}
		}
		if (firstView == 0 && depthViewHandle > 0) {
			firstView = depthViewHandle;
		}
		this.colorFormats = fmts;
		this.colorCount = n;
		this.depthFormat = depthViewHandle > 0 ? depthFmt : null;
		if (firstView > 0) {
			int w = WebGpuNatives.viewWidth(firstView);
			int h = WebGpuNatives.viewHeight(firstView);
			if (w > 0 && h > 0) {
				this.width = w;
				this.height = h;
			}
		}
		openSwitchedPass(clearColor, r, g, b, a, clearDepth, depthClear);
	}

	void endPhysicalPass() {
		if (pass != null) {
			flush();
		}
		WebGpuNatives.passEnd();
		pass = null;
		hasOverrideScissor = false;
		resetPhysicalPassState();
	}

	void setOverrideScissor(int x, int y, int w, int h) {
		if (!hasOverrideScissor || ovSx != x || ovSy != y || ovSw != w || ovSh != h) {
			hasOverrideScissor = true;
			ovSx = x;
			ovSy = y;
			ovSw = w;
			ovSh = h;
			scissorDirty = true;
		}
	}

	void clearOverrideScissor() {
		if (hasOverrideScissor) {
			hasOverrideScissor = false;
			scissorDirty = true;
		}
	}

	void release() {
		this.pass = null;
		this.passLayout = null;
		this.currentSubpassIndex = 0;
		this.pipeline = null;
		this.bound = null;
		this.lastBoundPipeId = -1;
		this.maskPipeline = null;
		this.indexBuffer = null;
		if (this.uniformLen > 0) {
			java.util.Arrays.fill(this.uniformValues, 0, this.uniformLen, null);
			this.uniformLen = 0;
		}
		java.util.Arrays.fill(this.vertexBuffers, null);
		java.util.Arrays.fill(this.stagedUniformBufs, null);
		java.util.Arrays.fill(this.lastHookStagedBuf, null);
		java.util.Arrays.fill(this.lastHookStagedFrame, -1);
		java.util.Arrays.fill(this.lastHookUboSrcBuf, null);
		java.util.Arrays.fill(this.stagedUboBuf, null);
		java.util.Arrays.fill(this.stagedUboFrame, -1);
		this.lastHookFrame = -1;
		this.tmpGroupBufs.clear();
		this.tmpGroupViews.clear();
		this.tmpGroupSamps.clear();
		java.util.Arrays.fill(this.deferredColorViews, null);
		this.deferredLabel = null;
		this.passLabel = "";
		this.deferredDepthView = null;
		this.deferredDepthFormat = null;
		this.hasDeferredInitial = false;
		this.deferredHasClear = false;
		this.targetsSwitched = false;
		this.hasOverrideScissor = false;
		this.activeColorCount = 0;
		this.activeDepthView = 0;
		this.hookCacheValid = false;
		this.lastHook = null;
	}

	void setDefaultScissor(int x, int y, int w, int h) {
		hasDefaultScissor = true;
		defSx = x;
		defSy = y;
		defSw = w;
		defSh = h;
		enableScissor(x, y, w, h);
	}

	private boolean isUniformAligned(int off) {
		return alignMask >= 0 ? (off & alignMask) == 0 : (off % uniformAlignment == 0);
	}

	@Override
	public void nextSubpass() {
		this.currentSubpassIndex++;
		this.encoder.beginSubpass(this, this.currentSubpassIndex);
	}

	@Override
	public void pushDebugGroup(Supplier<String> label) {
	}

	@Override
	public void popDebugGroup() {
	}

	@Override
	public void setPipeline(BackendRenderPipeline pipeline) {
		WebGpuPipeline p = (WebGpuPipeline) pipeline;
		if (this.pipeline != p) {
			this.pipeline = p;
			int len = p.uniformNames.length;
			if (uniformValues.length < len) {
				uniformValues = new Object[len];
			} else {
				int clearEnd = Math.max(uniformLen, len);
				if (clearEnd > 0) {
					java.util.Arrays.fill(uniformValues, 0, clearEnd, null);
				}
			}
			uniformLen = len;
			bound = null;
			bindingsDirty = true;
			hookCacheValid = false;
			texturesVersion++;
		}
	}

	private static boolean sameUniformValue(@Nullable Object a, @Nullable Object b) {
		if (a == b) {
			return true;
		}
		if (a instanceof GpuBufferSlice sa && b instanceof GpuBufferSlice sb) {
			return sa.buffer() == sb.buffer() && sa.offset() == sb.offset() && sa.length() == sb.length();
		}
		if (a instanceof TextureViewAndSampler ta && b instanceof TextureViewAndSampler tb) {
			return ta.view() == tb.view() && ta.sampler() == tb.sampler();
		}
		return false;
	}

	@Override
	public void setUniform(int index, @Nullable Object value) {
		if (index < 0 || index >= uniformLen) {
			return;
		}
		if (!sameUniformValue(uniformValues[index], value)) {
			uniformValues[index] = value;
			bindingsDirty = true;
			hookCacheValid = false;
			if (value == null || value instanceof TextureViewAndSampler || value instanceof GpuTextureView) {
				texturesVersion++;
			}
		}
	}

	@Override
	public void pushConstants(ByteBuffer value) {
	}

	@Override
	public void setViewport(int x, int y, int w, int h) {
		if (!hasViewport || vx != x || vy != y || vw != w || vh != h) {
			hasViewport = true;
			vx = x;
			vy = y;
			vw = w;
			vh = h;
			viewportDirty = true;
		}
	}

	@Override
	public void enableScissor(int x, int y, int w, int h) {
		if (!hasScissor || sx != x || sy != y || sw != w || sh != h) {
			hasScissor = true;
			sx = x;
			sy = y;
			sw = w;
			sh = h;
			scissorDirty = true;
		}
	}

	@Override
	public void disableScissor() {
		if (hasDefaultScissor) {
			enableScissor(defSx, defSy, defSw, defSh);
		} else if (hasScissor) {
			hasScissor = false;
			scissorDirty = true;
		}
	}

	@Override
	public void setVertexBuffer(int slot, @Nullable GpuBufferSlice vertexBuffer) {
		vertexBuffers[slot] = vertexBuffer;
		if (vertexBuffer != null && vertexBuffer.buffer() instanceof WebGpuBuffer b) {
			int off = (int) vertexBuffer.offset();
			int len = (int) vertexBuffer.length();
			if (boundVbId[slot] != b.jsId || boundVbOff[slot] != off || boundVbLen[slot] != len) {
				vbPendingMask |= 1 << slot;
			} else {
				vbPendingMask &= ~(1 << slot);
			}
		} else {
			vbPendingMask &= ~(1 << slot);
		}
	}

	@Override
	public void setIndexBuffer(@Nullable GpuBuffer indexBuffer, IndexType indexType) {
		if (this.indexBuffer != indexBuffer || this.indexType != indexType) {
			indexDirty = true;
		}
		this.indexBuffer = indexBuffer;
		this.indexType = indexType;
	}

	@Override
	public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
		if (prepare(indexType)) {
			cmdDrawIndexed(indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
			encoder.countDraw();
		}
	}

	@Override
	public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
		throw new UnsupportedOperationException("WebGPU backend does not support the multiDrawDirectInterleaved device feature");
	}

	@Override
	public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts, IntBuffer vertexOffsets, int drawCount) {
		throw new UnsupportedOperationException("WebGPU backend does not support the multiDrawDirectSeparate device feature");
	}

	private static int readIntLE(byte[] s, int p) {
		return (s[p] & 0xFF) | ((s[p + 1] & 0xFF) << 8) | ((s[p + 2] & 0xFF) << 16) | ((s[p + 3] & 0xFF) << 24);
	}

	@Override
	public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
		if (drawCount <= 0 || !(commands.buffer() instanceof WebGpuBuffer buf) || buf.isClosed()) {
			return;
		}
		if (!prepare(indexType)) {
			return;
		}
		int off = (int) commands.offset();
		if (device.useNativeIndirect && buf.jsId != 0) {
			buf.lastReadFrame = encoder.frameIndex;
			CommandStream c = encoder.cmds;
			c.reserve(pass, 4);
			c.put(WebGpuNatives.CMD_MULTI_DRAW_INDEXED_INDIRECT);
			c.put(buf.jsId);
			c.put(off);
			c.put(drawCount);
			encoder.countDraws(drawCount);
			return;
		}
		if (buf.cpu != 0) {
			CommandStream c = encoder.cmds;
			c.reserve(pass, 3);
			c.put(WebGpuNatives.CMD_MULTI_DRAW_INDEXED_MEM);
			c.put((int) (buf.cpu + off));
			c.put(drawCount);
			encoder.countDraws(drawCount);
			return;
		}
		if (buf.shadow != null) {
			byte[] s = buf.shadow;
			for (int i = 0; i < drawCount; i++) {
				int p = off + i * 20;
				cmdDrawIndexed(readIntLE(s, p), readIntLE(s, p + 4), readIntLE(s, p + 8), readIntLE(s, p + 12), readIntLE(s, p + 16));
			}
			encoder.countDraws(drawCount);
		}
	}

	@Override
	public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
		if (pipeline != null && pipeline.topology == PrimitiveTopology.TRIANGLE_FAN) {
			if (vertexCount < 3) {
				return;
			}
			GpuBuffer savedIndex = indexBuffer;
			IndexType savedType = indexType;
			setIndexBuffer(encoder.fanIndices(vertexCount), IndexType.INT);
			if (prepare(IndexType.INT)) {
				cmdDrawIndexed((vertexCount - 2) * 3, instanceCount, 0, firstVertex, firstInstance);
				encoder.countDraw();
			}
			indexBuffer = savedIndex;
			indexType = savedType;
			indexDirty = true;
			return;
		}
		if (prepare(null)) {
			cmd4(WebGpuNatives.CMD_DRAW, vertexCount, instanceCount, firstVertex, firstInstance);
			encoder.countDraw();
		}
	}

	@Override
	public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
		throw new UnsupportedOperationException("WebGPU backend does not support the multiDrawDirectInterleaved device feature");
	}

	@Override
	public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
		throw new UnsupportedOperationException("WebGPU backend does not support the multiDrawDirectSeparate device feature");
	}

	@Override
	public void drawIndirect(GpuBufferSlice commands, int drawCount) {
		if (drawCount <= 0 || !(commands.buffer() instanceof WebGpuBuffer buf) || buf.isClosed()) {
			return;
		}
		if (!prepare(null)) {
			return;
		}
		int off = (int) commands.offset();
		if (device.useNativeIndirect && buf.jsId != 0) {
			buf.lastReadFrame = encoder.frameIndex;
			CommandStream c = encoder.cmds;
			c.reserve(pass, 4);
			c.put(WebGpuNatives.CMD_MULTI_DRAW_INDIRECT);
			c.put(buf.jsId);
			c.put(off);
			c.put(drawCount);
			encoder.countDraws(drawCount);
			return;
		}
		if (buf.cpu != 0) {
			CommandStream c = encoder.cmds;
			c.reserve(pass, 3);
			c.put(WebGpuNatives.CMD_MULTI_DRAW_MEM);
			c.put((int) (buf.cpu + off));
			c.put(drawCount);
			encoder.countDraws(drawCount);
			return;
		}
		if (buf.shadow != null) {
			byte[] s = buf.shadow;
			for (int i = 0; i < drawCount; i++) {
				int p = off + i * 16;
				cmd4(WebGpuNatives.CMD_DRAW, readIntLE(s, p), readIntLE(s, p + 4), readIntLE(s, p + 8), readIntLE(s, p + 12));
			}
			encoder.countDraws(drawCount);
		}
	}

	@Override
	public void writeTimestamp(GpuQueryPool pool, int index) {
	}

	@Nullable
	private Object value(int uniformIndex) {
		return uniformIndex >= 0 && uniformIndex < uniformLen ? uniformValues[uniformIndex] : null;
	}

	@Nullable
	private TextureViewAndSampler texture(int uniformIndex) {
		return value(uniformIndex) instanceof TextureViewAndSampler t ? t : null;
	}

	@Nullable
	private WebGpuTextureView textureView(int uniformIndex) {
		Object v = value(uniformIndex);
		if (v instanceof TextureViewAndSampler t) {
			return t.view() instanceof WebGpuTextureView wv ? wv : null;
		}
		if (v instanceof WebGpuTextureView wv) {
			return wv;
		}
		return null;
	}

	@Nullable
	private GpuBufferSlice bufferSlice(int uniformIndex) {
		return value(uniformIndex) instanceof GpuBufferSlice s && s.buffer() instanceof WebGpuBuffer b && !b.isClosed() ? s : null;
	}

	private long depthTextureMaskCached() {
		if (maskPipeline != pipeline || maskVersion != texturesVersion) {
			cachedDepthMask = depthTextureMask();
			maskPipeline = pipeline;
			maskVersion = texturesVersion;
		}
		return cachedDepthMask;
	}

	private long depthTextureMask() {
		int[] indices = pipeline.tex2dUniformIndices;
		int n = indices.length;
		if (n == 0) {
			return 0L;
		}
		long mask = 0L;
		for (int texIndex = 0; texIndex < n; texIndex++) {
			int ui = indices[texIndex];
			if (ui >= 0) {
				WebGpuTextureView wv = textureView(ui);
				if (wv != null && wv.texture().getFormat().hasDepthAspect()) {
					mask |= 1L << texIndex;
				}
			}
		}
		return mask;
	}

	private final int[] lastHookSrcJsId = new int[3];
	private final int[] lastHookSrcOff = new int[3];
	private final int[] lastHookSrcLen = new int[3];
	private final int[] lastHookSrcGen = new int[3];
	private final int[] lastHookStagedFrame = new int[] { -1, -1, -1 };
	private final int[] lastHookStagedOff = new int[3];
	private final WebGpuBuffer[] lastHookStagedBuf = new WebGpuBuffer[3];

	private void fillHookUbo(int slot, int uniformIndex) {
		GpuBufferSlice s = bufferSlice(uniformIndex);
		if (s != null) {
			WebGpuBuffer src = (WebGpuBuffer) s.buffer();
			WebGpuBuffer b = src;
			int off = (int) s.offset();
			int len = (int) s.length();
			lastHookUboSrcBuf[slot] = src;
			lastHookUboSrcGen[slot] = src.writeGen;
			if (!isUniformAligned(off) && (src.cpu != 0 || src.shadow != null)) {
				int frame = encoder.frameIndex;
				WebGpuBuffer cached = lastHookStagedBuf[slot];
				if (cached != null && !cached.isClosed()
					&& lastHookStagedFrame[slot] == frame
					&& lastHookSrcJsId[slot] == src.jsId
					&& lastHookSrcOff[slot] == off
					&& lastHookSrcLen[slot] == len
					&& lastHookSrcGen[slot] == src.writeGen) {
					b = cached;
					off = lastHookStagedOff[slot];
				} else {
					encoder.stageUniformSlice(src, off, len, uniformAlignment);
					WebGpuBuffer stagedBlock = encoder.lastStagedBlock;
					int stagedOff = encoder.lastStagedOffset;
					lastHookSrcJsId[slot] = src.jsId;
					lastHookSrcOff[slot] = off;
					lastHookSrcLen[slot] = len;
					lastHookSrcGen[slot] = src.writeGen;
					lastHookStagedFrame[slot] = frame;
					lastHookStagedBuf[slot] = stagedBlock;
					lastHookStagedOff[slot] = stagedOff;
					b = stagedBlock;
					off = stagedOff;
				}
				hookStagedAnyUbo = true;
			}
			b.lastReadFrame = encoder.frameIndex;
			b.boundInGroup = true;
			b.boundInPackGroup = true;
			hookUboHandles[slot] = b.jsId;
			hookUboOffsets[slot] = off;
			hookUboSizes[slot] = len;
		} else {
			lastHookUboSrcBuf[slot] = null;
			lastHookUboSrcGen[slot] = 0;
			hookUboHandles[slot] = 0;
			hookUboOffsets[slot] = 0;
			hookUboSizes[slot] = 0;
		}
	}

	private boolean hookStagedUbosFresh() {
		if (!hookStagedAnyUbo) {
			return true;
		}
		if (lastHookFrame != encoder.frameIndex) {
			return false;
		}
		for (int i = 0; i < 3; i++) {
			WebGpuBuffer src = lastHookUboSrcBuf[i];
			if (src != null && (src.isClosed() || src.writeGen != lastHookUboSrcGen[i])) {
				return false;
			}
		}
		return true;
	}

	private void emitPendingVertexBuffers(int excludeSlot) {
		int vbMask = vbPendingMask & pipeline.slotMask;
		if (excludeSlot >= 0 && excludeSlot < 16) {
			vbMask &= ~(1 << excludeSlot);
		}
		if (vbMask != 0) {
			while (vbMask != 0) {
				int slot = Integer.numberOfTrailingZeros(vbMask);
				vbMask &= vbMask - 1;
				GpuBufferSlice s = vertexBuffers[slot];
				if (s != null && s.buffer() instanceof WebGpuBuffer b && b.jsId != 0) {
					int off = (int) s.offset();
					int len = (int) s.length();
					if (boundVbId[slot] != b.jsId || boundVbOff[slot] != off || boundVbLen[slot] != len) {
						cmd4(WebGpuNatives.CMD_VERTEX_BUFFER, slot, b.jsId, off, len);
						boundVbId[slot] = b.jsId;
						boundVbOff[slot] = off;
						boundVbLen[slot] = len;
						b.lastReadFrame = encoder.frameIndex;
					}
				}
				vbPendingMask &= ~(1 << slot);
			}
		}
	}

	private void emitBindGroupById(final int groupId, final int dyn) {
		if (groupId == lastBoundGroupId && dyn == lastBoundDyn) {
			boolean same = true;
			for (int i = 0; i < dyn; i++) {
				if (offsets[i] != lastBoundOffsets[i]) {
					same = false;
					break;
				}
			}
			if (same) {
				return;
			}
		}
		lastBoundGroupId = groupId;
		lastBoundDyn = dyn;
		for (int i = 0; i < dyn; i++) {
			lastBoundOffsets[i] = offsets[i];
		}
		CommandStream c = encoder.cmds;
		c.reserve(pass, 3 + dyn);
		c.put(WebGpuNatives.CMD_BIND_GROUP);
		c.put(groupId);
		c.put(dyn);
		for (int i = 0; i < dyn; i++) {
			c.put(offsets[i]);
		}
	}

	private boolean prepare(@Nullable IndexType type) {
		if (pipeline == null || pipeline.isClosed()) {
			return false;
		}
		WebGpuPackBridge.WorldHook hook = WebGpuPackBridge.worldHook;
		if (hook != null && hook.isActive()) {
			int hookVersion = hook.stateVersion();
			if (hookCacheValid && !bindingsDirty && pass != null
				&& hook == lastHook && hookVersion == lastHookVersion
				&& WebGpuIds.packCloseGeneration == lastHookCloseGen
				&& hookStagedUbosFresh()) {
				int constVbId = hookConstVbId;
				int constVbSlot = hookConstVbSlot;
				emitPendingVertexBuffers(constVbId > 0 ? constVbSlot : -1);
				if (constVbId > 0 && constVbSlot >= 0 && constVbSlot < 16) {
					if (boundVbId[constVbSlot] != constVbId || boundVbOff[constVbSlot] != 0 || boundVbLen[constVbSlot] != 0) {
						cmd4(WebGpuNatives.CMD_VERTEX_BUFFER, constVbSlot, constVbId, 0, 0);
						boundVbId[constVbSlot] = constVbId;
						boundVbOff[constVbSlot] = 0;
						boundVbLen[constVbSlot] = 0;
					}
					if (vertexBuffers[constVbSlot] != null) {
						vbPendingMask |= 1 << constVbSlot;
					}
				}
				if (type != null && indexDirty && indexBuffer instanceof WebGpuBuffer ib && ib.jsId != 0) {
					cmd4(WebGpuNatives.CMD_INDEX_BUFFER, ib.jsId, type == IndexType.INT ? 1 : 0, 0, (int) ib.size() & ~1);
					ib.lastReadFrame = encoder.frameIndex;
					indexDirty = false;
				}
				if (viewportDirty) {
					applyViewport();
					viewportDirty = false;
				}
				if (scissorDirty) {
					applyScissor();
					scissorDirty = false;
				}
				return true;
			}
			hookCacheValid = false;
			hookStagedAnyUbo = false;
			TextureViewAndSampler t0 = texture(pipeline.idxSampler0);
			if (t0 != null && !t0.view().isClosed()) {
				WebGpuTextureView v0 = (WebGpuTextureView) t0.view();
				WebGpuSampler s0 = (WebGpuSampler) t0.sampler();
				v0.boundInGroup = true;
				v0.tex.boundInGroup = true;
				s0.boundInGroup = true;
				v0.boundInPackGroup = true;
				v0.tex.boundInPackGroup = true;
				v0.tex.lastUsedFrame = encoder.frameIndex;
				s0.boundInPackGroup = true;
				hookTexHandles[0] = v0.jsId();
				hookSampHandles[0] = s0.jsId();
			} else {
				hookTexHandles[0] = 0;
				hookSampHandles[0] = 0;
			}
			TextureViewAndSampler t2 = texture(pipeline.idxSampler2);
			if (t2 != null && !t2.view().isClosed()) {
				WebGpuTextureView v2 = (WebGpuTextureView) t2.view();
				WebGpuSampler s2 = (WebGpuSampler) t2.sampler();
				v2.boundInGroup = true;
				v2.tex.boundInGroup = true;
				s2.boundInGroup = true;
				v2.boundInPackGroup = true;
				v2.tex.boundInPackGroup = true;
				v2.tex.lastUsedFrame = encoder.frameIndex;
				s2.boundInPackGroup = true;
				hookTexHandles[1] = v2.jsId();
				hookSampHandles[1] = s2.jsId();
			} else {
				hookTexHandles[1] = 0;
				hookSampHandles[1] = 0;
			}
			fillHookUbo(0, pipeline.idxGlobals);
			fillHookUbo(1, pipeline.idxDynamicTransforms);
			fillHookUbo(2, pipeline.idxChunkSection);
			hookOutResult[0] = 0;
			hookOutResult[1] = 0;
			hookOutResult[2] = -1;
			hookOutResult[3] = -1;
			hookOutResult[4] = 0;
			hookOutResult[5] = -1;
			int decision = hook.overridePipelineHandle(
				this, pipeline, pipeline.id,
				hookTexHandles, hookSampHandles,
				hookUboHandles, hookUboOffsets, hookUboSizes,
				hookOutResult
			);
			if (decision < 0) {
				return false;
			}
			if (decision > 0) {
				int packPipeId = hookOutResult[0];
				int packBgId = hookOutResult[1];
				if (packPipeId <= 0 || packBgId <= 0) {
					return false;
				}
				if (pass == null) {
					ensurePhysicalPass();
					if (pass == null) {
						return false;
					}
				}
				if (packPipeId != lastBoundPipeId) {
					CommandStream c = encoder.cmds;
					c.reserve(pass, 2);
					c.put(WebGpuNatives.CMD_PIPELINE);
					c.put(packPipeId);
					lastBoundPipeId = packPipeId;
					bound = null;
					lastBoundGroupId = -1;
					lastBoundDyn = -1;
				}
				int dyn0 = hookOutResult[2];
				int dyn1 = hookOutResult[3];
				int dynCount;
				if (dyn0 < 0) {
					dynCount = 0;
				} else if (dyn1 < 0) {
					dynCount = 1;
					offsets[0] = dyn0;
				} else {
					dynCount = 2;
					offsets[0] = dyn0;
					offsets[1] = dyn1;
				}
				emitBindGroupById(packBgId, dynCount);
				int constVbId = hookOutResult[4];
				int constVbSlot = hookOutResult[5];
				emitPendingVertexBuffers(constVbId > 0 ? constVbSlot : -1);
				if (constVbId > 0 && constVbSlot >= 0 && constVbSlot < 16) {
					if (boundVbId[constVbSlot] != constVbId || boundVbOff[constVbSlot] != 0 || boundVbLen[constVbSlot] != 0) {
						cmd4(WebGpuNatives.CMD_VERTEX_BUFFER, constVbSlot, constVbId, 0, 0);
						boundVbId[constVbSlot] = constVbId;
						boundVbOff[constVbSlot] = 0;
						boundVbLen[constVbSlot] = 0;
					}
					if (vertexBuffers[constVbSlot] != null) {
						vbPendingMask |= 1 << constVbSlot;
					}
				}
				if (type != null && indexDirty && indexBuffer instanceof WebGpuBuffer ib && ib.jsId != 0) {
					cmd4(WebGpuNatives.CMD_INDEX_BUFFER, ib.jsId, type == IndexType.INT ? 1 : 0, 0, (int) ib.size() & ~1);
					ib.lastReadFrame = encoder.frameIndex;
					indexDirty = false;
				}
				if (viewportDirty) {
					applyViewport();
					viewportDirty = false;
				}
				if (scissorDirty) {
					applyScissor();
					scissorDirty = false;
				}
				bindingsDirty = false;
				hookCacheValid = true;
				lastHook = hook;
				lastHookVersion = hook.stateVersion();
				lastHookCloseGen = WebGpuIds.packCloseGeneration;
				lastHookFrame = encoder.frameIndex;
				hookConstVbId = constVbId;
				hookConstVbSlot = constVbSlot;
				return true;
			}
		}
		if (pass == null) {
			ensurePhysicalPass();
			if (pass == null) {
				return false;
			}
		}
		long depthMask = depthTextureMaskCached();
		WebGpuPipeline.Variant v = pipeline.variant(depthFormat, colorFormats, depthMask, type == null ? IndexType.SHORT : type);
		if (v != bound) {
			CommandStream c = encoder.cmds;
			c.reserve(pass, 2);
			c.put(WebGpuNatives.CMD_PIPELINE);
			c.put(v.pipelineId);
			bound = v;
			lastBoundPipeId = v.pipelineId;
			bindingsDirty = true;
			lastBoundGroupId = -1;
			lastBoundDyn = -1;
			if (pipeline.stencilReference >= 0 && pipeline.stencilReference != lastStencilRef) {
				c.reserve(pass, 2);
				c.put(WebGpuNatives.CMD_STENCIL_REF);
				c.put(pipeline.stencilReference);
				lastStencilRef = pipeline.stencilReference;
			}
		}
		if (bindingsDirty) {
			bindGroup(v);
			bindingsDirty = false;
		}
		emitPendingVertexBuffers(-1);
		if (type != null && indexDirty && indexBuffer instanceof WebGpuBuffer ib && ib.jsId != 0) {
			cmd4(WebGpuNatives.CMD_INDEX_BUFFER, ib.jsId, type == IndexType.INT ? 1 : 0, 0, (int) ib.size() & ~1);
			ib.lastReadFrame = encoder.frameIndex;
			indexDirty = false;
		}
		if (viewportDirty) {
			applyViewport();
			viewportDirty = false;
		}
		if (scissorDirty) {
			applyScissor();
			scissorDirty = false;
		}
		return true;
	}

	private void applyViewport() {
		int x, y, w, h;
		if (!hasViewport || targetsSwitched) {
			x = 0;
			y = 0;
			w = width;
			h = height;
		} else {
			x = Math.max(0, Math.min(vx, width));
			w = Math.max(0, Math.min(vw + Math.min(0, vx), width - x));
			y = Math.max(0, Math.min(vy, height));
			h = Math.max(0, Math.min(vh + Math.min(0, vy), height - y));
		}
		if (w <= 0 || h <= 0) {
			return;
		}
		if (hasLastViewport && x == lastVx && y == lastVy && w == lastVw && h == lastVh) {
			return;
		}
		hasLastViewport = true;
		lastVx = x;
		lastVy = y;
		lastVw = w;
		lastVh = h;
		cmd4(WebGpuNatives.CMD_VIEWPORT, x, y, w, h);
	}

	private void applyScissor() {
		int x, y, w, h;
		if (hasOverrideScissor) {
			x = Math.max(0, Math.min(ovSx, width));
			w = Math.max(0, Math.min(ovSw + Math.min(0, ovSx), width - x));
			y = Math.max(0, Math.min(ovSy, height));
			h = Math.max(0, Math.min(ovSh + Math.min(0, ovSy), height - y));
		} else if (!hasScissor || (targetsSwitched && hasDefaultScissor && sx == defSx && sy == defSy && sw == defSw && sh == defSh)) {
			x = 0;
			y = 0;
			w = width;
			h = height;
		} else {
			x = Math.max(0, Math.min(sx, width));
			w = Math.max(0, Math.min(sw + Math.min(0, sx), width - x));
			y = Math.max(0, Math.min(sy, height));
			h = Math.max(0, Math.min(sh + Math.min(0, sy), height - y));
		}
		if (hasLastScissor && x == lastSx && y == lastSy && w == lastSw && h == lastSh) {
			return;
		}
		hasLastScissor = true;
		lastSx = x;
		lastSy = y;
		lastSw = w;
		lastSh = h;
		cmd4(WebGpuNatives.CMD_SCISSOR, x, y, w, h);
	}

	private void bindGroup(WebGpuPipeline.Variant v) {
		int[] parts = keyParts;
		if (stagedUniformBufs.length < v.bindings.length) {
			stagedUniformBufs = new WebGpuBuffer[v.bindings.length];
		}
		int n = 0;
		int dyn = 0;
		for (int i = 0; i < v.bindings.length; i++) {
			int ui = v.uniformIndex[i];
			stagedUniformBufs[i] = null;
			switch (v.kindOf[i]) {
				case WebGpuPipeline.KIND_UNIFORM -> {
					GpuBufferSlice s = bufferSlice(ui);
					if (s != null) {
						WebGpuBuffer b = (WebGpuBuffer) s.buffer();
						int off = (int) s.offset();
						int len = (int) s.length();
						boolean aligned = isUniformAligned(off);
						if (!aligned && (b.cpu != 0 || b.shadow != null)) {
							int frame = encoder.frameIndex;
							int srcJsId = b.jsId;
							int srcGen = b.writeGen;
							WebGpuBuffer hitBuf = null;
							int hitOff = 0;
							for (int ci = 0; ci < STAGED_UBO_CACHE_SIZE; ci++) {
								WebGpuBuffer cached = stagedUboBuf[ci];
								if (cached != null && !cached.isClosed()
									&& stagedUboFrame[ci] == frame
									&& stagedUboSrcJsId[ci] == srcJsId
									&& stagedUboSrcOff[ci] == off
									&& stagedUboSrcLen[ci] == len
									&& stagedUboSrcGen[ci] == srcGen) {
									hitBuf = cached;
									hitOff = stagedUboOff[ci];
									break;
								}
							}
							if (hitBuf != null) {
								b = hitBuf;
								off = hitOff;
							} else {
								encoder.stageUniformSlice(b, off, len, uniformAlignment);
								WebGpuBuffer stagedBlock = encoder.lastStagedBlock;
								int stagedOff = encoder.lastStagedOffset;
								int slot = stagedUboCursor;
								stagedUboCursor = (slot + 1) & (STAGED_UBO_CACHE_SIZE - 1);
								stagedUboSrcJsId[slot] = srcJsId;
								stagedUboSrcOff[slot] = off;
								stagedUboSrcLen[slot] = len;
								stagedUboSrcGen[slot] = srcGen;
								stagedUboFrame[slot] = frame;
								stagedUboBuf[slot] = stagedBlock;
								stagedUboOff[slot] = stagedOff;
								b = stagedBlock;
								off = stagedOff;
							}
							aligned = true;
							stagedUniformBufs[i] = b;
						}
						offsets[dyn++] = aligned ? off : 0;
						parts[n++] = b.id;
						parts[n++] = aligned ? -1 : off;
						parts[n++] = len;
					} else {
						offsets[dyn++] = 0;
						parts[n++] = 0;
						parts[n++] = 0;
						parts[n++] = 0;
					}
				}
				case WebGpuPipeline.KIND_STORAGE -> {
					GpuBufferSlice s = bufferSlice(ui);
					if (s != null) {
						parts[n++] = ((WebGpuBuffer) s.buffer()).id;
						parts[n++] = (int) s.offset();
						parts[n++] = (int) s.length();
					} else {
						parts[n++] = 0;
						parts[n++] = 0;
						parts[n++] = 0;
					}
				}
				case WebGpuPipeline.KIND_SAMPLER -> {
					TextureViewAndSampler t = texture(ui);
					parts[n++] = t == null || (v.depthTexture[i] && ((WebGpuSampler) t.sampler()).filtering) ? 0 : ((WebGpuSampler) t.sampler()).id;
				}
				default -> {
					WebGpuTextureView wv = textureView(ui);
					parts[n++] = wv == null || wv.isClosed() ? 0 : wv.id;
				}
			}
		}
		GroupCache cache = v.lastGroup == null ? new GroupCache() : v.lastGroup.cache;
		cache.prune(v, encoder.frameIndex);
		BindGroup group = v.lastGroup;
		if (group != null && group.alive() && v.lastPartsLen == n && sameParts(parts, v.lastParts, n)) {
			setBindGroup(group, dyn);
			return;
		}
		long h = 0xcbf29ce484222325L;
		for (int p = 0; p < n; p++) {
			h = (h ^ parts[p]) * 0x100000001b3L;
		}
		group = v.groups.get(h);
		if (group == null || !group.alive() || group.partsLen != n || !sameParts(parts, group.parts, n)) {
			BindGroup replaced = group;
			group = buildGroup(v);
			group.parts = java.util.Arrays.copyOf(parts, n);
			group.partsLen = n;
			group.key = h;
			if (replaced != null) {
				cache.remove(v, replaced);
			} else if (v.groups.size() >= GroupCache.LIMIT) {
				cache.remove(v, cache.oldest);
			}
			v.groups.put(h, group);
		}
		cache.touch(group);
		if (v.lastParts == null || v.lastParts.length < n) {
			v.lastParts = new int[Math.max(n, 16)];
		}
		System.arraycopy(parts, 0, v.lastParts, 0, n);
		v.lastPartsLen = n;
		v.lastGroup = group;
		setBindGroup(group, dyn);
	}

	private void setBindGroup(final BindGroup group, final int dyn) {
		if (group.id == lastBoundGroupId && dyn == lastBoundDyn) {
			boolean same = true;
			for (int i = 0; i < dyn; i++) {
				if (offsets[i] != lastBoundOffsets[i]) {
					same = false;
					break;
				}
			}
			if (same) {
				return;
			}
		}
		lastBoundGroupId = group.id;
		lastBoundDyn = dyn;
		for (int i = 0; i < dyn; i++) {
			lastBoundOffsets[i] = offsets[i];
		}
		int frame = encoder.frameIndex;
		GpuBuffer[] bufs = group.buffers;
		for (int i = 0, bn = bufs.length; i < bn; i++) {
			if (bufs[i] instanceof WebGpuBuffer wb) {
				wb.lastReadFrame = frame;
			}
		}
		WebGpuTextureView[] vs = group.views;
		for (int i = 0, vn = vs.length; i < vn; i++) {
			vs[i].tex.lastUsedFrame = frame;
		}
		CommandStream c = encoder.cmds;
		c.reserve(pass, 3 + dyn);
		c.put(WebGpuNatives.CMD_BIND_GROUP);
		c.put(group.id);
		c.put(dyn);
		for (int i = 0; i < dyn; i++) {
			c.put(offsets[i]);
		}
	}

	void flush() {
		if (pass != null) {
			encoder.cmds.flush(pass);
		}
	}

	private void cmdDrawIndexed(int count, int instances, int first, int baseVertex, int firstInstance) {
		CommandStream c = encoder.cmds;
		c.reserve(pass, 6);
		c.put(WebGpuNatives.CMD_DRAW_INDEXED);
		c.put(count);
		c.put(instances);
		c.put(first);
		c.put(baseVertex);
		c.put(firstInstance);
	}

	private void cmd4(int op, int a, int b, int d, int e) {
		CommandStream c = encoder.cmds;
		c.reserve(pass, 5);
		c.put(op);
		c.put(a);
		c.put(b);
		c.put(d);
		c.put(e);
	}

	private static boolean sameParts(final int[] a, final int[] b, final int n) {
		for (int i = 0; i < n; i++) {
			if (a[i] != b[i]) {
				return false;
			}
		}
		return true;
	}

	private String nameOf(int uniformIndex, int binding) {
		if (uniformIndex >= 0 && uniformIndex < pipeline.uniformNames.length && pipeline.uniformNames[uniformIndex] != null) {
			return pipeline.uniformNames[uniformIndex];
		}
		return "@" + binding;
	}

	private BindGroup buildGroup(WebGpuPipeline.Variant v) {
		List<GpuBuffer> buffers = tmpGroupBufs;
		List<WebGpuTextureView> views = tmpGroupViews;
		List<WebGpuSampler> samplers = tmpGroupSamps;
		buffers.clear();
		views.clear();
		samplers.clear();
		int n = v.bindings.length;
		if (MemoryUtil.LINEAR && n > 0) {
			long addr = ensureBgScratch(n);
			boolean allIdsValid = true;
			for (int i = 0; i < n; i++) {
				int binding = v.bindings[i];
				int ui = v.uniformIndex[i];
				long e = addr + i * 20L;
				MemoryUtil.memPutInt(e, binding);
				switch (v.kindOf[i]) {
					case WebGpuPipeline.KIND_UNIFORM -> {
						GpuBufferSlice s = bufferSlice(ui);
						int id;
						int off;
						int sz;
						if (s != null) {
							WebGpuBuffer staged = i < stagedUniformBufs.length ? stagedUniformBufs[i] : null;
							WebGpuBuffer b = staged != null ? staged : (WebGpuBuffer) s.buffer();
							int rawOff = staged != null ? 0 : (int) s.offset();
							boolean dynamic = staged != null || isUniformAligned(rawOff);
							b.boundInGroup = true;
							buffers.add(b);
							id = b.jsId;
							off = dynamic ? 0 : rawOff;
							sz = (int) s.length();
						} else {
							WebGpuDevice.warnOnce("uniform '" + nameOf(ui, binding) + "' never set for " + pipeline.info.name() + "; bound zeros");
							device.dummyUniform.boundInGroup = true;
							id = device.dummyUniform.jsId;
							off = 0;
							sz = 65536;
						}
						if (id <= 0) {
							allIdsValid = false;
						}
						MemoryUtil.memPutInt(e + 4L, 0);
						MemoryUtil.memPutInt(e + 8L, id);
						MemoryUtil.memPutInt(e + 12L, off);
						MemoryUtil.memPutInt(e + 16L, sz);
					}
					case WebGpuPipeline.KIND_STORAGE -> {
						GpuBufferSlice s = bufferSlice(ui);
						int id;
						int off;
						int sz;
						if (s != null) {
							WebGpuBuffer b = (WebGpuBuffer) s.buffer();
							b.boundInGroup = true;
							buffers.add(b);
							id = b.jsId;
							off = (int) s.offset();
							sz = ((int) s.length() + 3) & ~3;
						} else {
							device.dummyUniform.boundInGroup = true;
							id = device.dummyUniform.jsId;
							off = 0;
							sz = 65536;
						}
						if (id <= 0) {
							allIdsValid = false;
						}
						MemoryUtil.memPutInt(e + 4L, 1);
						MemoryUtil.memPutInt(e + 8L, id);
						MemoryUtil.memPutInt(e + 12L, off);
						MemoryUtil.memPutInt(e + 16L, sz);
					}
					case WebGpuPipeline.KIND_SAMPLER -> {
						TextureViewAndSampler t = texture(ui);
						boolean useDummy = t == null || (v.depthTexture[i] && ((WebGpuSampler) t.sampler()).filtering);
						WebGpuSampler sampler = useDummy ? device.dummySampler : (WebGpuSampler) t.sampler();
						sampler.boundInGroup = true;
						if (!useDummy) {
							samplers.add(sampler);
						}
						int id = sampler.jsId();
						if (id <= 0) {
							allIdsValid = false;
						}
						MemoryUtil.memPutInt(e + 4L, 3);
						MemoryUtil.memPutInt(e + 8L, id);
						MemoryUtil.memPutInt(e + 12L, 0);
						MemoryUtil.memPutInt(e + 16L, 0);
					}
					case WebGpuPipeline.KIND_TEXTURE_CUBE -> {
						WebGpuTextureView view = textureView(ui);
						boolean ok = view != null && !view.isClosed() && view.tex.isCube();
						WebGpuTextureView chosen = ok ? view : device.dummyCubeView;
						chosen.boundInGroup = true;
						chosen.tex.boundInGroup = true;
						if (ok) {
							views.add(view);
						}
						int id = chosen.jsId();
						if (id <= 0) {
							allIdsValid = false;
						}
						MemoryUtil.memPutInt(e + 4L, 2);
						MemoryUtil.memPutInt(e + 8L, id);
						MemoryUtil.memPutInt(e + 12L, 0);
						MemoryUtil.memPutInt(e + 16L, 0);
					}
					default -> {
						WebGpuTextureView view = textureView(ui);
						boolean ok = view != null && !view.isClosed() && !view.tex.isCube();
						if (!ok && view == null) {
							WebGpuDevice.warnOnce("texture '" + nameOf(ui, binding) + "' never set for " + pipeline.info.name() + "; bound a black texel");
						}
						WebGpuTextureView chosen = ok ? view : device.dummyView;
						chosen.boundInGroup = true;
						chosen.tex.boundInGroup = true;
						if (ok) {
							views.add(view);
						}
						int id = chosen.jsId();
						if (id <= 0) {
							allIdsValid = false;
						}
						MemoryUtil.memPutInt(e + 4L, 2);
						MemoryUtil.memPutInt(e + 8L, id);
						MemoryUtil.memPutInt(e + 12L, 0);
						MemoryUtil.memPutInt(e + 16L, 0);
					}
				}
			}
			if (allIdsValid) {
				return new BindGroup(WebGpuNatives.createBindGroupMem(v.layout, (int) addr, n), buffers, views, samplers);
			}
			buffers.clear();
			views.clear();
			samplers.clear();
		}
		WebGpuNatives.bindGroupBegin();
		for (int i = 0; i < n; i++) {
			int binding = v.bindings[i];
			int ui = v.uniformIndex[i];
			switch (v.kindOf[i]) {
				case WebGpuPipeline.KIND_UNIFORM -> {
					GpuBufferSlice s = bufferSlice(ui);
					if (s != null) {
						WebGpuBuffer staged = i < stagedUniformBufs.length ? stagedUniformBufs[i] : null;
						WebGpuBuffer b = staged != null ? staged : (WebGpuBuffer) s.buffer();
						int off = staged != null ? 0 : (int) s.offset();
						boolean dynamic = staged != null || isUniformAligned(off);
						WebGpuNatives.bindGroupBuffer(binding, b.handle, dynamic ? 0 : off, (int) s.length());
						b.boundInGroup = true;
						buffers.add(b);
					} else {
						WebGpuDevice.warnOnce("uniform '" + nameOf(ui, binding) + "' never set for " + pipeline.info.name() + "; bound zeros");
						device.dummyUniform.boundInGroup = true;
						WebGpuNatives.bindGroupBuffer(binding, device.dummyUniform.handle, 0, 65536);
					}
				}
				case WebGpuPipeline.KIND_STORAGE -> {
					GpuBufferSlice s = bufferSlice(ui);
					if (s != null) {
						WebGpuBuffer b = (WebGpuBuffer) s.buffer();
						WebGpuNatives.bindGroupBuffer(binding, b.handle, (int) s.offset(), ((int) s.length() + 3) & ~3);
						b.boundInGroup = true;
						buffers.add(b);
					} else {
						device.dummyUniform.boundInGroup = true;
						WebGpuNatives.bindGroupBuffer(binding, device.dummyUniform.handle, 0, 65536);
					}
				}
				case WebGpuPipeline.KIND_SAMPLER -> {
					TextureViewAndSampler t = texture(ui);
					boolean useDummy = t == null || (v.depthTexture[i] && ((WebGpuSampler) t.sampler()).filtering);
					WebGpuSampler sampler = useDummy ? device.dummySampler : (WebGpuSampler) t.sampler();
					sampler.boundInGroup = true;
					if (!useDummy) {
						samplers.add(sampler);
					}
					WebGpuNatives.bindGroupSampler(binding, sampler.handle);
				}
				case WebGpuPipeline.KIND_TEXTURE_CUBE -> {
					WebGpuTextureView view = textureView(ui);
					boolean ok = view != null && !view.isClosed() && view.tex.isCube();
					WebGpuNatives.bindGroupTexture(binding, ok ? view.handle : device.dummyCubeView.handle);
					if (ok) {
						view.boundInGroup = true;
						view.tex.boundInGroup = true;
						views.add(view);
					} else {
						device.dummyCubeView.boundInGroup = true;
						device.dummyCubeView.tex.boundInGroup = true;
					}
				}
				default -> {
					WebGpuTextureView view = textureView(ui);
					boolean ok = view != null && !view.isClosed() && !view.tex.isCube();
					if (!ok && view == null) {
						WebGpuDevice.warnOnce("texture '" + nameOf(ui, binding) + "' never set for " + pipeline.info.name() + "; bound a black texel");
					}
					WebGpuNatives.bindGroupTexture(binding, ok ? view.handle : device.dummyView.handle);
					if (ok) {
						view.boundInGroup = true;
						view.tex.boundInGroup = true;
						views.add(view);
					} else {
						device.dummyView.boundInGroup = true;
						device.dummyView.tex.boundInGroup = true;
					}
				}
			}
		}
		return new BindGroup(WebGpuNatives.bindGroupEnd(v.layout), buffers, views, samplers);
	}
}
