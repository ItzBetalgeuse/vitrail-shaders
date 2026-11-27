package dev.vitrail.render;

import dev.vitrail.Vitrail;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.spvc.Spvc;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps out of a module's reflected descriptors every sampled image its entry point never touches,
 * so the layout built from them carries a binding for the samplers the shader really reads and for
 * no others.
 * <p>
 * The 26.3 half, and the why is the 26.2 half's: a pack's shared include declares every sampler any
 * of its programs might want, shaderc keeps the declarations nothing samples, and a layout carrying
 * all of them numbers a stage past Metal's sixteen sampler slots, which then needs an allocated set
 * and an argument buffer for a shader that reads far fewer. On 26.3 the list is the one
 * {@code SPIRVModule} reflects on demand, and it is the whole of the layout: {@code PipelineBuilder}
 * builds the pipeline's uniforms from the descriptors every stage reflects and nothing else. So the
 * reach is read off the SPIR-V as the module is made, kept on the module, and the sampled images it
 * leaves out are dropped from that reflection when it is first asked for. Without it, the Khronos
 * validation layer refuses every wide pipeline layout on Apple hardware
 * ({@code VUID-VkPipelineLayoutCreateInfo-descriptorType-03016}), where 26.2 draws the same pack
 * with none.
 * <p>
 * Only this engine's own compiles, only sampled images, and {@code -Dvitrail.declaredSamplers=true}
 * puts the whole declared list back, as on 26.2. A name dropped here is still bound at draw time,
 * which costs nothing: a pass looks a bound name up in the pipeline's own uniforms and skips one the
 * pipeline does not carry.
 */
public final class SamplerReach {

	/** {@code SPVC_RESOURCE_TYPE_SAMPLED_IMAGE}, the type the game's own sampler list comes from. */
	private static final int SAMPLED_IMAGE = Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE;

	private static final boolean DECLARED = Boolean.getBoolean("vitrail.declaredSamplers");

	private static final AtomicLong WALKED = new AtomicLong();
	private static final AtomicLong NARROWED = new AtomicLong();
	private static final AtomicLong DROPPED = new AtomicLong();

	private SamplerReach() {
	}

	/** A module whose sampled-image reflection should be restricted to statically active variables. */
	public interface Narrowable {

		/** Marks this module as a pack unit whose sampled-image descriptors should be narrowed. */
		void vitrail$narrow();
	}

	/** The word a module store's key would carry, since the state decides the tables it stores. */
	public static String cacheWord() {
		return DECLARED ? "declared-samplers" : "reached-samplers";
	}

	/**
	 * Marks a pack module so its lazy SPIRV-Cross reflection narrows sampled images directly on
	 * the compiler instance {@code SPIRVModule.doReflection} already parses, avoiding a second
	 * native parse of every SPIR-V binary.
	 */
	public static void narrow(String filename, Object module) {
		if (DECLARED || !(module instanceof Narrowable narrowable) || !RawLocals.ours(filename)) {
			return;
		}

		narrowable.vitrail$narrow();
	}

	/**
	 * Counts declared sampled images in {@code resources} without allocating descriptor wrappers.
	 * Records the module as walked even when it declares no sampled images.
	 */
	public static int countSampledImages(long resources) {
		WALKED.incrementAndGet();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer list = stack.callocPointer(1);
			PointerBuffer count = stack.callocPointer(1);
			if (Spvc.spvc_resources_get_resource_list_for_type(resources, SAMPLED_IMAGE, list,
					count) != 0) {
				return 0;
			}

			return (int) count.get(0);
		}
	}

	/**
	 * Returns a SPIRV-Cross resource list restricted to active interface variables on the already
	 * parsed {@code compiler}, or {@code fallbackResources} if the query fails.
	 */
	public static long activeResources(long compiler, long fallbackResources) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer pointer = stack.callocPointer(1);
			if (Spvc.spvc_compiler_get_active_interface_variables(compiler, pointer) != 0) {
				return fallbackResources;
			}

			long active = pointer.get(0);
			if (Spvc.spvc_compiler_create_shader_resources_for_active_variables(compiler, pointer,
					active) != 0) {
				return fallbackResources;
			}

			return pointer.get(0);
		}
	}

	/** Updates diagnostic counters for how many unreached sampled images were dropped. */
	public static void record(int declared, int kept) {
		int gone = declared - kept;
		if (gone > 0) {
			NARROWED.incrementAndGet();
			DROPPED.addAndGet(gone);
		}
	}

	/**
	 * One line beside the module cache's, said in BOTH states: a load served whole from the store
	 * was built under the state its blobs carry, and a reading taken on it has to be able to name
	 * that state.
	 *
	 * @param compiled how many modules the compiler built this load
	 */
	public static void say(long compiled) {
		long walked = WALKED.getAndSet(0L);
		long narrowed = NARROWED.getAndSet(0L);
		long dropped = DROPPED.getAndSet(0L);
		if (DECLARED) {
			Vitrail.logger().warn("Every DECLARED sampler given a binding, asked for by "
					+ "-Dvitrail.declaredSamplers ({} modules built this load, none walked): a pack "
					+ "whose shared include declares more samplers than a stage reads is numbered "
					+ "past Metal's sixteen slots, which on Apple hardware takes an allocated set or is "
					+ "refused",
					compiled);

			return;
		}

		Vitrail.logger().info("Samplers bound from what a module reaches: {} dropped across {} of "
						+ "the {} pack modules walked ({} modules built this load in all, the "
						+ "game's and Sodium's among them)", dropped, narrowed, walked, compiled);
	}
}
