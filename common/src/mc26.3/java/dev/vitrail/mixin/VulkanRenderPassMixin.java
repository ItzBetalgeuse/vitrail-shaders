package dev.vitrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.vitrail.mixin.game.VulkanRenderPipelineAccessor;
import dev.vitrail.pack.model.TargetName;
import dev.vitrail.render.GraphicsApi;
import dev.vitrail.render.ShadowCompare;
import dev.vitrail.render.WideSamplerSets;
import dev.vitrail.render.storage.StorageBuffers;
import dev.vitrail.render.storage.StorageImages;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Pushes a draw's descriptors the way the pack's shaders declare them.
 * <p>
 * The 26.3 half of the 26.2 mixin of this name, over the same method, {@code pushDescriptors}, which
 * writes one descriptor per uniform the pipeline declares out of what the draw bound by name. A
 * storage buffer or image the engine serves was bound as a placeholder of the declared kind; here
 * each takes the handle the engine serves under its name, and the storage type
 * {@code VulkanRenderPipelineMixin} gave its binding. A shadow sampler the pack compares through
 * takes the comparison sampler, and a layout MoltenVK could not push is bound as an allocated set.
 * <p>
 * The one thing that moved is where the pipeline's description is found. The 26.2 backend pipeline
 * carried it; 26.3's does not, so {@code GraphicsApi} answers which description this engine
 * compiled a backend pipeline from, and a pipeline it did not compile compares nothing.
 */
@Mixin(VulkanRenderPass.class)
public abstract class VulkanRenderPassMixin {

	@Shadow
	protected VulkanRenderPipeline pipeline;

	@Shadow
	@Final
	private VulkanCommandEncoder encoder;

	@Shadow
	@Final
	private VulkanDevice device;

	/** The backend pipeline the cached descriptor metadata below answers for. */
	@Unique
	private @Nullable VulkanRenderPipeline vitrail$cachedFor;

	@Unique
	private boolean vitrail$ours;

	@Unique
	private Set<String> vitrail$compared = Set.of();

	@Unique
	private long vitrail$setLayout;

	@Unique
	private boolean vitrail$wideAllocated;

	/** Current uniform descriptor state inside {@code pushDescriptors}, avoiding ThreadLocal traffic. */
	@Unique
	private @Nullable String vitrail$name;

	@Unique
	private StorageImages.@Nullable Bound vitrail$image;

	@Unique
	private StorageBuffers.@Nullable Bound vitrail$buffer;

	@Unique
	private boolean vitrail$storageImage;

	@WrapOperation(method = "pushDescriptors", require = 1,
			at = @At(value = "INVOKE", target = "Ljava/util/List;get(I)Ljava/lang/Object;", ordinal = 0))
	private Object vitrail$entry(List<?> uniforms, int index, Operation<Object> original) {
		Object uniform = original.call(uniforms, index);
		vitrail$syncPipeline();
		if (!this.vitrail$ours) {
			this.vitrail$name = null;
			this.vitrail$image = null;
			this.vitrail$buffer = null;
			this.vitrail$storageImage = false;
			return uniform;
		}

		if (uniform instanceof BindGroupLayout.UniformDescription described) {
			String name = described.name();
			this.vitrail$name = name;
			UniformType type = described.type();
			if (type == UniformType.COMBINED_IMAGE_SAMPLER) {
				StorageImages.Bound img = StorageImages.bound(name);
				this.vitrail$image = img;
				this.vitrail$buffer = null;
				this.vitrail$storageImage = (img != null && img.storage())
						|| TargetName.imageIndex(name).isPresent();
			} else if (type == UniformType.UNIFORM_BUFFER) {
				this.vitrail$image = null;
				this.vitrail$buffer = StorageBuffers.bound(name);
				this.vitrail$storageImage = false;
			} else {
				this.vitrail$image = null;
				this.vitrail$buffer = null;
				this.vitrail$storageImage = false;
			}
		}

		return uniform;
	}

	@WrapOperation(method = "pushDescriptors", require = 1,
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VkDescriptorImageInfo$Buffer;imageView(J)"
							+ "Lorg/lwjgl/vulkan/VkDescriptorImageInfo$Buffer;"))
	private VkDescriptorImageInfo.Buffer vitrail$view(VkDescriptorImageInfo.Buffer info, long view,
			Operation<VkDescriptorImageInfo.Buffer> original) {
		StorageImages.Bound bound = this.vitrail$image;
		if (bound != null) {
			view = bound.view();
		}

		return original.call(info, view);
	}

	@WrapOperation(method = "pushDescriptors", require = 1,
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VkDescriptorImageInfo$Buffer;sampler(J)"
							+ "Lorg/lwjgl/vulkan/VkDescriptorImageInfo$Buffer;"))
	private VkDescriptorImageInfo.Buffer vitrail$sampler(VkDescriptorImageInfo.Buffer info,
			long sampler, Operation<VkDescriptorImageInfo.Buffer> original) {
		if (this.vitrail$storageImage) {
			sampler = 0L;
		} else if (!this.vitrail$compared.isEmpty() && this.vitrail$name != null
				&& this.vitrail$compared.contains(this.vitrail$name)) {
			sampler = ShadowCompare.sampler(this.device);
		}

		return original.call(info, sampler);
	}

	@WrapOperation(method = "pushDescriptors", require = 1,
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VkDescriptorBufferInfo$Buffer;buffer(J)"
							+ "Lorg/lwjgl/vulkan/VkDescriptorBufferInfo$Buffer;"))
	private VkDescriptorBufferInfo.Buffer vitrail$buffer(VkDescriptorBufferInfo.Buffer info,
			long buffer, Operation<VkDescriptorBufferInfo.Buffer> original) {
		StorageBuffers.Bound bound = this.vitrail$buffer;
		if (bound != null) {
			buffer = bound.buffer();
		}

		return original.call(info, buffer);
	}

	@WrapOperation(method = "pushDescriptors", require = 1,
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VkDescriptorBufferInfo$Buffer;range(J)"
							+ "Lorg/lwjgl/vulkan/VkDescriptorBufferInfo$Buffer;"))
	private VkDescriptorBufferInfo.Buffer vitrail$range(VkDescriptorBufferInfo.Buffer info,
			long range, Operation<VkDescriptorBufferInfo.Buffer> original) {
		StorageBuffers.Bound bound = this.vitrail$buffer;
		if (bound != null) {
			range = bound.range();
		}

		return original.call(info, range);
	}

	@WrapOperation(method = "pushDescriptors", require = 3,
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VkWriteDescriptorSet;descriptorType(I)"
							+ "Lorg/lwjgl/vulkan/VkWriteDescriptorSet;"))
	private VkWriteDescriptorSet vitrail$type(VkWriteDescriptorSet set, int type,
			Operation<VkWriteDescriptorSet> original) {
		if (this.vitrail$ours) {
			if (type == VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER && this.vitrail$storageImage) {
				type = VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
			} else if (type == VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
					&& this.vitrail$buffer != null) {
				type = VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
			}
		}

		return original.call(set, type);
	}

	/**
	 * Allocates and binds a set carrying the writes the push was handed, the rewrites above
	 * included, where the pipeline's layout was created without the push flag. Every other draw
	 * pushes as the game does.
	 */
	@WrapOperation(method = "pushDescriptors", require = 1,
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/KHRPushDescriptor;vkCmdPushDescriptorSetKHR("
							+ "Lorg/lwjgl/vulkan/VkCommandBuffer;IJI"
							+ "Lorg/lwjgl/vulkan/VkWriteDescriptorSet$Buffer;)V"))
	private void vitrail$pushOrBind(VkCommandBuffer commands, int bindPoint, long layout, int set,
			VkWriteDescriptorSet.Buffer writes, Operation<Void> original) {
		vitrail$syncPipeline();
		if (this.vitrail$wideAllocated) {
			WideSamplerSets.bind(this.encoder, commands, bindPoint, layout, set,
					this.vitrail$setLayout, writes);
			return;
		}

		original.call(commands, bindPoint, layout, set, writes);
	}

	@Unique
	private void vitrail$syncPipeline() {
		if (this.pipeline != this.vitrail$cachedFor) {
			this.vitrail$cachedFor = this.pipeline;
			RenderPipeline described = GraphicsApi.describing(this.pipeline);
			this.vitrail$ours = described != null;
			this.vitrail$compared = described == null ? Set.of() : ShadowCompare.compared(described);
			this.vitrail$setLayout = this.pipeline == null ? 0L
					: ((VulkanRenderPipelineAccessor) (Object) this.pipeline).vitrail$setLayout();
			this.vitrail$wideAllocated = WideSamplerSets.allocated(this.vitrail$setLayout);
		}
	}
}
