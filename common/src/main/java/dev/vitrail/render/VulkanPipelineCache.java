package dev.vitrail.render;

import dev.vitrail.Vitrail;
import dev.vitrail.glsl.DiskCacheStore;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ForkJoinPool;

/**
 * Shared, disk-persisted {@code VkPipelineCache} for graphics and compute pipelines on the active
 * Vulkan device.
 * <p>
 * Minecraft 26.3 and Vitrail's compute passes otherwise pass {@code VK_NULL_HANDLE} to
 * {@code vkCreateGraphicsPipelines} and {@code vkCreateComputePipelines}, forcing the Vulkan driver
 * to recompile SPIR-V to GPU ISA on every launch and across pipeline state variants. Vulkan's
 * pipeline cache header carries vendor, device, and driver UUIDs so stale or foreign blobs are
 * safely ignored by the driver.
 * <p>
 * {@code -Dvitrail.pipelineCache=false} disables the cache for diagnostics.
 */
public final class VulkanPipelineCache {

	private static final boolean ENABLED = Boolean.parseBoolean(
			System.getProperty("vitrail.pipelineCache", "true"));

	private static final String FILE_NAME = "pipeline-cache.bin";
	private static final String PART_SUFFIX = ".part";
	private static final long MAX_BYTES = 128L * 1024L * 1024L;

	private static final Object LOCK = new Object();

	private static volatile VkDevice owner;
	private static volatile long handle;
	private static volatile boolean dirty;
	private static volatile boolean flushing;

	private VulkanPipelineCache() {
	}

	/**
	 * Returns the shared {@code VkPipelineCache} handle for {@code device}, creating it lazily on
	 * first use, or {@code VK_NULL_HANDLE} when disabled or creation fails.
	 */
	public static long handle(VkDevice device) {
		if (!ENABLED || device == null) {
			return 0L;
		}

		if (owner == device && handle != 0L) {
			return handle;
		}

		synchronized (LOCK) {
			if (owner == device && handle != 0L) {
				return handle;
			}

			if (owner != null && handle != 0L) {
				VK12.vkDestroyPipelineCache(owner, handle, null);
				handle = 0L;
				owner = null;
			}

			long created = create(device);
			if (created != 0L) {
				owner = device;
				handle = created;
				dirty = false;
			}

			return created;
		}
	}

	/** Marks the cache as having received new compiled pipelines since the last disk flush. */
	public static void markDirty() {
		if (ENABLED && handle != 0L) {
			dirty = true;
		}
	}

	/**
	 * Persists the pipeline cache asynchronously on a background worker if new pipelines were
	 * created since the last flush (e.g. right after pack warmup completes).
	 */
	public static void flushAsync() {
		if (!ENABLED || !dirty || handle == 0L || flushing) {
			return;
		}

		flushing = true;
		ForkJoinPool.commonPool().execute(() -> {
			try {
				flush();
			} finally {
				flushing = false;
			}
		});
	}

	/** Persists the current pipeline cache data to disk atomically if dirty. */
	public static void flush() {
		if (!ENABLED || !dirty) {
			return;
		}

		byte[] bytes;
		Path file;
		synchronized (LOCK) {
			VkDevice device = owner;
			long cache = handle;
			if (device == null || cache == 0L || !dirty) {
				return;
			}

			file = cacheFile();
			if (file == null) {
				return;
			}

			bytes = readCacheBytes(device, cache);
			dirty = false;
		}

		if (bytes == null || bytes.length == 0) {
			return;
		}

		writeAtomically(file, bytes);
	}

	/**
	 * Flushes any pending pipeline cache updates to disk and destroys the Vulkan cache handle
	 * before the logical device is destroyed.
	 */
	public static void close(VkDevice device) {
		if (!ENABLED || device == null) {
			return;
		}

		byte[] bytes = null;
		Path file = null;
		synchronized (LOCK) {
			if (owner != device || handle == 0L) {
				return;
			}

			if (dirty) {
				file = cacheFile();
				if (file != null) {
					bytes = readCacheBytes(device, handle);
				}
				dirty = false;
			}

			VK12.vkDestroyPipelineCache(device, handle, null);
			handle = 0L;
			owner = null;
		}

		if (file != null && bytes != null && bytes.length > 0) {
			writeAtomically(file, bytes);
		}
	}

	private static long create(VkDevice device) {
		Path file = cacheFile();
		byte[] initial = readInitialBytes(file);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer ptr = stack.callocLong(1);
			if (initial != null && initial.length > 0) {
				ByteBuffer nativeData = MemoryUtil.memAlloc(initial.length);
				try {
					nativeData.put(initial).flip();
					VkPipelineCacheCreateInfo info = VkPipelineCacheCreateInfo.calloc(stack)
							.sType$Default()
							.pInitialData(nativeData);
					int result = VK12.vkCreatePipelineCache(device, info, null, ptr);
					if (result == VK12.VK_SUCCESS) {
						Vitrail.logger().info("Vulkan pipeline cache opened ({} KB loaded from {})",
								kilobytes(initial.length), file);
						return ptr.get(0);
					}
				} finally {
					MemoryUtil.memFree(nativeData);
				}
			}

			VkPipelineCacheCreateInfo emptyInfo = VkPipelineCacheCreateInfo.calloc(stack)
					.sType$Default();
			int result = VK12.vkCreatePipelineCache(device, emptyInfo, null, ptr);
			if (result != VK12.VK_SUCCESS) {
				Vitrail.logger().warn("Could not create Vulkan pipeline cache (VkResult {})",
						result);
				return 0L;
			}

			Vitrail.logger().info("Vulkan pipeline cache opened (cold)");
			return ptr.get(0);
		}
	}

	private static byte[] readCacheBytes(VkDevice device, long cache) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer sizePtr = stack.callocPointer(1);
			int query = VK12.vkGetPipelineCacheData(device, cache, sizePtr, null);
			if (query != VK12.VK_SUCCESS && query != VK12.VK_INCOMPLETE) {
				return null;
			}

			long size = sizePtr.get(0);
			if (size <= 0L || size > MAX_BYTES) {
				return null;
			}

			ByteBuffer buffer = MemoryUtil.memAlloc((int) size);
			try {
				sizePtr.put(0, size);
				int read = VK12.vkGetPipelineCacheData(device, cache, sizePtr, buffer);
				if (read != VK12.VK_SUCCESS && read != VK12.VK_INCOMPLETE) {
					return null;
				}

				int written = (int) Math.min(size, sizePtr.get(0));
				if (written <= 0) {
					return null;
				}

				byte[] bytes = new byte[written];
				buffer.limit(written);
				buffer.get(bytes);
				return bytes;
			} finally {
				MemoryUtil.memFree(buffer);
			}
		} catch (OutOfMemoryError e) {
			return null;
		}
	}

	private static byte[] readInitialBytes(Path file) {
		if (file == null) {
			return null;
		}

		try {
			if (!Files.isRegularFile(file)) {
				return null;
			}

			long size = Files.size(file);
			if (size <= 0L || size > MAX_BYTES) {
				return null;
			}

			return Files.readAllBytes(file);
		} catch (IOException | OutOfMemoryError e) {
			return null;
		}
	}

	private static void writeAtomically(Path file, byte[] bytes) {
		Path part = file.resolveSibling(FILE_NAME + "."
				+ Long.toHexString(Thread.currentThread().threadId()) + PART_SUFFIX);
		try {
			Files.createDirectories(file.getParent());
			Files.write(part, bytes);
			DiskCacheStore.move(part, file);
			Vitrail.logger().info("Vulkan pipeline cache saved ({} KB in {})",
					kilobytes(bytes.length), file);
		} catch (IOException e) {
			try {
				Files.deleteIfExists(part);
			} catch (IOException ignored) {
				// Best effort cleanup of partial file.
			}
		}
	}

	private static Path cacheFile() {
		try {
			return Vitrail.platform().gameDirectory().resolve(Vitrail.MOD_ID).resolve(FILE_NAME);
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static String kilobytes(int bytes) {
		return String.format(Locale.ROOT, "%.1f", bytes / 1024.0D);
	}
}
