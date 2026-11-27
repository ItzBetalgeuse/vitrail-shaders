package dev.vitrail.pack.option;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Verifies {@link OptionIndex.Reader} first-character fast-paths across defines, commented defines,
 * constants, conditionals, and ordinary GLSL lines.
 */
class OptionIndexTest {

	@Test
	void scansDefinesConstantsAndConditionalsThroughFastPath() {
		OptionIndex.Reader reader = new OptionIndex.Reader();
		reader.read("settings.glsl", List.of(
				"void main() {",
				"    vec4 color = vec4(1.0);",
				"}",
				"#define BLOOM_STRENGTH 0.5 // [0.1 0.5 1.0]",
				"  //#define OPTIONAL_TOGGLE // comment",
				"const int shadowMapResolution = 2048; // [1024 2048 4096]",
				"#ifdef OPTIONAL_TOGGLE",
				"#ifndef OTHER_FLAG",
				"#endif"));

		OptionIndex index = reader.index();
		assertEquals(3, index.count());

		PackOption bloom = index.get("BLOOM_STRENGTH").orElseThrow();
		assertEquals(PackOption.Kind.VALUE, bloom.kind());
		assertEquals("0.5", bloom.defaultText());
		assertEquals(List.of("0.1", "0.5", "1.0"), bloom.values());
		assertFalse(bloom.defaultOff());

		PackOption toggle = index.get("OPTIONAL_TOGGLE").orElseThrow();
		assertEquals(PackOption.Kind.TOGGLE, toggle.kind());
		assertTrue(toggle.defaultOff());
		assertTrue(index.referenced("OPTIONAL_TOGGLE"));
		assertTrue(index.referenced("OTHER_FLAG"));
		assertTrue(index.offers(toggle));

		PackOption res = index.get("shadowMapResolution").orElseThrow();
		assertEquals(PackOption.Kind.CONST, res.kind());
		assertEquals("2048", res.defaultText());
		assertEquals(List.of("1024", "2048", "4096"), res.values());
	}
}
