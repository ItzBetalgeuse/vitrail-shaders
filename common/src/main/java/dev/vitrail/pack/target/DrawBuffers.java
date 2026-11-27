package dev.vitrail.pack.target;

import dev.vitrail.pack.model.TargetName;
import dev.vitrail.pack.source.IncludeExpander;

import java.util.ArrayList;
import java.util.List;

/**
 * Which colour attachments a program says it writes.
 * <p>
 * This follows Iris rather than anything reasoned out here, because Iris is what the packs are
 * written and tested against, and its rule is odd enough that guessing would get it wrong. Read
 * from {@code CommentDirectiveParser.findDirective} and {@code ProgramDirectives}: the
 * <em>last</em> occurrence in the file wins, the directive has to open a block comment or it is
 * not one at all, and if the last occurrence fails that test nothing falls back to an earlier
 * one. When both spellings appear, the later of the two wins.
 * <p>
 * The search runs on the lines a branch actually took and on no others. Iris hands it a source
 * the preprocessor has already been over, so a branch nobody takes is simply not there; here the
 * text is still whole and the difference is not academic, because the idiom the packs use is one
 * directive per branch. Reading them all takes the last one written rather than the one that
 * holds: Complementary's deferred1 would write a target list meant for a mod that is not
 * installed, and thirteen of BSL's world0 programs would claim attachments they never touch and
 * flip them afterwards.
 * <p>
 * Iris infers a single attachment zero when neither appears. That is a rendering decision, so it
 * is left to whoever binds these rather than made here: an empty list means the program said
 * nothing.
 * <p>
 * It lives in this package, away from the translator, because the two questions are not the
 * same one. A plan reads thirty one programs to find out which targets have to exist and
 * translates one of them, so the rule has to be readable without a token stream; and the bound
 * differs, since a target that must exist goes up to thirty two while a fragment stage may only
 * declare sixteen outputs.
 */
public final class DrawBuffers {

	/** What the light is drawn into when its program's declaration says nothing usable. */
	private static final List<Integer> PAIR = List.of(0, 1);

	private DrawBuffers() {
	}

	/**
	 * Every index the directive names, up to thirty two. The translator applies its own bound of
	 * sixteen on top; a target that has to exist is not the same question as an output that can
	 * be declared.
	 */
	public static List<Integer> parse(IncludeExpander.ExpandedUnit unit) {
		Match drawBuffers = findLast(unit, "DRAWBUFFERS:");
		Match renderTargets = findLast(unit, "RENDERTARGETS:");

		if (drawBuffers == null && renderTargets == null) {
			return List.of();
		}

		boolean runTogether = renderTargets == null
				|| (drawBuffers != null && drawBuffers.after(renderTargets));
		Match chosen = runTogether ? drawBuffers : renderTargets;
		String value = directiveValue(unit, chosen, runTogether ? "DRAWBUFFERS:" : "RENDERTARGETS:");
		if (value == null) {
			return List.of();
		}

		List<Integer> slots = new ArrayList<>();

		// DRAWBUFFERS runs its indices together, so it cannot name an attachment past nine.
		// RENDERTARGETS separates them with commas and can.
		if (runTogether) {
			for (int i = 0; i < value.length(); i++) {
				char digit = value.charAt(i);
				if (digit >= '0' && digit <= '9') {
					slots.add(digit - '0');
				}
			}

			return List.copyOf(slots);
		}

		for (String part : value.split(",", -1)) {
			addRenderTarget(slots, part.trim());
		}

		return List.copyOf(slots);
	}

	/**
	 * Which {@code shadowcolor} each output of a program drawn from the light lands in, in output
	 * order, given what {@link #parse} read and how many of those buffers exist.
	 * <p>
	 * Iris's rule and not a reading of the directive: a declaration naming a buffer past the ones
	 * that exist is thrown away WHOLE and rebuilt as {@code {0, 1}}, on the grounds that a pack
	 * writing one is relying on OptiFine ignoring the directive in the shadow pass altogether
	 * ({@code shadows/ShadowRenderTargets.java:296-306}, whose comment says exactly that). The same
	 * pair answers a program that declares nothing, from the other end of the same call
	 * ({@code pipeline/programs/SodiumPrograms.java:137-139}).
	 * <p>
	 * <strong>The pair is the pair, whatever the ceiling.</strong> Iris writes it out as
	 * {@code new int[]{0, 1}} at all three of those places and never as "every buffer there is", so
	 * raising the ceiling to the eight of {@code HIGHER_SHADOWCOLOR} must not widen what a program
	 * declaring nothing draws into. Reading the pair off the count was the shape this had first,
	 * and it answered the same list only while the count was two.
	 * <p>
	 * Reverie is the one pack of the corpus the ceiling changes anything for, with
	 * {@code RENDERTARGETS:0,2,1}, and it is also the one pack of it that declares the flag. Keeping
	 * its rank as an empty slot instead was another shape this had, and it is wrong twice over: Iris
	 * never produces that mapping, and an empty slot at rank nought is a shadow stage that throws in
	 * the middle of a frame rather than drawing.
	 *
	 * @param existing how many shadow colour targets THIS PACK may reach, which is the ceiling Iris
	 *                 compares a declared index against ({@code targets.length}, returned by
	 *                 {@code shadows/ShadowRenderTargets.java:112}) and not how many are in use. It
	 *                 is the pack's own {@code HIGHER_SHADOWCOLOR} declaration that sizes it, line
	 *                 46 there and {@link TargetPlan#shadowCeiling} here, so the same declaration
	 *                 that reaches {@code shadowcolor2} is what stops every other pack reaching it
	 */
	public static List<Integer> shadowColours(List<Integer> declared, int existing) {
		if (declared.isEmpty()) {
			return PAIR;
		}

		return declared.stream().anyMatch(index -> index >= existing) ? PAIR : List.copyOf(declared);
	}

	private record Match(int line, int column) {

		boolean after(Match other) {
			return this.line > other.line || (this.line == other.line && this.column > other.column);
		}
	}

	/**
	 * Reverse-scans live lines for the last occurrence of {@code needle} without concatenating the
	 * whole expanded unit into a temporary string. Matches Iris's exact rule: if the last occurrence
	 * is not immediately preceded by {@code /*} (ignoring whitespace across live lines and blanked
	 * dead lines), nothing falls back to an earlier occurrence.
	 */
	private static Match findLast(IncludeExpander.ExpandedUnit unit, String needle) {
		List<String> lines = unit.lines();
		for (int line = lines.size() - 1; line >= 0; line--) {
			if (!unit.isLive(line)) {
				continue;
			}

			int col = lines.get(line).lastIndexOf(needle);
			if (col >= 0) {
				return precededByBlockCommentOpen(unit, line, col) ? new Match(line, col) : null;
			}
		}

		return null;
	}

	private static boolean precededByBlockCommentOpen(IncludeExpander.ExpandedUnit unit,
			int matchLine, int matchCol) {
		List<String> lines = unit.lines();
		for (int line = matchLine; line >= 0; line--) {
			if (!unit.isLive(line)) {
				continue;
			}

			String text = lines.get(line);
			int idx = line == matchLine ? matchCol - 1 : text.length() - 1;
			while (idx >= 0 && Character.isWhitespace(text.charAt(idx))) {
				idx--;
			}

			if (idx < 0) {
				continue;
			}

			return idx >= 1 && text.charAt(idx) == '*' && text.charAt(idx - 1) == '/';
		}

		return false;
	}

	private static String directiveValue(IncludeExpander.ExpandedUnit unit, Match match,
			String needle) {
		List<String> lines = unit.lines();
		String firstLine = lines.get(match.line());
		int start = match.column() + needle.length();
		int close = firstLine.indexOf("*/", start);
		if (close >= 0) {
			return firstLine.substring(start, close).trim();
		}

		StringBuilder rest = new StringBuilder(firstLine.length() - start + 32);
		rest.append(firstLine, start, firstLine.length());
		for (int line = match.line() + 1; line < lines.size(); line++) {
			rest.append('\n');
			if (!unit.isLive(line)) {
				continue;
			}

			String text = lines.get(line);
			int end = text.indexOf("*/");
			if (end >= 0) {
				rest.append(text, 0, end);
				return rest.toString().trim();
			}

			rest.append(text);
		}

		return null;
	}

	private static void addRenderTarget(List<Integer> slots, String text) {
		if (text.isEmpty() || text.length() > 2 || !text.chars().allMatch(Character::isDigit)) {
			return;
		}

		int slot = Integer.parseInt(text);
		if (slot < TargetName.MAX_TARGETS) {
			slots.add(slot);
		}
	}
}
