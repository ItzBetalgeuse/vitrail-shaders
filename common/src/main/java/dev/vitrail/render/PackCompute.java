package dev.vitrail.render;

import dev.vitrail.cache.ModuleCache;
import dev.vitrail.glsl.PackProgram;
import dev.vitrail.glsl.SharedMemory;
import dev.vitrail.glsl.TranslatedUnit;
import dev.vitrail.mixin.access.CommandEncoderAccessor;
import dev.vitrail.mixin.access.GpuDeviceAccessor;
import dev.vitrail.mixin.access.VulkanCommandEncoderAccessor;
import dev.vitrail.pack.model.ProgramNames;
import dev.vitrail.pack.model.ProgramStage;
import dev.vitrail.pack.model.RenderStage;
import dev.vitrail.pack.model.TargetName;
import dev.vitrail.pack.model.TextureStage;
import dev.vitrail.pack.source.OpenedPack;
import dev.vitrail.pack.target.SamplerPlan;
import dev.vitrail.pack.target.TargetSchedule;
import dev.vitrail.pack.texture.CustomImages;
import dev.vitrail.render.storage.GpuRecording;
import dev.vitrail.render.storage.StorageBuffers;
import dev.vitrail.render.storage.StorageImages;
import dev.vitrail.render.timing.PassBarrier;
import dev.vitrail.uniform.ClipSpace;
import dev.vitrail.uniform.UniformCatalog;
import dev.vitrail.Vitrail;

import com.mojang.blaze3d.GpuDeviceLossException;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuDeviceBackend;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import com.mojang.blaze3d.vulkan.VulkanGpuSampler;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanUtils;
import net.minecraft.client.Minecraft;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pack's compute passes: the shadow computes, dispatched at the head of the frame, and the
 * computes hanging off a full screen pass, dispatched right before that pass.
 * <p>
 * The shadow computes run in the parity of the gbuffers that read what they propagate; the
 * volumes they read are the previous frame's shadow-geometry writes, one frame late like the
 * shadow map itself. Complementary's floodfill lives in {@code shadowcomp.csh}. Iris runs it
 * inside its shadow render ({@code ShadowRenderer.java:632-633}, the debug group and the
 * {@code compositeRenderer.renderAll()} under it), before its gbuffers in the SAME frame. Under
 * this engine's deferred shadow stage, the head of the frame is that moment's translation.
 * <p>
 * The chained computes, {@code deferred4_a.csh} for {@code deferred4}, run where Iris runs them:
 * in a loop right before their pass, with a memory barrier after ({@code CompositeRenderer.java:289-300}),
 * reading and storing the colour targets on the halves that pass reads. Photon builds its sky
 * lighting in one, and without it everything in shadow was black.
 * <p>
 * The Java facade has no compute, so the pipeline is built the way the storage probe was: shaderc
 * kind 2, push descriptors, and a storage image that is either the pack's own through VMA or a
 * colour target created with the usage for it.
 *
 * @see <a href="https://github.com/IrisShaders/Iris">Iris ComputeProgram, LGPL-3.0</a>
 */
final class PackCompute implements AutoCloseable {

	private static final int SHADERC_VULKAN_1_2 = 4202496;
	private static final int SHADERC_COMPUTE = 2;

	/**
	 * Stage token hashed into {@link ModuleCache}'s key for this road, and nowhere else. The
	 * game's compiler never sees a compute: shaderc kind, optimisation and target live only in
	 * {@link Pass#compileSpirv}. Naming those here keeps a later {@code ShaderType.COMPUTE}
	 * through {@code GlslCompiler} from serving this blob, or the other way around.
	 */
	private static final String MODULE_CACHE_STAGE = "COMPUTE/shaderc-opt2-vulkan1.2";

	/**
	 * A common ceiling on a pushed descriptor set, the same one the graphics side carries in
	 * {@link PackPass}. Nothing in the game asks the device for its own, so a dispatch past this
	 * is named and still made: the failure, if it comes, is a driver error that the line makes
	 * readable.
	 */
	private static final int PUSH_DESCRIPTORS = 32;

	/** The pattern of a colour target written as an image, {@code colorimg4} for {@code colortex4}. */
	private static final Pattern COLOUR_IMAGE = Pattern.compile("\\bcolorimg(\\d+)\\b");

	/** The shadow computes, dispatched at the head of the frame. */
	private final List<Pass> passes;

	/**
	 * The computes hanging off a full screen pass, by that pass, each list in letter order. Iris
	 * dispatches them right before the pass ({@code CompositeRenderer.java:289-300}, the loop over
	 * {@code compositePass.computes} with a memory barrier after), and so does the chain here.
	 */
	private final Map<String, List<Pass>> chained;

	/**
	 * The same, by the program they hang off, for the programs this place draws no pass for: the
	 * pack ships less than both halves of the program, or it switched the program off itself.
	 * Nothing draws them, so there is no pass to run these before and they are dispatched at that
	 * program's own moment in the frame, which is where Iris runs them: a stage entry with computes
	 * and no valid source becomes a pass of computes alone, at its own index of the stage
	 * ({@code CompositeRenderer.java:137-145}), dispatched and barriered like any other and then
	 * skipped before the draw ({@code :304-307}).
	 */
	private final Map<String, List<Pass>> alone;

	/** The targets some compute writes as {@code colorimgN}, which are created writable for it. */
	private final Set<Integer> storageTargets;

	private boolean announced;

	/** The passes whose computes have been announced once, which is once per pass and not per frame. */
	private final Set<String> announcedChains = new LinkedHashSet<>();

	private PackCompute(List<Pass> passes, Map<String, List<Pass>> chained,
			Map<String, List<Pass>> alone, Set<Integer> storageTargets) {
		this.passes = List.copyOf(passes);
		this.chained = Map.copyOf(chained);
		this.alone = Map.copyOf(alone);
		this.storageTargets = Set.copyOf(storageTargets);
	}

	static PackCompute none() {
		return new PackCompute(List.of(), Map.of(), Map.of(), Set.of());
	}

	/** The targets to create writable from a compute, read before the first allocation. */
	Set<Integer> storageTargets() {
		return this.storageTargets;
	}

	/** Whether any compute hangs off that full screen pass. */
	boolean hangsOff(String program) {
		return this.chained.containsKey(program);
	}

	/**
	 * Whether a compute hanging off a full screen pass samples {@code centerDepthSmooth}, keyed
	 * like the passes on the declaration surviving the translation. Such a compute is handed the
	 * texel the same way its pass is, so a chain whose only reader is one has to fold it the same
	 * way: Iris arms the fold from its compute builder as it does from a composite
	 * ({@code pipeline/CompositeRenderer.java:470}).
	 * <p>
	 * The shadow computes do not count. They run at the head of the frame, before the opaque
	 * world whose depth the fold takes exists, and Iris hands them no such sampler at all: its
	 * shadow builder ({@code pipeline/IrisRenderingPipeline.java:544},
	 * {@code createShadowComputes}) gives them the targets, the custom textures and images, the
	 * level samplers, the noise and the shadow set, and the centre depth is bound nowhere but in
	 * the composite and final builders. A shadow compute declaring the name reads here what the
	 * fold last left, or white where nothing arms it, which is nearer what it reads under Iris
	 * than a fold of its own would be.
	 */
	boolean readsCenterDepth() {
		return readsCenterDepth(this.chained) || readsCenterDepth(this.alone);
	}

	private static boolean readsCenterDepth(Map<String, List<Pass>> computes) {
		for (List<Pass> passes : computes.values()) {
			for (Pass pass : passes) {
				for (TranslatedUnit.Uniform sampler : pass.compute.loaded().program().samplers()) {
					if (sampler.name().equals(SamplerPlan.centerDepth())) {
						return true;
					}
				}
			}
		}

		return false;
	}

	/**
	 * Reads every compute the pack ships and the plan kept, out of the opening the load already
	 * holds: the shadow computes for the head of the frame, and the computes hanging off a pass of
	 * the chain for the moment before that pass.
	 * <p>
	 * The opening is handed in and not taken here, and this loop is why it matters: read a program
	 * at a time from a pack path, each turn mounted the archive again and walked every source file
	 * of it to rebuild the same index of the same settings, so a pack with four computes paid for
	 * four whole readings of itself to translate four files.
	 *
	 * @param running the programs the chain draws, which is where a chained compute can hang
	 * @param passing the programs this place draws no pass for, the pack having shipped less than
	 *                both halves of them or switched them off itself. They draw nothing and so have
	 *                no pass to hang a compute off; their computes are kept all the same and
	 *                dispatched at that program's own moment in the frame, as Iris runs them
	 *                ({@code CompositeRenderer.java:137-145}). Asked before {@code running}, since a
	 *                program shipped with one half only is in both. A program in neither set has its
	 *                computes left where they were, and the plan's notes carry the reason
	 */
	static PackCompute load(OpenedPack pack, String place, List<String> computes, int load,
			UniformCatalog shadowCatalog, UniformCatalog chainCatalog, Set<String> running,
			Set<String> passing) {
		List<Pass> passes = new ArrayList<>();
		Map<String, List<Pass>> chained = new LinkedHashMap<>();
		Map<String, List<Pass>> alone = new LinkedHashMap<>();
		Set<Integer> storageTargets = new LinkedHashSet<>();
		for (String name : computes) {
			boolean shadow = ProgramNames.shadowComposite(ProgramNames.familyOf(name));
			Optional<String> base = ProgramNames.computeBase(name);
			// Setup has no moment in this frame yet. The plan already names it.
			if (!shadow && base.isEmpty()) {
				continue;
			}

			// A program the place merely draws no pass for was never asked about: it is the
			// reference's own invalid source, and its computes run there, so they run here. What is
			// left over is a program taken out of the frame on purpose, by the pass filter at the
			// user's ask or by this engine refusing a sampler it cannot bind, and a final nothing
			// draws, whose computes the reference builds with the final and never without it. The
			// plan tells the three apart in its notes; here they take the same road.
			boolean standalone = !shadow && passing.contains(base.get());
			if (!shadow && !standalone && !running.contains(base.get())) {
				Vitrail.logger().warn("compute {} is not dispatched: nothing of this chain runs {}, "
						+ "and the plan's notes say what took it out", name, base.get());
				continue;
			}

			String path = place.isEmpty() ? name : place + "/" + name;
			try {
				Optional<PackProgram.Compute> compute = PackProgram.loadCompute(pack, path);
				if (compute.isEmpty()) {
					continue;
				}

				List<String> unusable = StorageImages.unusableViews(compute.get().loaded().program()
						.samplers().stream().map(TranslatedUnit.Uniform::name).toList());
				if (!unusable.isEmpty()) {
					Vitrail.logger().warn("compute {} is not dispatched: it reads {} through a view "
							+ "this device cannot sample and store in that format", path, unusable);
					continue;
				}

				// Ahead of the roads parting and once for the program: any of the three can be
				// missing a word, and a word means the same on all of them, that the directive it
				// belongs to is read as absent. What that absence costs is the size said below.
				// Said here rather than beside a size, where a word off a road the dispatch never
				// took would read as the reason for a size that was read correctly.
				List<String> unread = compute.get().unresolved();
				if (!unread.isEmpty()) {
					Vitrail.logger().info("compute {} reads no number for {}, so that directive "
							+ "counts as absent", path, String.join(", ", unread));
				}

				// Left undispatched rather than dispatched at a guessed size. A program on one of
				// the screen roads is sized by dividing the screen by its own local size, and a
				// local size this engine cannot read as a number would have to be invented: read
				// as one where the shader means sixteen, the guess asks for a group per pixel and
				// stalls the frame instead of drawing it wrong.
				if (!compute.get().sized()) {
					Vitrail.logger().warn("compute {} is not dispatched: it leaves its work "
							+ "group count to the engine and writes its local size as something "
							+ "other than a number, so how much work it asks for cannot be read",
							path);
					continue;
				}

				Pass pass = new Pass(compute.get(), shadow ? shadowCatalog : chainCatalog, load,
						path, shadow ? null : base.get());
				if (shadow) {
					passes.add(pass);
					Vitrail.logger().info("Loaded shadow compute {} ({})", path, sizing(compute.get()));
				} else if (standalone) {
					alone.computeIfAbsent(base.get(), _ -> new ArrayList<>()).add(pass);
					storageTargets.addAll(colourImagesOf(compute.get()));
					Vitrail.logger().info("Loaded compute {} at the moment of {}, which draws "
							+ "nothing here ({})", path, base.get(), sizing(compute.get()));
				} else {
					chained.computeIfAbsent(base.get(), _ -> new ArrayList<>()).add(pass);
					storageTargets.addAll(colourImagesOf(compute.get()));
					Vitrail.logger().info("Loaded compute {} before {} ({})", path, base.get(),
							sizing(compute.get()));
				}

				// The one binding the pack's own text cannot be read for, said here for a compute
				// as PackPass.describe says it for a pass. Past all three roads rather than on one
				// of them, and once per program: a compute of a full screen family takes the
				// default whether or not the program it hangs off draws anything, and Pegasus,
				// whose prepare stage is four computes and no pass, would never have said so.
				List<String> defaulted = compute.get().loaded().samplers().defaulted();
				if (!defaulted.isEmpty()) {
					Vitrail.logger().info("{} reads {} by default under {}", path,
							TargetName.canonical(SamplerPlan.DEFAULT_TARGET),
							String.join(", ", defaulted));
				}
			} catch (IOException | RuntimeException e) {
				Vitrail.logger().warn("compute {} could not be translated: {}", path, e.toString());
			}
		}

		chained.values().forEach(list -> list.sort(
				Comparator.comparing(pass -> ProgramNames.computeLetter(pass.name))));
		alone.values().forEach(list -> list.sort(
				Comparator.comparing(pass -> ProgramNames.computeLetter(pass.name))));

		return new PackCompute(passes, chained, alone, storageTargets);
	}

	/** The colour targets a compute names as an image, read off its translated text. */
	private static Set<Integer> colourImagesOf(PackProgram.Compute compute) {
		Set<Integer> indices = new LinkedHashSet<>();
		TranslatedUnit unit = compute.loaded().program().stages().get(ProgramStage.COMPUTE);
		if (unit == null) {
			return indices;
		}

		Matcher matcher = COLOUR_IMAGE.matcher(unit.text());
		while (matcher.find()) {
			indices.add(Integer.parseInt(matcher.group(1)));
		}

		return indices;
	}

	/**
	 * Dispatches the computes hanging off that full screen pass, right before it, as Iris does.
	 * Nothing happens for a pass with none, which is every pass of most packs.
	 *
	 * @param step    the halves that pass reads and writes, which is where its computes read a
	 *                colour target from and write one to: Iris binds both the sampler and the
	 *                image on the flipped state of that moment
	 *                ({@code IrisImages.addRenderTargetImages})
	 * @param depth   what that pass reads as {@code depthtex0}, already in the pack's own window,
	 *                and so what its computes read under the same name: Iris hands a compute the
	 *                three depth names of the pass it hangs off through the same
	 *                {@code IrisSamplers.addCompositeSamplers} call
	 *                ({@code pipeline/CompositeRenderer.java:462} against {@code :406}), and the
	 *                far terrain's through the same {@code addRenderTargetSamplers}
	 *                ({@code :454} against {@code :398})
	 * @param distant what that pass reads as {@code dhDepthTex0}, on the same split, or null for
	 *                the far plane on the frames the pack drew no far terrain
	 */
	int dispatchBefore(String program, CommandEncoder encoder, GpuDevice device, PackValues values,
			ColorTargets targets, TargetSchedule.Bound step, GpuTextureView depth,
			GpuTextureView distant, int width, int height) {
		return dispatchChain(this.chained.get(program), program, encoder, device, values, targets,
				step, depth, distant, width, height);
	}

	/**
	 * Dispatches the computes hanging off a program this place draws no pass for, at the moment
	 * that program would have run, which is what Iris does with them. Nothing happens for a name
	 * with none, which is every name of nearly every pack.
	 * <p>
	 * The same road as a chained dispatch and deliberately so: Iris builds one kind of compute for
	 * both and runs them in the same loop, the only difference being that the pass around them
	 * draws nothing and is left where the others set their state up
	 * ({@code CompositeRenderer.java:304-307}). What is not the same is where the halves come from,
	 * and the caller answers that: {@link TargetSchedule#passing} rather than the step of a pass,
	 * since there is no pass.
	 */
	int dispatchAlone(String program, CommandEncoder encoder, GpuDevice device, PackValues values,
			ColorTargets targets, TargetSchedule.Bound step, GpuTextureView depth,
			GpuTextureView distant, int width, int height) {
		return dispatchChain(this.alone.get(program), program, encoder, device, values, targets,
				step, depth, distant, width, height);
	}

	/** The programs {@link #dispatchAlone} answers for, which the chain has to find a moment for. */
	Set<String> standingAlone() {
		return this.alone.keySet();
	}

	private int dispatchChain(List<Pass> attached, String program, CommandEncoder encoder,
			GpuDevice device, PackValues values, ColorTargets targets, TargetSchedule.Bound step,
			GpuTextureView depth, GpuTextureView distant, int width, int height) {
		if (attached == null || attached.isEmpty()) {
			return 0;
		}

		// The hold first, as the head-of-frame dispatch does: the first pass of a chain half can
		// still have the geometry's render pass object open over it, and ending the pass
		// underneath would leave that object to close a pass the encoder no longer has.
		GeometryHold.flush(() -> "the compute dispatch at " + program);
		GpuRecording.endPass(encoder);
		VulkanCommandEncoder recorder = recorder(encoder);
		VulkanDevice vulkan = vulkan(device);
		if (recorder == null || vulkan == null) {
			return 0;
		}

		VkCommandBuffer commands = ((VulkanCommandEncoderAccessor) recorder).vitrail$commandBuffer();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			beforeChainCompute(commands, stack);
		}

		boolean previousDispatched = false;
		int writtenColours = 0;
		for (Pass pass : attached) {
			try {
				if (pass.dispatch(vulkan, recorder, commands, values, targets, width, height, step,
						depth, distant, previousDispatched)) {
					previousDispatched = true;
					writtenColours |= pass.writtenColourMask;
				}
			} catch (GpuDeviceLossException e) {
				throw e;
			} catch (RuntimeException e) {
				if (pass.failed.add(e.toString())) {
					Vitrail.logger().warn("compute {} failed: {}", pass.path, e.toString());
				}
			}
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			afterChainCompute(commands, stack);
		}

		if (this.announcedChains.add(program)) {
			Vitrail.logger().info("Dispatched {} compute pass(es) at {}", attached.size(), program);
		}

		return writtenColours;
	}

	void dispatch(PackValues values, ColorTargets targets) {
		// A frame the targets refused is one no pass of the chain draws, and this dispatch runs
		// ahead of the call that would refuse it again, and of the first call of all after a
		// load: a compute pushed here would be handed names nothing stands behind, each thrown
		// and said once, over a frame nothing reads.
		if (this.passes.isEmpty() || !targets.usable()) {
			return;
		}

		GpuDevice device = RenderSystem.tryGetDevice();
		if (device == null) {
			return;
		}

		CommandEncoder encoder = device.createCommandEncoder();
		// The hold first, and through its own door: it keeps a RenderPass OBJECT open across
		// draws, so ending the pass underneath it would leave that object to close a pass the
		// encoder no longer has, which is a crash at the next flush and not here.
		GeometryHold.flush(() -> "the shadow compute dispatch");
		GpuRecording.endPass(encoder);
		VulkanCommandEncoder recorder = recorder(encoder);
		VulkanDevice vulkan = vulkan(device);
		if (recorder == null || vulkan == null) {
			return;
		}

		VkCommandBuffer commands = ((VulkanCommandEncoderAccessor) recorder).vitrail$commandBuffer();
		values.convention(ClipSpace.FORWARD);
		values.modelView(null, null);
		values.projection(null);
		values.passColour(null);
		values.renderStage(RenderStage.NONE);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			afterShadowGeometry(commands, stack);
		}

		// Asked of the game and not of ColorTargets, which is the same number one frame late or
		// nought on the first. ColorTargets.screenWidth is only written by its ensure(), which
		// runs inside the world render, while this dispatch is placed at the head of the frame
		// before any of it: on the first frame after a pack loads the fields are still nought,
		// which is a dispatch of no groups at all, and every resize afterwards would size a frame
		// by the window it had before. Iris asks the same object at the same moment,
		// ShadowCompositeRenderer.java:213-214.
		Minecraft minecraft = Minecraft.getInstance();
		RenderTarget main = minecraft == null ? null : minecraft.gameRenderer.mainRenderTarget();
		int width = main == null ? 0 : main.width;
		int height = main == null ? 0 : main.height;
		boolean previousDispatched = false;
		for (Pass pass : this.passes) {
			try {
				if (pass.dispatch(vulkan, recorder, commands, values, targets, width, height, null,
						null, null, previousDispatched)) {
					previousDispatched = true;
				}
			} catch (GpuDeviceLossException e) {
				throw e;
			} catch (RuntimeException e) {
				if (pass.failed.add(e.toString())) {
					Vitrail.logger().warn("shadow compute {} failed: {}", pass.path, e.toString());
				}
			}
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			afterCompute(commands, stack);
		}

		if (!this.announced) {
			this.announced = true;
			Vitrail.logger().info("Dispatched {} shadow compute pass(es) at the head of the frame",
					this.passes.size());
		}
	}

	/**
	 * Frees every pass this load built: the shadow computes, the ones hanging off a full screen
	 * pass, and the ones dispatched at the moment of a program this place draws no pass for.
	 * <p>
	 * A pass holds a shader module, a descriptor set layout, a pipeline layout, a pipeline, a ring
	 * of uniform buffers, and on MoltenVK the buffer its shared variables were moved into when it
	 * has one. {@link Pass#destroy} queues the module, both layouts, the pipeline and that buffer
	 * on {@link GpuRecording#destroyLater}, and {@link Pass#close} queues the ring there
	 * as well rather than closing it where it stands, since this is not a quiet moment: every
	 * error path of a frame calls {@link PackChain#release} in the middle of one, after the chain
	 * has dispatched these computes, so a pass is closed while frames that still name its objects
	 * are in flight.
	 * <p>
	 * Every container of passes declared above has to be named here, and one added later has to be
	 * added here with it: {@link Pass} is private to this class, so a pass this method does not
	 * reach is a pass nothing can reach, and it lives until the process ends.
	 */
	@Override
	public void close() {
		this.passes.forEach(Pass::close);
		this.chained.values().forEach(list -> list.forEach(Pass::close));
		this.alone.values().forEach(list -> list.forEach(Pass::close));
	}

	private static VulkanCommandEncoder recorder(CommandEncoder encoder) {
		return ((CommandEncoderAccessor) encoder).vitrail$backend() instanceof VulkanCommandEncoder vulkan
				? vulkan
				: null;
	}

	private static VulkanDevice vulkan(GpuDevice device) {
		GpuDeviceBackend backend = ((GpuDeviceAccessor) device).vitrail$backend();
		return backend instanceof VulkanDevice found ? found : null;
	}

	/**
	 * What sizes this program's dispatch, in the pack's own terms. Only the count a pack writes
	 * out for itself is a number before the frame runs: the two roads that go by the screen are
	 * settled at the size the frame is drawn at, so what is named here is the road and the tile of
	 * pixels one group of it covers.
	 */
	private static String sizing(PackProgram.Compute compute) {
		if (compute.fixed()) {
			return compute.groupsX() + "x" + compute.groupsY() + "x" + compute.groupsZ() + " groups";
		}

		String covered = compute.relative()
				? compute.renderX() + " by " + compute.renderY() + " of the screen"
				: "the whole screen";
		return covered + ", " + compute.localX() + "x" + compute.localY() + " pixels to a group";
	}

	/**
	 * The views the engine serves a pack program under these names, for a compute that samples
	 * them. White where a map is not there, for the same reason the passes answer white: it is
	 * the far plane in the pack's window, so a lookup that finds nothing reads "nothing between
	 * here and the light" rather than a world in its own shadow.
	 */
	private static GpuTextureView engineView(ColorTargets targets, String name) {
		ShadowTargets shadow = targets.shadow();
		return switch (name) {
			case "noisetex" -> targets.noise();
			// The HW spelling reads the same image as its plain twin, which is the whole of what
			// SEPARATE_HARDWARE_SAMPLERS asks for. A compute makes every comparison in arithmetic
			// whatever the pack declared, so nothing but the name reaches this line.
			case "shadowtex0", "shadowtex0HW" ->
					orWhite(targets, shadow == null ? null : shadow.depth());
			case "shadowtex1", "shadowtex1HW" ->
					orWhite(targets, shadow == null ? null : shadow.depthWithoutTranslucents());
			// Every name SamplerPlan reads as a shadow colour, the bare shadowcolor with them, and
			// the white stand-in for one no program of the place named. That is the rule a full
			// screen pass follows for the same names (PackPass.java:640), and the ceiling is not
			// consulted here because it does not have to be: a buffer the pack may not reach was
			// never allocated, so colour() answers null for it and white is what the compute reads,
			// exactly as it does for a buffer nothing has written.
			//
			// White covers one more case than it should, and that is a divergence rather than a
			// rule: which shadow buffers get allocated is read off the FRAGMENT stages of the place
			// alone (TargetPlan.read fills shadowNamed there and nowhere else), so a shadowcolor
			// that only a COMPUTE of the place names is never seen, and this hands the compute
			// white for a buffer the pack does mean to read. Iris opens it from the compute itself,
			// addShadowSamplers calling createIfEmpty for each shadowcolor the program declares, on
			// the compute path as on the composite one (CompositeRenderer.java:465,
			// samplers/IrisSamplers.java:156-164). Nothing of the corpus asks for it: every
			// shadowcolor a compute of it names is named by a fragment stage of the same place too.
			default -> SamplerPlan.isShadowColour(name)
					? orWhite(targets, shadow == null ? null : shadow.colour(SamplerPlan.shadowColour(name)))
					: null;
		};
	}

	private static GpuTextureView orWhite(ColorTargets targets, GpuTextureView view) {
		return view == null ? targets.white() : view;
	}

	/**
	 * Resolves the Vulkan sampler handle for a pre-classified compute descriptor entry. Static
	 * sampler kinds are cached on the entry; shadow depth queries the shadow map's current mipmap
	 * state directly without repeating plan map lookups.
	 */
	private static long samplerFor(ColorTargets targets, Pass.PreparedEntry entry) {
		if (!entry.shadowDepth) {
			return entry.staticSampler;
		}

		ShadowTargets shadow = targets.shadow();
		FilterMode filter = shadow.depthFilter(entry.shadowWithoutTranslucents);
		boolean mipmaps = shadow.depthMipmapped(entry.shadowWithoutTranslucents);
		return ((VulkanGpuSampler) PackPass.sampler(false, filter, mipmaps)).vkSampler();
	}

	/**
	 * Makes the shadow fragment {@code imageStore} into voxel volumes visible to
	 * {@code shadowcomp}'s {@code texelFetch} of the same images. The game's barrier is
	 * compute-to-compute storage only, which does not cover a sampled read of a volume the
	 * geometry just wrote.
	 */
	private static void afterShadowGeometry(VkCommandBuffer commands, MemoryStack stack) {
		if (PassBarrier.full()) {
			VulkanCommandEncoder.memoryBarrier(commands, stack);
			return;
		}

		shaderBarrier(commands, stack,
				VK13.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT
						| VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
						| VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT,
				VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
						| VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
						| VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
				VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
						| VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT);
	}

	/**
	 * Makes the floodfill {@code imageStore} visible to the next frame's gbuffers, which sample
	 * those volumes as {@code sampler3D}.
	 */
	private static void afterCompute(VkCommandBuffer commands, MemoryStack stack) {
		shaderBarrier(commands, stack, VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
				VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
				VK13.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT
						| VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
						| VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT,
				VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
						| VK13.VK_ACCESS_2_TRANSFER_READ_BIT
						| VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
	}

	/**
	 * Makes what the passes before this point drew, colour writes and storage writes alike, visible
	 * to a compute that samples or stores it. The render pass has already closed on the game's own
	 * barrier, which orders graphics against graphics; this names the compute stage as the reader.
	 */
	private static void beforeChainCompute(VkCommandBuffer commands, MemoryStack stack) {
		if (PassBarrier.full()) {
			VulkanCommandEncoder.memoryBarrier(commands, stack);
			return;
		}

		shaderBarrier(commands, stack,
				VK13.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT
						| VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT,
				VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
						| VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
						| VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
				VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
	}

	/**
	 * Makes a compute's image stores visible to the pass that follows, which samples them, and to
	 * the attachment writes a later pass makes to the same target. Iris's memory barrier after its
	 * loop, {@code CompositeRenderer.java:297}: image access, texture fetch and shader storage.
	 */
	private static void afterChainCompute(VkCommandBuffer commands, MemoryStack stack) {
		shaderBarrier(commands, stack, VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
				VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
				VK13.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT
						| VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
						| VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT,
				VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
						| VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT
						| VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
						| VK13.VK_ACCESS_2_TRANSFER_READ_BIT
						| VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
	}

	/**
	 * Orders storage writes of one compute pass before the reads or writes of the next compute
	 * pass in the same dispatch list, without stalling the rest of the pipeline.
	 */
	private static void betweenComputes(VkCommandBuffer commands, MemoryStack stack) {
		if (PassBarrier.full()) {
			VulkanCommandEncoder.memoryBarrier(commands, stack);
			return;
		}

		shaderBarrier(commands, stack,
				VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
				VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
				VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
				VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_READ_BIT
						| VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT);
	}

	private static void shaderBarrier(VkCommandBuffer commands, MemoryStack stack, long srcStage,
			long srcAccess, long dstStage, long dstAccess) {
		VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
		barrier.srcStageMask(srcStage);
		barrier.srcAccessMask(srcAccess);
		barrier.dstStageMask(dstStage);
		barrier.dstAccessMask(dstAccess);
		VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default();
		dependency.pMemoryBarriers(barrier);
		KHRSynchronization2.vkCmdPipelineBarrier2KHR(commands, dependency);
	}

	private static final class Pass {

		private final PackProgram.Compute compute;
		private final PackUniforms uniforms;
		private final String path;
		private final String name;

		/** The full screen pass this compute hangs off, or null for a shadow compute. */
		private final String program;

		/**
		 * Which stage a {@code texture.<stage>.<sampler>} line has to name for this compute to read
		 * the file behind it. A shadow compute is the {@code shadowcomp} stage by construction: it
		 * hangs off no pass, so there is nothing else it could be.
		 */
		private final TextureStage textureStage;

		private final String label;
		private final Set<String> failed = new LinkedHashSet<>();
		private GpuBufferSlice blockSlice;
		private long shaderModule;
		private long setLayout;
		/** Whether the set layout lost its push flag to {@link WideSamplerSets}. */
		private boolean allocatedSets;
		private long pipelineLayout;
		private long pipeline;
		private List<ComputeShader.Binding> entries = List.of();
		private PreparedEntry[] prepared = new PreparedEntry[0];
		private boolean usesUniformBuffer;
		private int writtenColourMask;
		private boolean compiled;
		private int lastWidth = -1;
		private int lastHeight = -1;
		private int groupsX;
		private int groupsY;
		private int groupsZ;

		private enum EntryKind {
			SHARED_BUFFER,
			STORAGE_BUFFER,
			UNIFORM_BUFFER,
			COLOUR_IMAGE,
			COLORTEX,
			DEPTH,
			DISTANT_DEPTH,
			CENTER_DEPTH,
			OTHER_IMAGE
		}

		private static final class PreparedEntry {

			final String name;
			final EntryKind kind;
			final int targetIndex;
			final SamplerPlan.Binding binding;
			final boolean noise;
			final boolean shadowDepth;
			final boolean shadowWithoutTranslucents;
			final boolean shadowColour;
			final boolean packTextureFailed;
			final boolean defaulted;

			ColorTargets cachedTargets;
			ColorTargets.PackSource packSource;
			long packSampler;
			ColorTargets.PackSource defaultedSource;
			long defaultedPackSampler;
			long staticSampler;
			boolean colortexLodRead;
			long colortexFlatSampler;
			long colortexMipSampler;

			PreparedEntry(String name, EntryKind kind, int targetIndex, SamplerPlan.Binding binding,
					SamplerPlan samplers) {
				this.name = name;
				this.kind = kind;
				this.targetIndex = targetIndex;
				this.binding = binding;
				this.noise = "noisetex".equals(name);
				this.shadowDepth = binding != null && binding.kind() == SamplerPlan.Kind.SHADOW_DEPTH;
				this.shadowWithoutTranslucents = this.shadowDepth
						&& samplers.withoutTranslucents(name);
				this.shadowColour = binding != null && binding.kind() == SamplerPlan.Kind.SHADOW_COLOUR;
				this.packTextureFailed = binding != null
						&& binding.kind() == SamplerPlan.Kind.PACK_TEXTURE && !binding.defaulted();
				this.defaulted = binding != null && binding.defaulted();
			}

			void ensureCached(ColorTargets targets, TextureStage textureStage, String program) {
				if (this.cachedTargets == targets) {
					return;
				}

				this.cachedTargets = targets;
				this.packSource = targets.packSource(textureStage, this.name);
				this.packSampler = this.packSource == null ? 0L
						: ((VulkanGpuSampler) PackPass.sampler(this.packSource.repeat(),
								this.packSource.filter(), this.packSource.mipmaps())).vkSampler();
				if (this.defaulted) {
					String screen = TargetName.canonical(SamplerPlan.DEFAULT_TARGET);
					this.defaultedSource = targets.packSource(textureStage, screen);
					this.defaultedPackSampler = this.defaultedSource == null ? 0L
							: ((VulkanGpuSampler) PackPass.sampler(this.defaultedSource.repeat(),
									this.defaultedSource.filter(),
									this.defaultedSource.mipmaps())).vkSampler();
				} else {
					this.defaultedSource = null;
					this.defaultedPackSampler = 0L;
				}

				if (this.noise) {
					this.staticSampler = ((VulkanGpuSampler) PackPass.sampler(true,
							FilterMode.LINEAR, false)).vkSampler();
				} else if (this.shadowColour) {
					this.staticSampler = ((VulkanGpuSampler) PackPass.sampler(false,
							FilterMode.LINEAR, false)).vkSampler();
				} else if (!this.shadowDepth) {
					this.staticSampler = ((VulkanGpuSampler) PackPass.sampler(false,
							PackPass.customImageFilter(this.name), false)).vkSampler();
				}

				int colortexIndex = this.kind == EntryKind.COLORTEX ? this.targetIndex
						: (this.defaulted && this.binding.kind() == SamplerPlan.Kind.COLORTEX
								? SamplerPlan.DEFAULT_TARGET : -1);
				if (colortexIndex >= 0) {
					this.colortexLodRead = program != null
							&& targets.lodReads(program).contains(colortexIndex);
					FilterMode filter = targets.filter(colortexIndex);
					this.colortexFlatSampler = ((VulkanGpuSampler) PackPass.sampler(false,
							filter, false)).vkSampler();
					this.colortexMipSampler = ((VulkanGpuSampler) PackPass.sampler(false,
							filter, true)).vkSampler();
				} else {
					this.colortexLodRead = false;
					this.colortexFlatSampler = 0L;
					this.colortexMipSampler = 0L;
				}
			}
		}

		/**
		 * The std430 size of the block {@link SharedMemory} moved this compute's shared variables
		 * into, or 0 where they keep their threadgroup memory, which is everywhere but MoltenVK.
		 */
		private long sharedBytes;
		private long sharedBuffer;
		private long sharedAllocation;

		private Pass(PackProgram.Compute compute, UniformCatalog catalog, int load, String path,
				String program) {
			this.compute = compute;
			this.path = path;
			this.name = path.substring(path.lastIndexOf('/') + 1);
			this.program = program;
			this.textureStage = program == null
					? TextureStage.SHADOWCOMP
					: TextureStage.of(program).orElse(null);
			this.label = "pack/" + load + "/" + path + "/compute";
			this.uniforms = new PackUniforms(compute.loaded().program().uniforms(), catalog);
		}

		/**
		 * @param step    the halves of the pass this compute hangs off, or null for a shadow
		 *                compute, which reads no colour target
		 * @param depth   the depth the pass this compute hangs off reads, or null for a shadow
		 *                compute, which is dispatched before the frame has one: {@code depthtex0}
		 *                then reads the far plane, and the two copies read what they last held,
		 *                as they do for a pass drawn before the copy is taken
		 * @param distant the far terrain's depth on the same terms
		 * @param recorder the encoder {@code commands} belongs to, whose slot an allocated set lives in
		 */
		private boolean dispatch(VulkanDevice vulkan, VulkanCommandEncoder recorder,
				VkCommandBuffer commands, PackValues values, ColorTargets targets, int width,
				int height, TargetSchedule.Bound step, GpuTextureView depth, GpuTextureView distant,
				boolean barrierBefore) {
			if (!this.compiled) {
				compile(vulkan);
			}

			if (this.pipeline == 0L) {
				return false;
			}

			writeBlock(values);
			try (MemoryStack stack = MemoryStack.stackPush()) {
				if (barrierBefore) {
					betweenComputes(commands, stack);
				}

				VK12.vkCmdBindPipeline(commands, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
				pushDescriptors(recorder, commands, stack, targets, step, depth, distant);
				// The screen and not the shadow map: Iris sizes a shadow composite's compute off
				// the main render target, ShadowCompositeRenderer.java:213-214, and the resolution
				// of the shadow map is what it sizes the shadow GEOMETRY computes off instead,
				// IrisRenderingPipeline.java:908.
				if (width != this.lastWidth || height != this.lastHeight) {
					int[] groups = this.compute.groupsAt(width, height);
					this.groupsX = groups[0];
					this.groupsY = groups[1];
					this.groupsZ = groups[2];
					this.lastWidth = width;
					this.lastHeight = height;
				}

				VK12.vkCmdDispatch(commands, this.groupsX, this.groupsY, this.groupsZ);
			}

			return true;
		}

		private void compile(VulkanDevice vulkan) {
			this.compiled = true;
			TranslatedUnit unit = this.compute.loaded().program().stages().get(ProgramStage.COMPUTE);
			if (unit == null) {
				return;
			}

			// ComputeShader builds the module, through the disk store and with the zeroes the game's
			// compiler road gets, and clocks what that cost: the steps differ between the two games
			// the tree builds for, and the layout and the pipeline below do not.
			ComputeShader.Compiled compiled;
			try {
				compiled = ComputeShader.build(vulkan, this.label, sharedMemory(unit.text()),
						MODULE_CACHE_STAGE, Pass::compileSpirv);
			} catch (GpuDeviceLossException e) {
				throw e;
			} catch (Exception e) {
				Vitrail.logger().warn("compute {} SPIR-V failed: {}", this.path, e.toString());
				return;
			}

			if (compiled == null) {
				return;
			}

			this.shaderModule = compiled.module();
			this.entries = compiled.entries();
			// Named and still dispatched, which is what the graphics path does with the same
			// ceiling: a device is only obliged to allow this many descriptors in one pushed set,
			// and going past it is undefined rather than slow. Said here, once, so that a driver
			// error later has a line in the log that predicted it.
			if (this.entries.size() > PUSH_DESCRIPTORS) {
				Vitrail.logger().warn("compute {} pushes {} descriptors in one set, "
						+ "past the {} a device commonly allows at once", this.path,
						this.entries.size(), PUSH_DESCRIPTORS);
			}

			try (MemoryStack stack = MemoryStack.stackPush()) {
				prepareEntries();
				createLayout(vulkan, stack);
				createPipeline(vulkan, stack);
				createSharedBuffer(vulkan, stack);
			} catch (GpuDeviceLossException e) {
				throw e;
			} catch (RuntimeException e) {
				destroy(vulkan);
				Vitrail.logger().warn("compute {} pipeline failed: {}", this.path, e.toString());
			}

			if (this.pipeline != 0L) {
				Vitrail.logger().info("Compiled compute {} ({})", this.path,
						sizing(this.compute));
			}
		}

		/**
		 * The text to compile: the translation as it stands, or on MoltenVK the same with its shared
		 * variables moved into a storage buffer, where Metal would refuse the threadgroup memory they
		 * take. {@link SharedMemory} says why the buffer is the same memory and what the move does to
		 * the barriers.
		 * <p>
		 * Only for a pack count of one work group on every axis, which is what makes one buffer the
		 * memory every invocation of the dispatch shares: the count a pack writes is dispatched as
		 * written, and a count off the screen is as many groups as the window asks for. Anything else
		 * keeps its threadgroup memory, and the log says why Metal will refuse it. The translation
		 * itself is not touched, so its store holds one answer for every driver, and the module store
		 * is keyed on the text returned here, which differs wherever the move was made.
		 */
		private String sharedMemory(String translated) {
			if (!SharedMemory.moltenVk() || !SharedMemory.mentioned(translated)) {
				return translated;
			}

			String preprocessed = preprocess(translated);
			if (preprocessed == null) {
				return translated;
			}

			SharedMemory.Reading reading = SharedMemory.read(preprocessed);
			if (reading.unread() != null) {
				Vitrail.logger().warn("compute {} declares shared memory this engine cannot size, "
						+ "{}, so it keeps its threadgroup memory on Metal", this.path, reading.unread());
				return translated;
			}

			if (!reading.over()) {
				return translated;
			}

			if (this.compute.groupsX() != 1 || this.compute.groupsY() != 1
					|| this.compute.groupsZ() != 1) {
				Vitrail.logger().warn("compute {} asks Metal for {} bytes of threadgroup memory, past "
						+ "the {} it allows, and does not dispatch a single work group, where one buffer "
						+ "would not be the memory each group has of its own, so Metal refuses it",
						this.path, reading.threadgroupBytes(), SharedMemory.THREADGROUP_BYTES);
				return translated;
			}

			this.sharedBytes = reading.bufferBytes();
			Vitrail.logger().info("compute {} asks Metal for {} bytes of threadgroup memory, past the "
					+ "{} it allows, so its shared variables are served from a storage buffer of {} bytes",
					this.path, reading.threadgroupBytes(), SharedMemory.THREADGROUP_BYTES,
					this.sharedBytes);
			return reading.moved();
		}

		private static ByteBuffer compileSpirv(String source) {
			long compiler = Shaderc.shaderc_compiler_initialize();
			long options = compileOptions();
			ByteBuffer sourceBuffer = MemoryUtil.memUTF8(source, false);
			ByteBuffer filename = MemoryUtil.memUTF8("shadowcomp.csh");
			ByteBuffer entry = MemoryUtil.memUTF8("main");
			long result = 0L;
			try {
				result = Shaderc.shaderc_compile_into_spv(compiler, sourceBuffer, SHADERC_COMPUTE,
						filename, entry, options);
				int status = Shaderc.shaderc_result_get_compilation_status(result);
				if (status != 0) {
					Vitrail.logger().warn("compute shaderc: {}",
							Shaderc.shaderc_result_get_error_message(result));
					return null;
				}

				ByteBuffer spirv = Shaderc.shaderc_result_get_bytes(result);
				ByteBuffer copy = MemoryUtil.memCalloc(spirv.remaining());
				MemoryUtil.memCopy(spirv, copy);
				return copy;
			} finally {
				if (result != 0L) {
					Shaderc.shaderc_result_release(result);
				}

				MemoryUtil.memFree(entry);
				MemoryUtil.memFree(filename);
				MemoryUtil.memFree(sourceBuffer);
				Shaderc.shaderc_compile_options_release(options);
				Shaderc.shaderc_compiler_release(compiler);
			}
		}

		/** The options a compute is compiled and preprocessed at, released by the caller. */
		private static long compileOptions() {
			long options = Shaderc.shaderc_compile_options_initialize();
			Shaderc.shaderc_compile_options_set_target_env(options, 0, SHADERC_VULKAN_1_2);
			Shaderc.shaderc_compile_options_set_auto_bind_uniforms(options, true);
			Shaderc.shaderc_compile_options_set_auto_map_locations(options, true);
			Shaderc.shaderc_compile_options_set_generate_debug_info(options);
			// Performance, and for the LAYOUT before speed: the pack's common include declares
			// samplers a compute never reads, an unoptimised module keeps them, and reflection then
			// demands a binding for every one. Optimised, the dead declarations fall out and the
			// entries are the names the shader touches.
			Shaderc.shaderc_compile_options_set_optimization_level(options, 2);
			return options;
		}

		/**
		 * The text through shaderc's preprocessor alone, at the options it is compiled at, or null
		 * where it does not preprocess, which the compile after it then says.
		 */
		private static String preprocess(String source) {
			long compiler = Shaderc.shaderc_compiler_initialize();
			long options = compileOptions();
			ByteBuffer sourceBuffer = MemoryUtil.memUTF8(source, false);
			ByteBuffer filename = MemoryUtil.memUTF8("shadowcomp.csh");
			ByteBuffer entry = MemoryUtil.memUTF8("main");
			long result = 0L;
			try {
				result = Shaderc.shaderc_compile_into_preprocessed_text(compiler, sourceBuffer,
						SHADERC_COMPUTE, filename, entry, options);
				if (result == 0L) {
					return null;
				}

				ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
				if (Shaderc.shaderc_result_get_compilation_status(result) != 0 || bytes == null) {
					return null;
				}

				return StandardCharsets.UTF_8.decode(bytes).toString();
			} finally {
				if (result != 0L) {
					Shaderc.shaderc_result_release(result);
				}

				MemoryUtil.memFree(entry);
				MemoryUtil.memFree(filename);
				MemoryUtil.memFree(sourceBuffer);
				Shaderc.shaderc_compile_options_release(options);
				Shaderc.shaderc_compiler_release(compiler);
			}
		}

		/**
		 * The buffer a moved stage's shared variables live in, allocated the way the pack's own
		 * storage buffers are. Left unfilled: a shared variable starts undefined.
		 */
		private void createSharedBuffer(VulkanDevice vulkan, MemoryStack stack) {
			if (this.sharedBytes <= 0L) {
				return;
			}

			VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack).sType$Default();
			bufferInfo.size(this.sharedBytes);
			bufferInfo.usage(VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			bufferInfo.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			VmaAllocationCreateInfo allocationInfo = VmaAllocationCreateInfo.calloc(stack);
			allocationInfo.usage(8);
			LongBuffer bufferPtr = stack.callocLong(1);
			PointerBuffer allocationPtr = stack.callocPointer(1);
			VulkanUtils.crashIfFailure(vulkan,
					Vma.vmaCreateBuffer(vulkan.vma(), bufferInfo, allocationInfo, bufferPtr,
							allocationPtr, null),
					"compute shared memory");
			this.sharedBuffer = bufferPtr.get(0);
			this.sharedAllocation = allocationPtr.get(0);
		}

		/** Whether that entry is the block the shared variables were moved into. */
		private boolean servesShared(String name) {
			return this.sharedBytes > 0L && SharedMemory.BLOCK.equals(name);
		}

		/** Pre-classifies descriptor bindings once at compile time to avoid regex and string parsing per dispatch. */
		private void prepareEntries() {
			SamplerPlan samplers = this.compute.loaded().samplers();
			PreparedEntry[] result = new PreparedEntry[this.entries.size()];
			boolean ubo = false;
			int writtenMask = 0;
			for (int i = 0; i < this.entries.size(); i++) {
				ComputeShader.Binding entry = this.entries.get(i);
				String name = entry.name();
				if (entry.buffer()) {
					EntryKind kind;
					if (servesShared(name)) {
						kind = EntryKind.SHARED_BUFFER;
					} else if (StorageBuffers.named(name)) {
						kind = EntryKind.STORAGE_BUFFER;
					} else {
						kind = EntryKind.UNIFORM_BUFFER;
						ubo = true;
					}
					result[i] = new PreparedEntry(name, kind, -1, null, samplers);
					continue;
				}

				SamplerPlan.Binding planBinding = samplers.binding(name);
				OptionalInt imageIndex = TargetName.imageIndex(name);
				if (imageIndex.isPresent()) {
					int index = imageIndex.getAsInt();
					if (index >= 0 && index < TargetName.MAX_TARGETS) {
						writtenMask |= 1 << index;
					}
					result[i] = new PreparedEntry(name, EntryKind.COLOUR_IMAGE, index, planBinding,
							samplers);
					continue;
				}

				OptionalInt targetIndex = TargetName.index(name);
				if (targetIndex.isPresent()) {
					result[i] = new PreparedEntry(name, EntryKind.COLORTEX, targetIndex.getAsInt(),
							planBinding, samplers);
					continue;
				}

				EntryKind kind = switch (SamplerPlan.classify(name)) {
					case DEPTH -> EntryKind.DEPTH;
					case DISTANT_DEPTH -> EntryKind.DISTANT_DEPTH;
					case CENTER_DEPTH -> EntryKind.CENTER_DEPTH;
					default -> EntryKind.OTHER_IMAGE;
				};
				result[i] = new PreparedEntry(name, kind, -1, planBinding, samplers);
			}

			this.prepared = result;
			this.usesUniformBuffer = ubo;
			this.writtenColourMask = writtenMask;
		}

		private void createLayout(VulkanDevice vulkan, MemoryStack stack) {
			int count = Math.max(1, this.prepared.length);
			VkDescriptorSetLayoutBinding.Buffer bindings =
					VkDescriptorSetLayoutBinding.calloc(this.prepared.length == 0 ? 0 : count, stack);
			for (int i = 0; i < this.prepared.length; i++) {
				PreparedEntry entry = this.prepared[i];
				int type = switch (entry.kind) {
					case SHARED_BUFFER, STORAGE_BUFFER -> VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
					case UNIFORM_BUFFER -> VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
					case COLOUR_IMAGE -> VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
					default -> (CustomImages.storage(entry.name)
							|| StorageImages.storageBinding(entry.name))
							? VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
							: VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
				};
				bindings.get(i).binding(i).descriptorType(type).descriptorCount(1)
						.stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT);
			}

			VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.flags(1)
					.pBindings(bindings);
			this.allocatedSets = WideSamplerSets.dropPush(layoutInfo, this.label);
			LongBuffer layoutPtr = stack.callocLong(1);
			VulkanUtils.crashIfFailure(vulkan,
					VK12.vkCreateDescriptorSetLayout(vulkan.vkDevice(), layoutInfo, null, layoutPtr),
					"compute set layout");
			this.setLayout = layoutPtr.get(0);
			LongBuffer setLayouts = stack.callocLong(1).put(0, this.setLayout);
			VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pSetLayouts(setLayouts);
			LongBuffer pipelineLayoutPtr = stack.callocLong(1);
			VulkanUtils.crashIfFailure(vulkan,
					VK12.vkCreatePipelineLayout(vulkan.vkDevice(), pipelineLayoutInfo, null,
							pipelineLayoutPtr),
					"compute pipeline layout");
			this.pipelineLayout = pipelineLayoutPtr.get(0);
		}

		private void createPipeline(VulkanDevice vulkan, MemoryStack stack) {
			VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
					.sType$Default();
			stage.stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT);
			stage.module(this.shaderModule);
			stage.pName(stack.UTF8("main"));
			VkComputePipelineCreateInfo pipelineInfo = VkComputePipelineCreateInfo.calloc(stack)
					.sType$Default();
			pipelineInfo.stage(stage);
			pipelineInfo.layout(this.pipelineLayout);
			VkComputePipelineCreateInfo.Buffer infos = VkComputePipelineCreateInfo.calloc(1, stack);
			infos.put(0, pipelineInfo);
			LongBuffer pipelinePtr = stack.callocLong(1);
			long cache = VulkanPipelineCache.handle(vulkan.vkDevice());
			VulkanUtils.crashIfFailure(vulkan,
					VK12.vkCreateComputePipelines(vulkan.vkDevice(), cache, infos, null, pipelinePtr),
					"compute pipeline");
			if (cache != 0L) {
				VulkanPipelineCache.markDirty();
			}
			this.pipeline = pipelinePtr.get(0);
		}

		private void writeBlock(PackValues values) {
			if (!this.usesUniformBuffer) {
				return;
			}

			GpuBufferSlice slice = FrameUniformRing.allocate(RenderSystem.getDevice(),
					Math.max(16, this.uniforms.size()));
			this.blockSlice = slice;
			try (GpuBufferSlice.MappedView view = slice.map(false, true)) {
				ByteBuffer data = view.data();
				data.position(0);
				this.uniforms.write(data, values.world());
			}
		}

		private void pushDescriptors(VulkanCommandEncoder recorder, VkCommandBuffer commands,
				MemoryStack stack, ColorTargets targets, TargetSchedule.Bound step,
				GpuTextureView depth, GpuTextureView distant) {
			if (this.prepared.length == 0) {
				return;
			}

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(this.prepared.length, stack);
			for (int i = 0; i < this.prepared.length; i++) {
				PreparedEntry entry = this.prepared[i];
				String name = entry.name;
				VkWriteDescriptorSet write = writes.get(i).sType$Default();
				write.dstBinding(i);
				write.dstArrayElement(0);
				write.descriptorCount(1);
				if (entry.kind == EntryKind.SHARED_BUFFER) {
					VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack);
					bufferInfo.buffer(this.sharedBuffer);
					bufferInfo.offset(0L);
					bufferInfo.range(this.sharedBytes);
					write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
					write.pBufferInfo(bufferInfo);
					continue;
				}

				if (entry.kind == EntryKind.STORAGE_BUFFER) {
					StorageBuffers.Bound bound = StorageBuffers.bound(name);
					if (bound == null) {
						throw new IllegalStateException("Missing storage buffer " + name);
					}

					VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack);
					bufferInfo.buffer(bound.buffer());
					bufferInfo.offset(0L);
					bufferInfo.range(bound.range());
					write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
					write.pBufferInfo(bufferInfo);
					continue;
				}

				if (entry.kind == EntryKind.UNIFORM_BUFFER) {
					VkDescriptorBufferInfo.Buffer bufferInfo = VkDescriptorBufferInfo.calloc(1, stack);
					bufferInfo.buffer(((VulkanGpuBuffer) this.blockSlice.buffer()).vkBuffer());
					bufferInfo.offset(this.blockSlice.offset());
					bufferInfo.range(this.blockSlice.length());
					write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
					write.pBufferInfo(bufferInfo);
					continue;
				}

				entry.ensureCached(targets, this.textureStage, this.program);
				StorageImages.Bound bound = StorageImages.bound(name);
				VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, stack);

				// A texture the pack ships answers here exactly as it answers a full screen pass.
				GpuTextureView suppliedView = bound == null && entry.packSource != null
						? targets.packView(entry.packSource.image())
						: null;
				if (suppliedView instanceof VulkanGpuTextureView served) {
					imageInfo.sampler(entry.packSampler);
					imageInfo.imageView(served.vkImageView());
					imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
					write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
					write.pImageInfo(imageInfo);
					continue;
				}

				if (bound == null && entry.packTextureFailed
						&& targets.black() instanceof VulkanGpuTextureView blank) {
					imageInfo.sampler(samplerFor(targets, entry));
					imageInfo.imageView(blank.vkImageView());
					imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
					write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
					write.pImageInfo(imageInfo);
					continue;
				}

				if (bound == null && step != null
						&& colourTarget(write, imageInfo, entry, targets, step)) {
					continue;
				}

				if (bound == null) {
					GpuTextureView read = switch (entry.kind) {
						case DEPTH -> PackPass.depth(name, targets, depth);
						case DISTANT_DEPTH -> PackPass.distant(name, targets, distant);
						case CENTER_DEPTH -> PackPass.centerDepth(targets);
						default -> null;
					};
					if (read instanceof VulkanGpuTextureView served) {
						imageInfo.sampler(samplerFor(targets, entry));
						imageInfo.imageView(served.vkImageView());
						imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
						write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
						write.pImageInfo(imageInfo);
						continue;
					}

					if (engineView(targets, name) instanceof VulkanGpuTextureView served) {
						imageInfo.sampler(samplerFor(targets, entry));
						imageInfo.imageView(served.vkImageView());
						imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
						write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
						write.pImageInfo(imageInfo);
						continue;
					}

					if (entry.defaulted) {
						if (entry.binding.kind() == SamplerPlan.Kind.COLORTEX && step != null
								&& colourTargetByIndex(write, imageInfo, entry,
										SamplerPlan.DEFAULT_TARGET, targets, step)) {
							continue;
						}

						GpuTextureView laidView = entry.defaultedSource == null ? null
								: targets.packView(entry.defaultedSource.image());
						if (laidView instanceof VulkanGpuTextureView served) {
							imageInfo.sampler(entry.defaultedPackSampler);
							imageInfo.imageView(served.vkImageView());
							imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
							write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
							write.pImageInfo(imageInfo);
							continue;
						}

						if (targets.black() instanceof VulkanGpuTextureView blank) {
							imageInfo.sampler(samplerFor(targets, entry));
							imageInfo.imageView(blank.vkImageView());
							imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
							write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
							write.pImageInfo(imageInfo);
							continue;
						}
					}

					throw new IllegalStateException("Missing storage image " + name);
				}

				boolean storage = bound.storage();
				imageInfo.sampler(storage ? 0L : samplerFor(targets, entry));
				imageInfo.imageView(bound.view());
				imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
				write.descriptorType(storage
						? VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
						: VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
				write.pImageInfo(imageInfo);
			}

			if (this.allocatedSets) {
				WideSamplerSets.bind(recorder, commands, VK12.VK_PIPELINE_BIND_POINT_COMPUTE,
						this.pipelineLayout, 0, this.setLayout, writes);
				return;
			}

			KHRPushDescriptor.vkCmdPushDescriptorSetKHR(commands,
					VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.pipelineLayout, 0, writes);
		}

		private static boolean colourTarget(VkWriteDescriptorSet write,
				VkDescriptorImageInfo.Buffer imageInfo, PreparedEntry entry, ColorTargets targets,
				TargetSchedule.Bound step) {
			if (entry.kind == EntryKind.COLOUR_IMAGE) {
				int index = entry.targetIndex;
				TargetSurface surface = targets.surface(index, step.read(index));
				if (surface == null || !surface.storage()
						|| !(surface.storageView() instanceof VulkanGpuTextureView view)) {
					throw new IllegalStateException(entry.name + " is not a target created writable from "
							+ "a compute");
				}

				imageInfo.sampler(0L);
				imageInfo.imageView(view.vkImageView());
				imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
				write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
				write.pImageInfo(imageInfo);
				return true;
			}

			if (entry.kind != EntryKind.COLORTEX) {
				return false;
			}

			return colourTargetByIndex(write, imageInfo, entry, entry.targetIndex, targets, step);
		}

		private static boolean colourTargetByIndex(VkWriteDescriptorSet write,
				VkDescriptorImageInfo.Buffer imageInfo, PreparedEntry entry, int index,
				ColorTargets targets, TargetSchedule.Bound step) {
			TargetSurface surface = targets.surface(index, step.read(index));

			if (surface == null || !(surface.view() instanceof VulkanGpuTextureView view)) {
				if (!(targets.black() instanceof VulkanGpuTextureView blank)) {
					return false;
				}

				imageInfo.sampler(samplerFor(targets, entry));
				imageInfo.imageView(blank.vkImageView());
				imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
				write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
				write.pImageInfo(imageInfo);
				return true;
			}

			boolean mipmaps = surface.chainWritten() && entry.colortexLodRead;
			imageInfo.sampler(mipmaps ? entry.colortexMipSampler : entry.colortexFlatSampler);
			imageInfo.imageView(view.vkImageView());
			imageInfo.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
			write.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			write.pImageInfo(imageInfo);
			return true;
		}

		private void close() {
			GpuDevice device = RenderSystem.tryGetDevice();
			VulkanDevice vulkan = device == null ? null : vulkan(device);
			if (vulkan != null) {
				destroy(vulkan);
			}

			this.blockSlice = null;
		}

		/** Deferred like every destruction of this engine's: two frames are still in flight. */
		private void destroy(VulkanDevice vulkan) {
			long pipeline = this.pipeline;
			long pipelineLayout = this.pipelineLayout;
			long setLayout = this.setLayout;
			long shaderModule = this.shaderModule;
			long sharedBuffer = this.sharedBuffer;
			long sharedAllocation = this.sharedAllocation;
			this.pipeline = 0L;
			this.pipelineLayout = 0L;
			this.setLayout = 0L;
			this.shaderModule = 0L;
			this.sharedBuffer = 0L;
			this.sharedAllocation = 0L;
			GpuRecording.destroyLater(() -> {
				if (sharedBuffer != 0L) {
					Vma.vmaDestroyBuffer(vulkan.vma(), sharedBuffer, sharedAllocation);
				}

				if (pipeline != 0L) {
					VK12.vkDestroyPipeline(vulkan.vkDevice(), pipeline, null);
				}

				if (pipelineLayout != 0L) {
					VK12.vkDestroyPipelineLayout(vulkan.vkDevice(), pipelineLayout, null);
				}

				if (setLayout != 0L) {
					VK12.vkDestroyDescriptorSetLayout(vulkan.vkDevice(), setLayout, null);
				}

				if (shaderModule != 0L) {
					VK12.vkDestroyShaderModule(vulkan.vkDevice(), shaderModule, null);
				}
			});
		}
	}
}
