package dev.vitrail.pack.source;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Holds {@code dhClouds} to Iris's own vocabulary for it, which is not the {@code clouds} line's:
 * {@code off}, or {@code on} and {@code fancy} for the same thing
 * ({@code shaderpack/properties/ShaderProperties.java:170-178}). Read as {@code clouds} is read,
 * {@code on} named nothing, and a pack writing {@code dhClouds=on} beside {@code clouds=off} lost
 * Distant Horizons' clouds to the rule that follows {@code clouds} where {@code dhClouds} is silent.
 */
class ShaderPropertiesTest {

	@TempDir
	Path pack;

	@Test
	void readsOnAsFancy() throws IOException {
		assertEquals(ShaderProperties.CloudSetting.FANCY, dhClouds("clouds = off", "dhClouds = on"));
	}

	@Test
	void readsFancyAsFancy() throws IOException {
		assertEquals(ShaderProperties.CloudSetting.FANCY, dhClouds("dhClouds=fancy"));
	}

	@Test
	void readsOff() throws IOException {
		assertEquals(ShaderProperties.CloudSetting.OFF, dhClouds("dhClouds = off"));
	}

	@Test
	void leavesAWordOfTheCloudsLineUnread() throws IOException {
		assertEquals(ShaderProperties.CloudSetting.DEFAULT, dhClouds("dhClouds = fast"));
	}

	@Test
	void leavesAMissingLineUnread() throws IOException {
		assertEquals(ShaderProperties.CloudSetting.DEFAULT, dhClouds("clouds = off"));
	}

	@Test
	void cachedLiveLinesTrackDefineChanges() throws IOException {
		Path shaders = Files.createDirectories(this.pack.resolve("shaders"));
		Files.write(shaders.resolve("shaders.properties"), List.of(
				"#ifdef FANCY_CLOUDS",
				"dhClouds = fancy",
				"#else",
				"dhClouds = off",
				"#endif"));
		try (ShaderPackSource source = ShaderPackSource.open(this.pack)) {
			ShaderProperties properties = ShaderProperties.parse(source);
			assertEquals(ShaderProperties.CloudSetting.OFF, properties.dhClouds(Map.of()));
			assertEquals(ShaderProperties.CloudSetting.FANCY,
					properties.dhClouds(Map.of("FANCY_CLOUDS", "1")));
			assertEquals(ShaderProperties.CloudSetting.OFF, properties.dhClouds(Map.of()));
		}
	}

	@Test
	void prefixDispatchMatchesAllFamiliesAndCountsIgnoredKeys() throws IOException {
		Path shaders = Files.createDirectories(this.pack.resolve("shaders"));
		Files.write(shaders.resolve("shaders.properties"), List.of(
				"",
				"   # plain comment should be ignored",
				"   #ifdef FOO",
				"profile.HIGH = SHADOW=1",
				"program.deferred.enabled = true",
				"uniform.float.myVar = 1.0",
				"variable.vec3.myVec = vec3(1.0)",
				"screen.columns = 2",
				"screen.LIGHTING.columns = 3",
				"screen = [LIGHTING] OPT_A",
				"blend.gbuffers_water = off",
				"alphaTest.gbuffers_terrain = GREATER 0.1",
				"iris.features.required = SSBO CUSTOM_IMAGES",
				"sliders = OPT_A",
				"endFlashShadows = true",
				"rain.depth = true",
				"shadowEntities = false",
				"dhShadow.enabled = false",
				"shadow.culling = reversed",
				"shadow.enabled = true",
				"separateAo = true",
				"breaksAnisotropy = false",
				"oldHandLight = false",
				"oldLighting = false",
				"size.buffer.colortex0 = 0.5 0.5",
				"sun = true",
				"sun=off",
				"clouds = fancy",
				"dhClouds = on",
				"weather = true false",
				"particles.ordering = before",
				"particles.before.deferred = false",
				"flip.composite.colortex0 = true",
				"texture.noise = noise.png",
				"customTexture.gbuffers.foo = bar.png",
				"image.myImg = colortex0",
				"bufferObject.0 = 64",
				"progam.deferred.enabled = true",
				"   #endif"));
		try (ShaderPackSource source = ShaderPackSource.open(this.pack)) {
			ShaderProperties props = ShaderProperties.parse(source);
			assertEquals(2, props.directiveCount());
			assertEquals(Map.of("HIGH", "SHADOW=1"), props.profiles());
			assertEquals(Map.of("myVar", "float", "myVec", "vec3"), props.customUniformTypes());
			assertEquals(OptionalInt.of(2), props.columns(""));
			assertEquals(OptionalInt.of(3), props.columns("LIGHTING"));
			assertEquals(List.of("SSBO", "CUSTOM_IMAGES"), props.requiredFeatures());
			assertEquals(List.of("OPT_A"), props.sliders());
			assertEquals(1, props.blendCount());
			// sun=off (invalid bool), particles.before.deferred = false (space before = doesn't
			// match OTHER_KEY, while particles.before.deferred has a dot so OTHER_KEY matches!),
			// and progam.deferred.enabled (typo) must be recorded as ignored prefixes.
			assertEquals(Map.of("sun", 1, "particles", 1, "progam", 1), props.ignoredPrefixes());
		}
	}

	private ShaderProperties.CloudSetting dhClouds(String... lines) throws IOException {
		Path shaders = Files.createDirectories(this.pack.resolve("shaders"));
		Files.write(shaders.resolve("shaders.properties"), List.of(lines));
		try (ShaderPackSource source = ShaderPackSource.open(this.pack)) {
			return ShaderProperties.parse(source).dhClouds(Map.of());
		}
	}
}
