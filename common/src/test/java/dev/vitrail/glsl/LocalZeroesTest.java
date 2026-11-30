package dev.vitrail.glsl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class LocalZeroesTest {

	private static final int MAGIC = 0x07230203;
	private static final int OP_UNDEF = 1;
	private static final int OP_ENTRY_POINT = 15;
	private static final int OP_TYPE_VOID = 19;
	private static final int OP_TYPE_FLOAT = 22;
	private static final int OP_TYPE_POINTER = 32;
	private static final int OP_TYPE_FUNCTION = 33;
	private static final int OP_CONSTANT_NULL = 46;
	private static final int OP_FUNCTION = 54;
	private static final int OP_FUNCTION_END = 56;
	private static final int OP_VARIABLE = 59;
	private static final int OP_LOAD = 61;
	private static final int OP_STORE = 62;
	private static final int OP_LABEL = 248;
	private static final int OP_BRANCH = 249;
	private static final int OP_BRANCH_CONDITIONAL = 250;
	private static final int OP_RETURN = 253;

	private static final int STORAGE_PRIVATE = 6;
	private static final int STORAGE_FUNCTION = 7;

	private static void emit(List<Integer> out, int opcode, int... operands) {
		out.add(((1 + operands.length) << 16) | opcode);
		for (int op : operands) {
			out.add(op);
		}
	}

	private static int[] buildModule(int bound, List<Integer> body) {
		int[] words = new int[5 + body.size()];
		words[0] = MAGIC;
		words[1] = 0x00010500;
		words[2] = 0;
		words[3] = bound;
		words[4] = 0;
		for (int i = 0; i < body.size(); i++) {
			words[5 + i] = body.get(i);
		}
		return words;
	}

	@Test
	void zeroesUnreadBeforeWriteLocalAndLeavesAssignedLocalUntouched() {
		// IDs: 1=void, 2=fnType, 3=float, 4=ptrFnFloat, 5=main, 6=entry,
		//      7=uninitVar, 8=initVar, 9=loaded, 10=loaded2, 11=undefVal
		List<Integer> body = new ArrayList<>();
		emit(body, OP_ENTRY_POINT, 4, 5, 0);
		emit(body, OP_TYPE_VOID, 1);
		emit(body, OP_TYPE_FUNCTION, 2, 1);
		emit(body, OP_TYPE_FLOAT, 3);
		emit(body, OP_TYPE_POINTER, 4, STORAGE_FUNCTION, 3);
		emit(body, OP_FUNCTION, 1, 5, 0, 2);
		emit(body, OP_LABEL, 6);
		emit(body, OP_VARIABLE, 4, 7, STORAGE_FUNCTION);
		emit(body, OP_VARIABLE, 4, 8, STORAGE_FUNCTION);
		emit(body, OP_UNDEF, 3, 11);
		emit(body, OP_LOAD, 3, 9, 7); // reads uninitialized local 7
		emit(body, OP_STORE, 8, 9);   // defines local 8 before read
		emit(body, OP_LOAD, 3, 10, 8);
		emit(body, OP_RETURN);
		emit(body, OP_FUNCTION_END);

		int[] module = buildModule(12, body);
		LocalZeroes.Result result = LocalZeroes.apply(module);

		assertTrue(result.changed());
		assertEquals(1, result.variables(), "only uninitialized local 7 should be zeroed");
		assertEquals(1, result.undefs(), "in-function OpUndef should become OpConstantNull");
		assertEquals(13, result.words()[3], "bound should advance by 1 for the synthesized null");

		// Verify OpConstantNull was emitted for both the new null id (12) and undef id (11)
		int nullCount = 0;
		int initVarCount = 0;
		for (int at = 5; at < result.words().length; ) {
			int word = result.words()[at];
			int count = word >>> 16;
			int op = word & 0xFFFF;
			if (op == OP_CONSTANT_NULL) {
				nullCount++;
			} else if (op == OP_VARIABLE && count == 5) {
				assertEquals(7, result.words()[at + 2]);
				assertEquals(12, result.words()[at + 4]);
				initVarCount++;
			}
			at += count;
		}
		assertEquals(2, nullCount);
		assertEquals(1, initVarCount);
	}

	@Test
	void leavesInitializedModuleAndInvalidModuleUnchanged() {
		List<Integer> body = new ArrayList<>();
		emit(body, OP_ENTRY_POINT, 4, 5, 0);
		emit(body, OP_TYPE_VOID, 1);
		emit(body, OP_TYPE_FUNCTION, 2, 1);
		emit(body, OP_TYPE_FLOAT, 3);
		emit(body, OP_TYPE_POINTER, 4, STORAGE_PRIVATE, 3);
		emit(body, OP_VARIABLE, 4, 7, STORAGE_PRIVATE);
		emit(body, OP_FUNCTION, 1, 5, 0, 2);
		emit(body, OP_LABEL, 6);
		emit(body, OP_BRANCH_CONDITIONAL, 1, 8, 9);
		emit(body, OP_LABEL, 8);
		emit(body, OP_STORE, 7, 1);
		emit(body, OP_BRANCH, 10);
		emit(body, OP_LABEL, 9);
		emit(body, OP_STORE, 7, 1);
		emit(body, OP_BRANCH, 10);
		emit(body, OP_LABEL, 10);
		emit(body, OP_LOAD, 3, 11, 7);
		emit(body, OP_RETURN);
		emit(body, OP_FUNCTION_END);

		int[] module = buildModule(12, body);
		LocalZeroes.Result result = LocalZeroes.apply(module);
		assertFalse(result.changed());
		assertSame(module, result.words());

		int[] broken = new int[] {0x1234, 0, 0, 1, 0};
		LocalZeroes.Result brokenResult = LocalZeroes.apply(broken);
		assertFalse(brokenResult.changed());
		assertArrayEquals(broken, brokenResult.words());
	}
}
