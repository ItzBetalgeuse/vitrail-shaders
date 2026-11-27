package dev.vitrail.pack.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vitrail.pack.option.OptionValue;
import dev.vitrail.pack.option.SettingSet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that {@link IncludeExpander} and {@link dev.vitrail.pack.option.OptionRewriter}
 * fast-paths preserve {@code //#define} toggling, {@code const} option rewriting, {@code #include}
 * expansion, and dead-branch tracking.
 */
class IncludeExpanderFastPathTest {

	@TempDir
	Path pack;

	@Test
	void expandsIncludesAndRewritesOptionsThroughFastPath() throws IOException {
		Path shaders = Files.createDirectories(this.pack.resolve("shaders"));
		Files.write(shaders.resolve("settings.glsl"), List.of(
				"//#define ENABLE_FEATURE",
				"const int shadowMapResolution = 2048;"));
		Files.write(shaders.resolve("gbuffers_terrain.fsh"), List.of(
				"#version 330 core",
				"#include \"settings.glsl\"",
				"#ifdef ENABLE_FEATURE",
				"float x = 1.0;",
				"#else",
				"float x = 0.0;",
				"#endif"));

		int previousScale = SettingSet.askedShadowMapScale();
		SettingSet.shadowMapScale(50);
		try (ShaderPackSource source = ShaderPackSource.open(this.pack)) {
			SettingSet settings = SettingSet.resolve(Map.of(),
					Map.of("ENABLE_FEATURE", OptionValue.on()), "test");
			IncludeExpander expander = new IncludeExpander(source, settings);
			IncludeExpander.ExpandedUnit unit = expander.expand(shaders.resolve("gbuffers_terrain.fsh"));

			assertTrue(unit.defines().containsKey("ENABLE_FEATURE"));
			assertTrue(unit.lines().contains("#define ENABLE_FEATURE"));
			assertTrue(unit.lines().contains("const int shadowMapResolution = 1024;"));

			int liveLine = unit.lines().indexOf("float x = 1.0;");
			int deadLine = unit.lines().indexOf("float x = 0.0;");
			assertTrue(liveLine >= 0);
			assertTrue(deadLine >= 0);
			assertTrue(unit.isLive(liveLine));
			assertFalse(unit.isLive(deadLine));
			assertEquals("330 core", unit.version());
		} finally {
			SettingSet.shadowMapScale(previousScale);
		}
	}
}
