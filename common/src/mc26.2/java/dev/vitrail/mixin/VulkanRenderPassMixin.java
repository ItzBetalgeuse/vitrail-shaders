package dev.vitrail.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanRenderPass;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import dev.vitrail.Vitrail;
import dev.vitrail.pack.model.TargetName;
import dev.vitrail.render.ShadowCompare;
import dev.vitrail.render.WideSamplerSets;
import dev.vitrail.render.storage.StorageBuffers;
import dev.vitrail.render.storage.StorageImages;
import org.jspecify.annotations.Nullable;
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

import java.util.List;
import java.util.Set;

/**
 * Pushes a storage-image descriptor for pack images and colour targets named {@code colorimgN},
 * a 3D sampled view, and a storage-buffer descriptor for names {@link StorageImages} and
 * {@link StorageBuffers} hold, and the comparison sampler for a
 * shadow name the pipeline being drawn declared a comparison.
 * <p>
 * The game always writes a combined image sampler from a 2D {@code GpuTextureView}, and a
 * uniform buffer from a {@code GpuBufferSlice}. Complementary needs type 3 and a 3D view on
 * {@code voxel_img}, a 3D sampled view on {@code voxel_sampler}, and type 7 plus the VMA handle
 * on {@code blockDataBuffer}. The comparison is the same shape of gap: no {@code GpuSampler}
 * describes one, so {@link ShadowCompare} makes it in Vulkan's own terms and this walk puts its
 * handle under the names the pipeline registered when it was built.
 * <p>
 * And binds those same writes as an allocated set where the layout is one MoltenVK could not push,
 * for {@link WideSamplerSets}.
 */
@Mixin(VulkanRenderPass.class)
public abstract class VulkanRenderPassMixin {

	@Shadow
	protected VulkanRenderPipeline pipeline;

	@Shadow
	@Final
	private VulkanCommandEncoder encoder;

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
	private Object vitrail$entry(List<?> entries, int index, Operation<Object> original) {
		Object entry = original.call(entries, index);
		vitrail$syncPipeline();
		if (!this.vitrail$ours) {
			this.vitrail$name = null;
			this.vitrail$image = null;
			this.vitrail$buffer = null;
			this.vitrail$storageImage = false;
			return entry;
		}

		if (entry instanceof VulkanBindGroupLayout.Entry named) {
			String name = named.name();
			this.vitrail$name = name;
			VulkanBindGroupLayout.VulkanBindGroupEntryType type = named.type();
			if (type == VulkanBindGroupLayout.VulkanBindGroupEntryType.SAMPLED_IMAGE) {
				StorageImages.Bound img = StorageImages.bound(name);
				this.vitrail$image = img;
				this.vitrail$buffer = null;
				this.vitrail$storageImage = (img != null && img.storage())
						|| TargetName.imageIndex(name).isPresent();
			} else if (type == VulkanBindGroupLayout.VulkanBindGroupEntryType.UNIFORM_BUFFER) {
				this.vitrail$image = null;
				this.vitrail$buffer = StorageBuffers.bound(name);
				this.vitrail$storageImage = false;
			} else {
				this.vitrail$image = null;
				this.vitrail$buffer = null;
				this.vitrail$storageImage = false;
			}
		}

		return entry;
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
				&& this.pipeline != null && this.vitrail$compared.contains(this.vitrail$name)) {
			sampler = ShadowCompare.sampler(this.pipeline.device());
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

	@WrapOperation(method = "pushDescriptors", require = 1,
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
	 * included, where the pipeline's layout was created without the push flag. Every other draw,
	 * which on any machine but a Mac under such a pack is every draw, pushes as the game does.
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
			RenderPipeline info = this.pipeline == null ? null : this.pipeline.info();
			String namespace = info == null ? null : info.getLocation().getNamespace();
			this.vitrail$ours = namespace != null && (namespace.equals(Vitrail.MOD_ID)
					|| namespace.startsWith(Vitrail.MOD_ID + "_"));
			this.vitrail$compared = this.vitrail$ours ? ShadowCompare.compared(info) : Set.of();
			this.vitrail$setLayout = this.pipeline == null ? 0L : this.pipeline.layout().handle();
			this.vitrail$wideAllocated = WideSamplerSets.allocated(this.vitrail$setLayout);
		}
	}
}
