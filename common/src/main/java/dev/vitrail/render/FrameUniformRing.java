package dev.vitrail.render;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.GpuDevice;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;

/**
 * Shared per-frame uniform buffer ring consolidating small per-program uniform blocks (geometry
 * programs, compute passes, and auxiliary engine passes) into a single {@link MappableRingBuffer}
 * chain.
 * <p>
 * Eliminates dozens of standalone ring buffers, {@code VkBuffer}/VMA allocations, and per-program
 * {@code GpuFence} rotations every frame. Each write claims an aligned slice from the active chunk
 * and never destroys a chunk mid-frame; if a frame exceeds the active chunk capacity, another chunk
 * is appended and kept alive alongside earlier chunks until shutdown.
 */
final class FrameUniformRing {

	/** Holds roughly 100-200 aligned shader uniform blocks in a single ring buffer. */
	private static final int DEFAULT_CHUNK_BYTES = 256 * 1024;

	private static final List<Chunk> CHUNKS = new ArrayList<>();
	private static int activeChunk;

	private FrameUniformRing() {
	}

	private static final class Chunk {

		private final MappableRingBuffer ring;
		private final int capacity;
		private int used;
		private GpuBuffer cachedBuffer;

		private Chunk(MappableRingBuffer ring, int capacity) {
			this.ring = ring;
			this.capacity = capacity;
		}

		private GpuBuffer currentBuffer() {
			if (this.cachedBuffer == null) {
				this.cachedBuffer = this.ring.currentBuffer();
			}

			return this.cachedBuffer;
		}

		private void rotateIfUsed() {
			if (this.used > 0) {
				this.used = 0;
				this.cachedBuffer = null;
				this.ring.rotate();
			}
		}

		private void close() {
			this.used = 0;
			this.cachedBuffer = null;
			this.ring.close();
		}
	}

	/**
	 * Allocates an aligned uniform buffer slice of {@code bytes} from the shared per-frame ring.
	 * The returned slice remains valid until the next {@link #rotate()} fences the current frame.
	 */
	static GpuBufferSlice allocate(GpuDevice device, int bytes) {
		int size = Math.max(16, bytes);
		int align = Math.max(16, device.getDeviceInfo().limits().minUniformOffsetAlignment());
		int stride = Mth.roundToward(size, align);

		while (activeChunk < CHUNKS.size()
				&& CHUNKS.get(activeChunk).used + stride > CHUNKS.get(activeChunk).capacity) {
			activeChunk++;
		}

		if (activeChunk == CHUNKS.size()) {
			GeometryHold.flush(() -> "allocating a shared uniform ring chunk");
			int capacity = Math.max(DEFAULT_CHUNK_BYTES,
					Mth.smallestEncompassingPowerOfTwo(stride * 2));
			int index = activeChunk;
			MappableRingBuffer ring = new MappableRingBuffer(
					() -> "Vitrail frame uniforms #" + index,
					GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, capacity);
			CHUNKS.add(new Chunk(ring, capacity));
		}

		Chunk chunk = CHUNKS.get(activeChunk);
		int offset = chunk.used;
		chunk.used = offset + stride;
		return chunk.currentBuffer().slice(offset, size);
	}

	/** Fences and rotates every chunk written during the frame, resetting allocation to chunk 0. */
	static void rotate() {
		for (int i = 0; i < CHUNKS.size(); i++) {
			CHUNKS.get(i).rotateIfUsed();
		}

		activeChunk = 0;
	}

	/** Destroys all underlying ring buffers at client shutdown. */
	static void close() {
		for (int i = 0; i < CHUNKS.size(); i++) {
			CHUNKS.get(i).close();
		}

		CHUNKS.clear();
		activeChunk = 0;
	}
}
