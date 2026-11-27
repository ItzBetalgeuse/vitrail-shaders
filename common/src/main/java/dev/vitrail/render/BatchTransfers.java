package dev.vitrail.render;

import dev.vitrail.mixin.access.CommandEncoderAccessor;
import dev.vitrail.render.storage.GpuRecording;
import dev.vitrail.render.timing.PassTimings;

import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.textures.GpuTexture;
import org.joml.Vector4fc;

import java.util.List;

/**
 * Records independent texture copies or colour clears as a single Vulkan transfer batch with one
 * trailing narrow barrier, falling back to the game's public encoder only when the backend cannot
 * take the narrow road.
 */
final class BatchTransfers {

	private BatchTransfers() {
	}

	/**
	 * Copies level nought of every {@code (sources[i], destinations[i])} pair.
	 */
	static void copyAll(CommandEncoder encoder, List<GpuTexture> sources,
			List<GpuTexture> destinations) {
		int count = sources.size();
		if (count == 0) {
			return;
		}

		GraphicsApi.suspendLevelPass();
		GeometryHold.flush(() -> "a texture copy batch");
		GpuRecording.endPass(encoder);
		CommandEncoderBackend backend = ((CommandEncoderAccessor) encoder).vitrail$backend();
		if (backend instanceof MipmapCommands commands
				&& commands.vitrail$copyTextures(sources, destinations)) {
			for (int i = 0; i < count; i++) {
				PassTimings.censusCopy();
			}

			return;
		}

		for (int i = 0; i < count; i++) {
			GpuTexture source = sources.get(i);
			GpuTexture destination = destinations.get(i);
			encoder.copyTextureToTexture(source, destination, 0, 0, 0, 0, 0,
					destination.getWidth(0), destination.getHeight(0));
		}
	}

	/**
	 * Clears every mip level of every {@code (textures[i], colours[i])} pair.
	 */
	static void clearAll(CommandEncoder encoder, List<GpuTexture> textures,
			List<Vector4fc> colours) {
		int count = textures.size();
		if (count == 0) {
			return;
		}

		GraphicsApi.suspendLevelPass();
		GeometryHold.flush(() -> "a texture clear batch");
		GpuRecording.endPass(encoder);
		CommandEncoderBackend backend = ((CommandEncoderAccessor) encoder).vitrail$backend();
		if (backend instanceof MipmapCommands commands
				&& commands.vitrail$clearColorTextures(textures, colours)) {
			for (int i = 0; i < count; i++) {
				PassTimings.censusClear();
			}

			return;
		}

		for (int i = 0; i < count; i++) {
			encoder.clearColorTexture(textures.get(i), colours.get(i));
		}
	}
}
