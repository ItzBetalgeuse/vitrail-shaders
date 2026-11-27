package dev.vitrail.glsl;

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
}
