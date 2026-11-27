package dev.vitrail.pack.target;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vitrail.pack.option.SettingSet;
import dev.vitrail.pack.source.IncludeExpander;
import dev.vitrail.pack.source.ShaderPackSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies reverse-scan {@link DrawBuffers#parse} parity with Iris's exact comment-directive rules,
 * including multi-line block comments, dead preprocessor branches, and non-fallback on invalid last
 * occurrences.
 */
class DrawBuffersTest {

	@TempDir
	Path pack;

	@Test
	void parsesLastValidDirectiveAndRespectsDeadBranches() throws IOException {
		IncludeExpander.ExpandedUnit unit = expand(List.of(
				"#version 330 core",
				"/* DRAWBUFFERS:012 */",
				"#if 0",
				"/* RENDERTARGETS:0,4,5 */",
				"#endif",
				"void main() {}"));

		assertEquals(List.of(0, 1, 2), DrawBuffers.parse(unit));
	}

	@Test
	void supportsMultiLineBlockCommentAndRenderTargetsOverride() throws IOException {
		IncludeExpander.ExpandedUnit unit = expand(List.of(
				"#version 330 core",
				"/* DRAWBUFFERS:01 */",
				"/*",
				"  RENDERTARGETS: 0, 10, 12",
				"*/",
				"void main() {}"));

		assertEquals(List.of(0, 10, 12), DrawBuffers.parse(unit));
	}

	@Test
	void doesNotFallBackWhenLastOccurrenceIsNotOpeningBlockComment() throws IOException {
		IncludeExpander.ExpandedUnit unit = expand(List.of(
				"#version 330 core",
				"/* DRAWBUFFERS:012 */",
				"// DRAWBUFFERS:34",
				"void main() {}"));

		assertEquals(List.of(), DrawBuffers.parse(unit));
	}

	private IncludeExpander.ExpandedUnit expand(List<String> lines) throws IOException {
		Path shaders = Files.createDirectories(this.pack.resolve("shaders"));
		Path file = shaders.resolve("composite.fsh");
		Files.write(file, lines);
		try (ShaderPackSource source = ShaderPackSource.open(this.pack)) {
			SettingSet settings = SettingSet.resolve(Map.of(), Map.of(), "test");
			return new IncludeExpander(source, settings).expand(file);
		}
	}
}
