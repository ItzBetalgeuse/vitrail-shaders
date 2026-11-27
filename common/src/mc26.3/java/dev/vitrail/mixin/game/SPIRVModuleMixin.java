package dev.vitrail.mixin.game;

import dev.vitrail.render.SamplerReach;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import org.lwjgl.util.spvc.Spvc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.nio.IntBuffer;
import java.util.List;

/**
 * Restricts a pack module's sampled-image reflection to statically active interface variables
 * directly on the SPIRV-Cross compiler {@code SPIRVModule.doReflection} already created, avoiding
 * a redundant native SPIR-V parse on every cold and cached module.
 */
@Mixin(SPIRVModule.class)
public abstract class SPIRVModuleMixin implements SamplerReach.Narrowable {

	@Unique
	private boolean vitrail$narrow;

	@Override
	public void vitrail$narrow() {
		this.vitrail$narrow = true;
	}

	@WrapOperation(method = "doReflection", require = 1,
			at = @At(value = "INVOKE",
					target = "Lcom/mojang/renderpearl/frontend/shaders/SPIRVModule;"
							+ "generateDescriptorList(JJLjava/nio/IntBuffer;I)Ljava/util/List;"))
	private List<SpvModule.Reflection.Descriptor> vitrail$reached(long compiler, long resources,
			IntBuffer spirv, int type, Operation<List<SpvModule.Reflection.Descriptor>> original) {
		if (!this.vitrail$narrow || type != Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE) {
			return original.call(compiler, resources, spirv, type);
		}

		int declared = SamplerReach.countSampledImages(resources);
		if (declared <= 0) {
			return original.call(compiler, resources, spirv, type);
		}

		long active = SamplerReach.activeResources(compiler, resources);
		List<SpvModule.Reflection.Descriptor> kept = original.call(compiler, active, spirv, type);
		SamplerReach.record(declared, kept.size());
		return kept;
	}
}
