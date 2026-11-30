package dev.vitrail.glsl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class DebugNamesTest {

	private static final int MAGIC = 0x07230203;
	private static final int OP_NAME = 5;
	private static final int OP_MEMBER_NAME = 6;
	private static final int OP_TYPE_VOID = 19;
	private static final int OP_TYPE_FLOAT = 22;
	private static final int OP_TYPE_STRUCT = 30;
	private static final int OP_TYPE_POINTER = 32;
	private static final int OP_TYPE_FUNCTION = 33;
	private static final int OP_FUNCTION = 54;
	private static final int OP_FUNCTION_END = 56;
	private static final int OP_VARIABLE = 59;
	private static final int OP_LABEL = 248;
	private static final int OP_RETURN = 253;

	private static final int STORAGE_UNIFORM = 2;
	private static final int STORAGE_PRIVATE = 6;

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
	void stripsPrivateAndFunctionNamesWhileKeepingUniformAndFunctionBodyIntact() {
		// IDs: 1=void, 2=fnType, 3=float, 4=blockStruct, 5=ptrUniformBlock,
		//      6=uniformVar, 7=ptrPrivateFloat, 8=privateVar, 9=mainFn, 10=label
		List<Integer> body = new ArrayList<>();
		emit(body, OP_NAME, 4, 0x00424F55);          // kept: block struct type
		emit(body, OP_MEMBER_NAME, 4, 0, 0x000078);  // kept: block member
		emit(body, OP_NAME, 6, 0x0075626F);          // kept: Uniform var
		emit(body, OP_NAME, 8, 0x00626961);          // dropped: Private var
		emit(body, OP_NAME, 9, 0x006D6169);          // dropped: function
		emit(body, OP_TYPE_VOID, 1);
		emit(body, OP_TYPE_FUNCTION, 2, 1);
		emit(body, OP_TYPE_FLOAT, 3);
		emit(body, OP_TYPE_STRUCT, 4, 3);
		emit(body, OP_TYPE_POINTER, 5, STORAGE_UNIFORM, 4);
		emit(body, OP_VARIABLE, 5, 6, STORAGE_UNIFORM);
		emit(body, OP_TYPE_POINTER, 7, STORAGE_PRIVATE, 3);
		emit(body, OP_VARIABLE, 7, 8, STORAGE_PRIVATE);
		emit(body, OP_FUNCTION, 1, 9, 0, 2);
		emit(body, OP_LABEL, 10);
		emit(body, OP_RETURN);
		emit(body, OP_FUNCTION_END);

		int[] module = buildModule(11, body);
		DebugNames.Result full = DebugNames.strip(module);
		DebugNames.Result fast = DebugNames.stripValidated(module);

		assertTrue(full.changed());
		assertEquals(2, full.dropped());
		assertEquals(full.dropped(), fast.dropped());
		assertArrayEquals(full.words(), fast.words());
		assertTrue(LocalZeroes.readable(full.words()));
	}
}
