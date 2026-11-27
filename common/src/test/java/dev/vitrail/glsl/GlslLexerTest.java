package dev.vitrail.glsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Verifies that in-place directive marking and presized joining in {@link GlslLexer} preserve exact
 * token text and directive metadata.
 */
class GlslLexerTest {

	@Test
	void marksDirectivesInPlaceAndRoundTrips() {
		String source = "#version 450 core\n"
				+ "/* block\n"
				+ "   comment */\n"
				+ "  #define FOO(x) \\\n"
				+ "    ((x) + 1.5)\n"
				+ "void main() { int a = FOO(2); }\n";
		List<GlslLexer.Token> tokens = GlslLexer.lex(source);

		assertEquals(source, GlslLexer.join(tokens));
		assertEquals(GlslLexer.Kind.HASH, tokens.get(0).kind());
		assertEquals("version", tokens.get(0).directive());

		boolean sawDefineHash = false;
		boolean sawMainOutsideDirective = false;
		for (GlslLexer.Token token : tokens) {
			if (token.kind() == GlslLexer.Kind.HASH && "define".equals(token.directive())) {
				sawDefineHash = true;
			}
			if (token.kind() == GlslLexer.Kind.IDENTIFIER && "main".equals(token.text())) {
				assertNull(token.directive());
				sawMainOutsideDirective = true;
			}
		}

		assertTrue(sawDefineHash);
		assertTrue(sawMainOutsideDirective);
	}
}
