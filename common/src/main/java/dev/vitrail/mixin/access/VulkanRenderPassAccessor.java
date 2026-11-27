package dev.vitrail.mixin.access;

import com.mojang.blaze3d.vulkan.VulkanRenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes whether a closing Vulkan render pass had a depth attachment so the post-pass barrier can
 * omit depth stages and access masks on colour-only passes.
 */
@Mixin(VulkanRenderPass.class)
public interface VulkanRenderPassAccessor {

	@Accessor("hasDepth")
	boolean vitrail$hasDepth();
}
