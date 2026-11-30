package dev.vitrail.render.pbr;

import dev.vitrail.Vitrail;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.util.ARGB;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The two images that follow one atlas of the game: the same size, the same mip chain, and each
 * sprite at the same place, so that one texture coordinate reads the albedo, the surface and the
 * material of a block at once.
 * <p>
 * That layout is the whole trick and it is Iris's: {@code pbr/loader/AtlasPBRLoader.java:55-74}
 * walks the sprites of an atlas the game has just stitched and puts each {@code _n} and {@code _s}
 * it finds at the base sprite's own x and y. A pack never learns that these are separate images.
 * <p>
 * <strong>What Iris does and this does not is animate them.</strong> Its companion sprites are real
 * {@code SpriteContents} with their own animation states, ticked with the atlas
 * ({@code pbr/texture/PBRAtlasTexture.java:289-309}); only the first frame of a map is uploaded
 * here. The cost is a flowing or ticking block whose surface map stands still while its albedo
 * moves. <strong>Nothing in 26.2 forbids the rest</strong> - those animation states are public and
 * the game drives its own atlases through them - so this is work not done and is written up as that
 * in {@code docs/internals/material-maps.md}.
 */
final class PbrAtlas implements AutoCloseable {

	/** Sampled and uploaded one mip level at a time. Nothing ever draws into one of these. */
	private static final int USAGE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;

	/**
	 * The atlas this one follows, held to answer whether a pass drawing with a given image is the
	 * pass these maps belong to. Identity and never contents: two atlases can hold the same texels
	 * and still be two.
	 */
	private final GpuTexture base;
	private final Map<PbrMap, GpuTextureView> views = new EnumMap<>(PbrMap.class);
	private final Map<PbrMap, GpuTexture> textures = new EnumMap<>(PbrMap.class);

	private PbrAtlas(GpuTexture base) {
		this.base = base;
	}

	/**
	 * Reads what a resource pack ships beside the sprites of one atlas and uploads it, or answers
	 * null when it ships nothing at all for this atlas.
	 * <p>
	 * Null rather than a pair of empty images, and it is what decides the picture: a name bound to
	 * nothing throws at the bind, so the caller has to fall back on the one flat texel Iris falls
	 * back on. Allocating a second atlas to hold that texel repeated would cost the memory of the
	 * atlas to say the same thing.
	 *
	 * @param atlas   what the atlas is called, used for the labels and the log line
	 * @param base    the texture the game stitched, which gives the size and the length of the chain
	 * @param sprites every sprite of that atlas, in any order
	 * @param labPbr  whether the resource pack declares the labPBR format, which changes how the
	 *                specular map is reduced and how it is filtered
	 */
	static PbrAtlas read(Identifier atlas, GpuTexture base,
			Collection<TextureAtlasSprite> sprites, Map<Identifier, Resource> resources,
			boolean labPbr) {
		PbrAtlas built = new PbrAtlas(base);

		try {
			for (PbrMap map : PbrMap.values()) {
				built.fill(atlas, map, sprites, resources, labPbr);
			}
		} catch (RuntimeException e) {
			built.close();

			throw e;
		}

		if (built.views.isEmpty()) {
			return null;
		}

		return built;
	}

	/** The image behind one of the two names, or null where the pack ships nothing for it. */
	GpuTextureView view(PbrMap map) {
		return this.views.get(map);
	}

	/** Whether these maps belong to the image a pass is drawing with. */
	@SuppressWarnings("ReferenceEquality")
	GpuTexture base() {
		return this.base;
	}

	boolean follows(GpuTextureView atlas) {
		return atlas != null && atlas.texture() == this.base;
	}

	@Override
	public void close() {
		// The views first: closing a texture does not close the views onto it, and nothing on the
		// Vulkan backend checks that a bound view is still alive.
		this.views.values().forEach(GpuTextureView::close);
		this.views.clear();
		this.textures.values().forEach(GpuTexture::close);
		this.textures.clear();
	}

	/**
	 * Builds one of the two images, and does nothing at all when no sprite of the atlas has a map of
	 * that kind. The texture is created only once at least one sprite has been decoded, which keeps
	 * an ordinary install from paying an atlas of memory for two images of nothing.
	 */
	private void fill(Identifier atlas, PbrMap map, Collection<TextureAtlasSprite> sprites,
			Map<Identifier, Resource> resources, boolean labPbr) {
		List<Matched> matched = new ArrayList<>();
		for (TextureAtlasSprite sprite : sprites) {
			Identifier location = location(sprite.contents().name(), map);
			Resource resource = resources.get(location);
			if (resource != null) {
				matched.add(new Matched(sprite, location, resource));
			}
		}

		if (matched.isEmpty()) {
			return;
		}

		int width = this.base.getWidth(0);
		int height = this.base.getHeight(0);
		int levels = this.base.getMipLevels();
		int missing = map.missingArgb();

		// Allocate one composite CPU image per mip level up front, fill with the missing value,
		// and decode/scale/reduce/blit matching sprites in parallel directly into their disjoint
		// atlas slots. This halves peak off-heap native memory (no simultaneous per-sprite mip
		// chains held beside the composites) and parallelises the PNG decode and mip reduction.
		NativeImage[] composites = new NativeImage[levels];
		try {
			for (int level = 0; level < levels; level++) {
				int levelWidth = Math.max(1, width >> level);
				int levelHeight = Math.max(1, height >> level);
				NativeImage composite = new NativeImage(levelWidth, levelHeight, false);
				composites[level] = composite;
				fillImage(composite, missing);
			}

			AtomicInteger decoded = new AtomicInteger();
			matched.parallelStream().forEach(entry -> {
				if (blitSprite(entry, map, labPbr, levels, width, composites)) {
					decoded.incrementAndGet();
				}
			});

			int count = decoded.get();
			if (count == 0) {
				return;
			}

			GpuDevice device = RenderSystem.getDevice();
			GpuTexture texture = device.createTexture(() -> atlas.toString() + map.suffix(), USAGE,
					GpuFormat.RGBA8_UNORM, width, height, 1, levels);
			this.textures.put(map, texture);
			this.views.put(map, device.createTextureView(texture));

			CommandEncoder encoder = device.createCommandEncoder();
			// Upload one full composite per mip level rather than one writeToTexture per sprite:
			// each writeToTexture on this backend stages a transfer and appends a full memory
			// barrier.
			for (int level = 0; level < levels; level++) {
				NativeImage composite = composites[level];
				encoder.writeToTexture(texture, composite, level, 0, 0, 0);
				composite.close();
				composites[level] = null;
			}

			Vitrail.logger().info("The resource pack answers {} for {} of the {} sprites of {}",
					map.sampler(), count, sprites.size(), atlas);
		} finally {
			// In a finally because these are native allocations: an exception anywhere above must
			// still release every composite image off the Java heap.
			for (int level = 0; level < levels; level++) {
				if (composites[level] != null) {
					composites[level].close();
					composites[level] = null;
				}
			}
		}
	}

	/**
	 * Decodes one sprite's map, crops it to its first frame, scales it to the sprite's size,
	 * builds its mip chain, and blits each padded level directly into its disjoint slot in
	 * {@code composites}. Every temporary {@link NativeImage} is closed before returning.
	 *
	 * @param levels     how many mip levels the atlas carries
	 * @param width      the atlas width, which turns the sprite's first texture coordinate back
	 *                   into the padding it was built from
	 * @param composites one pre-allocated target image per mip level
	 * @return {@code true} if the sprite was decoded and blitted, {@code false} if unreadable
	 */
	private static boolean blitSprite(Matched entry, PbrMap map, boolean labPbr, int levels,
			int width, NativeImage[] composites) {
		TextureAtlasSprite sprite = entry.sprite();
		Identifier location = entry.location();
		Resource resource = entry.resource();

		NativeImage image = null;
		FrameSize frame;
		try {
			try (InputStream stream = resource.open()) {
				image = NativeImage.read(stream);
			}

			// The first frame and not the image: a map beside an animated sprite is as tall as its
			// albedo is, and the whole strip scaled onto one sprite would be a smear of every frame.
			Optional<AnimationMetadataSection> animation = resource.metadata()
					.getSection(AnimationMetadataSection.TYPE);
			NativeImage read = image;
			frame = animation
					.map(section -> section.calculateFrameSize(read.getWidth(), read.getHeight()))
					.orElseGet(() -> new FrameSize(read.getWidth(), read.getHeight()));
		} catch (IOException | RuntimeException e) {
			// The whole read in one try, the close of the stream included: a failure between the
			// decode and the metadata leaves the image allocated with nothing holding it, and
			// native memory nothing points at is not memory anything gets back.
			if (image != null) {
				image.close();
			}

			Vitrail.logger().warn("{} could not be read, so its sprite keeps the flat {} value",
					location, map.sampler(), e);

			return false;
		}

		// A frame the file cannot hold is refused here rather than at the first pixel read out of
		// bounds, and the sprite is the unit refused. A .mcmeta beside a map is written by hand and
		// nothing validates it: calculateFrameSize hands back a declared width and height without
		// ever comparing them to the image. Left to throw, one badly written file took the whole
		// atlas down with it - both maps, every sprite - and every block in the world went flat.
		// Iris refuses the same UNIT, one sprite and one map, on a narrower question: its test is
		// that the image is a whole number of frames (AtlasPBRLoader.java:121-125), so a file that
		// declares a frame smaller than itself but not a divisor of it is refused there and cropped
		// here. What that costs is a map read from the first frame instead of not read at all.
		if (frame.width() > image.getWidth() || frame.height() > image.getHeight()
				|| frame.width() <= 0 || frame.height() <= 0) {
			Vitrail.logger().warn("{} declares a frame of {}x{} and is {}x{}, so its sprite keeps "
					+ "the flat {} value", location, frame.width(), frame.height(), image.getWidth(),
					image.getHeight(), map.sampler());
			image.close();

			return false;
		}

		int target = sprite.contents().width();
		int targetHeight = sprite.contents().height();

		NativeImage first = null;
		NativeImage sized = null;
		NativeImage level = null;
		try {
			first = crop(image, frame.width(), frame.height());
			if (first != image) {
				image.close();
			}
			image = null;

			sized = scale(first, target, targetHeight);
			if (sized != first) {
				first.close();
			}
			first = null;

			// The stitcher gives every sprite a border of replicated texels, so what the atlas holds
			// at its slot is wider than the sprite. The width of that border is not exposed
			// anywhere, and it is not a constant either: it is 1 << mipLevel widened again by the
			// anisotropy setting ({@code texture/Stitcher.java:33}). It comes back out of the first
			// texture coordinate, which the sprite built as (x + padding) / atlasWidth and which is
			// exact because an atlas is a power of two wide.
			int spriteX = sprite.getX();
			int spriteY = sprite.getY();
			int padding = Math.max(0, Math.round(sprite.getU0() * width) - spriteX);

			level = sized;
			for (int index = 0; index < levels; index++) {
				if (index > 0) {
					NativeImage smaller = reduce(level, map, labPbr);
					if (level != sized) {
						level.close();
					}

					level = smaller;
				}

				blitPadded(level, padding >> index, composites[index],
						spriteX >> index, spriteY >> index);
			}

			return true;
		} finally {
			if (level != null && level != sized) {
				level.close();
			}
			if (sized != null) {
				sized.close();
			}
			if (first != null && first != sized) {
				first.close();
			}
			if (image != null) {
				image.close();
			}
		}
	}

	/**
	 * Where a map lives beside its sprite. The sprite's own path already carries its folder, which is
	 * why {@code textures/} is put back here and nowhere else.
	 */
	private static Identifier location(Identifier sprite, PbrMap map) {
		String path = sprite.getPath() + map.suffix() + ".png";

		// A sprite outside textures/ says so in its own path, and CIT Resewn is the one that puts
		// sprites there. Iris carries the same exception and for the same reason,
		// pbr/loader/AtlasPBRLoader.java:171-178.
		if (path.startsWith("optifine/cit/")) {
			return Identifier.fromNamespaceAndPath(sprite.getNamespace(), path);
		}

		return Identifier.fromNamespaceAndPath(sprite.getNamespace(), "textures/" + path);
	}

	/** The top left frame of a strip, or the image itself when it is one frame. */
	private static NativeImage crop(NativeImage image, int width, int height) {
		if (image.getWidth() == width && image.getHeight() == height) {
			return image;
		}

		NativeImage frame = new NativeImage(width, height, false);
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				frame.setPixel(x, y, image.getPixel(x, y));
			}
		}

		return frame;
	}

	/**
	 * A map at the sprite's own size, which is where a pack whose maps are drawn at another
	 * resolution than its blocks is met.
	 * <p>
	 * Nearest where the target is a whole multiple of the source and a weighted average otherwise,
	 * which is the pair of rules Iris picks between at {@code pbr/loader/AtlasPBRLoader.java:137-141}.
	 * Nearest on a whole multiple loses nothing and keeps a hand drawn map's edges; a ratio that is
	 * not whole has no such answer, and point sampling one would drop rows of texels.
	 */
	private static NativeImage scale(NativeImage image, int width, int height) {
		if (image.getWidth() == width && image.getHeight() == height) {
			return image;
		}

		if (width % image.getWidth() == 0 && height % image.getHeight() == 0) {
			NativeImage scaled = new NativeImage(width, height, false);
			for (int y = 0; y < height; y++) {
				for (int x = 0; x < width; x++) {
					scaled.setPixel(x, y, image.getPixel(x * image.getWidth() / width,
							y * image.getHeight() / height));
				}
			}

			return scaled;
		}

		NativeImage scaled = new NativeImage(width, height, false);
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				scaled.setPixel(x, y, sample(image, (x + 0.5F) * image.getWidth() / width - 0.5F,
						(y + 0.5F) * image.getHeight() / height - 0.5F));
			}
		}

		return scaled;
	}

	/** One texel of a weighted average, the four neighbours clamped to the edge of the image. */
	private static int sample(NativeImage image, float x, float y) {
		int left = Math.clamp((int) Math.floor(x), 0, image.getWidth() - 1);
		int top = Math.clamp((int) Math.floor(y), 0, image.getHeight() - 1);
		int right = Math.clamp(left + 1, 0, image.getWidth() - 1);
		int bottom = Math.clamp(top + 1, 0, image.getHeight() - 1);

		float acrossRight = Math.clamp(x - left, 0.0F, 1.0F);
		float downBottom = Math.clamp(y - top, 0.0F, 1.0F);
		float acrossLeft = 1.0F - acrossRight;
		float downTop = 1.0F - downBottom;

		int topLeft = image.getPixel(left, top);
		int topRight = image.getPixel(right, top);
		int bottomLeft = image.getPixel(left, bottom);
		int bottomRight = image.getPixel(right, bottom);

		float weightTopLeft = acrossLeft * downTop;
		float weightTopRight = acrossRight * downTop;
		float weightBottomLeft = acrossLeft * downBottom;
		float weightBottomRight = acrossRight * downBottom;

		return ARGB.color(
				channel(ARGB.alpha(topLeft), ARGB.alpha(topRight), ARGB.alpha(bottomLeft),
						ARGB.alpha(bottomRight), weightTopLeft, weightTopRight, weightBottomLeft,
						weightBottomRight),
				channel(ARGB.red(topLeft), ARGB.red(topRight), ARGB.red(bottomLeft),
						ARGB.red(bottomRight), weightTopLeft, weightTopRight, weightBottomLeft,
						weightBottomRight),
				channel(ARGB.green(topLeft), ARGB.green(topRight), ARGB.green(bottomLeft),
						ARGB.green(bottomRight), weightTopLeft, weightTopRight, weightBottomLeft,
						weightBottomRight),
				channel(ARGB.blue(topLeft), ARGB.blue(topRight), ARGB.blue(bottomLeft),
						ARGB.blue(bottomRight), weightTopLeft, weightTopRight, weightBottomLeft,
						weightBottomRight));
	}

	private static int channel(int topLeft, int topRight, int bottomLeft, int bottomRight,
			float weightTopLeft, float weightTopRight, float weightBottomLeft,
			float weightBottomRight) {
		return Math.round(topLeft * weightTopLeft + topRight * weightTopRight
				+ bottomLeft * weightBottomLeft + bottomRight * weightBottomRight);
	}

	/** The next level of the chain, on the rules the map itself carries. */
	private static NativeImage reduce(NativeImage image, PbrMap map, boolean labPbr) {
		NativeImage smaller = new NativeImage(image.getWidth() >> 1, image.getHeight() >> 1, false);
		for (int y = 0; y < smaller.getHeight(); y++) {
			for (int x = 0; x < smaller.getWidth(); x++) {
				smaller.setPixel(x, y, map.blend(
						image.getPixel(x * 2, y * 2),
						image.getPixel(x * 2 + 1, y * 2),
						image.getPixel(x * 2, y * 2 + 1),
						image.getPixel(x * 2 + 1, y * 2 + 1), labPbr));
			}
		}

		return smaller;
	}

	/**
	 * Writes one sprite mip level directly into its atlas slot with its border of replicated edge
	 * texels, avoiding an intermediate padded {@link NativeImage}.
	 * <p>
	 * The game builds the same border by drawing each sprite over the padded rectangle with its
	 * texture coordinates clamped ({@code TextureAtlas.uploadInitialContents} through
	 * {@code TextureAtlasSprite.uploadSpriteUbo}), and this is that clamp written out. Left at the
	 * flat value instead, the border would pull a map back towards flat at the edge of every sprite
	 * wherever the sampler reaches past the texel it is centred on, which is any grazing angle with
	 * anisotropic filtering on.
	 */
	private static void blitPadded(NativeImage image, int padding, NativeImage into,
			int dstX, int dstY) {
		int srcWidth = image.getWidth();
		int srcHeight = image.getHeight();
		if (padding <= 0) {
			int copyWidth = Math.min(srcWidth, into.getWidth() - dstX);
			int copyHeight = Math.min(srcHeight, into.getHeight() - dstY);
			for (int y = 0; y < copyHeight; y++) {
				for (int x = 0; x < copyWidth; x++) {
					into.setPixel(dstX + x, dstY + y, image.getPixel(x, y));
				}
			}

			return;
		}

		int copyWidth = Math.min(srcWidth + padding * 2, into.getWidth() - dstX);
		int copyHeight = Math.min(srcHeight + padding * 2, into.getHeight() - dstY);
		int maxX = srcWidth - 1;
		int maxY = srcHeight - 1;
		for (int y = 0; y < copyHeight; y++) {
			int srcY = Math.clamp(y - padding, 0, maxY);
			for (int x = 0; x < copyWidth; x++) {
				into.setPixel(dstX + x, dstY + y,
						image.getPixel(Math.clamp(x - padding, 0, maxX), srcY));
			}
		}
	}

	private static void fillImage(NativeImage image, int argb) {
		int width = image.getWidth();
		int height = image.getHeight();
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				image.setPixel(x, y, argb);
			}
		}
	}

	/** One atlas sprite paired with the resource pack entry that supplies its PBR map. */
	private record Matched(TextureAtlasSprite sprite, Identifier location, Resource resource) {
	}
}
