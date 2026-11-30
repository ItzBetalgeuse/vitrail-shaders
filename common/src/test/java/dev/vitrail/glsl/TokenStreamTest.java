package dev.vitrail.glsl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vitrail.glsl.GlslLexer.Kind;
import dev.vitrail.glsl.GlslLexer.Token;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Verifies reference-swap insertions and fast line-number tracking in {@link TokenStream}.
 */
class TokenStreamTest {

	@Test
	void insertTokensAndClosingsUpdateLineTableAccurately() {
		String source = "float a;\nfloat b;\n";
		TokenStream stream = new TokenStream(GlslLexer.lex(source));

		int[] before = stream.lineNumbers();
		assertEquals(0, before[0]);

		int bIndex = -1;
		for (int i = 0; i < stream.size(); i++) {
			if (stream.get(i).identifier("b")) {
				bIndex = i;
				break;
			}
		}

		assertEquals(1, before[bIndex]);

		stream.insertTokens(List.of(new TokenStream.Insertion(0, new Token(Kind.IDENTIFIER, "in", null)),
				new TokenStream.Insertion(0, new Token(Kind.SPACE, " ", null))));
		assertEquals("in float a;\nfloat b;\n", stream.join());

		List<TokenStream.Closing> closings = new ArrayList<>();
		closings.add(new TokenStream.Closing(stream.size(), "// tail\n", null));
		stream.insertClosings(closings);
		assertEquals("in float a;\nfloat b;\n// tail\n", stream.join());

		int[] after = stream.lineNumbers();
		assertEquals(0, after[0]);
		assertEquals(2, after[stream.size() - 1]);
	}

	@Test
	void lockstepLineTableMatchesFreshComputationWithMultiLineInsertions() {
		String source = "vec4 a = foo();\nvec4 b = bar();\n";
		TokenStream stream = new TokenStream(GlslLexer.lex(source));
		// Populate lineTable before mutations
		stream.lineNumbers();

		stream.insertTokens(List.of(
				new TokenStream.Insertion(0, new Token(Kind.IDENTIFIER, "out", null)),
				new TokenStream.Insertion(0, new Token(Kind.SPACE, " ", null)),
				new TokenStream.Insertion(stream.size(), new Token(Kind.RAW, "// end\n", null))));

		List<TokenStream.Closing> closings = new ArrayList<>();
		closings.add(new TokenStream.Closing(4, "vec4(", null));
		closings.add(new TokenStream.Closing(4, "/*line\nbreak*/", null));
		closings.add(new TokenStream.Closing(stream.size(), ")", null));
		stream.insertClosings(closings);

		int[] maintained = stream.lineNumbers();
		List<Token> snapshot = new ArrayList<>(stream.size());
		for (int i = 0; i < stream.size(); i++) {
			snapshot.add(stream.get(i));
		}
		int[] fresh = new TokenStream(snapshot).lineNumbers();
		assertArrayEquals(fresh, maintained);
	}
}
