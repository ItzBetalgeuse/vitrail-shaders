package dev.vitrail.glsl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gives every variable a compiled module can read before writing the zero it reads under Iris.
 * <p>
 * <strong>Why a pass on the SPIR-V and not a rule for packs.</strong> GLSL leaves a variable
 * declared without an initialiser undefined until it is written, so a pack that reads one first
 * has a defect, and one that shows nowhere on the platform it was written on: measured against
 * Iris at the same spot, on the same machine, the pack reads zero there. Compiled through shaderc
 * the {@code OpVariable} stays bare, and what the Vulkan driver hands back changed with the face
 * being drawn and with every edit to the shader's text, which is what a register left over from
 * the previous work looks like. Complementary Unbound's {@code GetComplexLightVolume} accumulates
 * into a {@code vec4} it never zeroes when its corner leak fix is on, and that was a hand black on
 * one face and black lines along every far shore, both gone with that one variable started at
 * zero, and the face then reading the byte Iris reads. The pack is wrong and the picture Iris
 * shows is the one packs were tuned against, so this engine reproduces the zero.
 * <p>
 * <strong>Why here and not in the translated text.</strong> An initialiser written into the GLSL
 * has to know the type of each variable, arrays and structs included, and has to find every
 * declaration in every scope of every unit the pack ships. The SPIR-V already carries both: a
 * variable is one instruction naming its pointer type, and {@code OpConstantNull} zeroes every
 * type a bare variable of a pack has, the opaque handles being the ones it refuses and the ones
 * no GLSL declares bare.
 * <p>
 * <strong>Only the variables that need it, and that was measured.</strong> Zeroing every bare
 * variable of a module cost eight percent of the frame on Complementary Unbound at its Ultra
 * profile, on a bench where the two states ran in one launch a pack reload apart: twelve hundred
 * locals in one fragment stage, most of them the compiler's own temporaries, plus a hundred
 * globals, and the driver did not fold those stores away. So the pass works out which variables
 * some path can read before any store reaches them, by the ordinary definite-assignment walk over
 * each function's blocks, and only those get the zero. Calls are summarised rather than feared:
 * glslang hands every argument over as a pointer to a temporary, so a function is first asked
 * which of its parameters and which globals it may read before writing, and which it writes on
 * every path that returns, and a call site reads and defines accordingly. The summaries start at
 * the most conservative answer and the module is walked again until none moves, which GLSL's ban
 * on recursion makes finite: the call graph is a directed acyclic graph, the functions are walked
 * in the order the module lists them, and each round settles at least one more level of callers
 * above their callees. A global is judged from the entry point, since that is where an invocation
 * starts.
 * <p>
 * <strong>Where the walk is conservative and where it is blind.</strong> A store through an access
 * chain writes one component and so defines nothing, and a callee this module does not define
 * reads everything and defines nothing: both err towards the zero. A pointer the walk cannot
 * trace to a variable, which would take a pointer chosen by {@code OpPhi} or {@code OpSelect} or
 * handed back by a call, is left alone; glslang emits none of those for GLSL, which has no pointer
 * values.
 * <p>
 * <strong>The optimised road.</strong> A module shaderc optimised before this pass saw it has had
 * its variables rewritten into values, and a read of one never written is then an {@code OpUndef}
 * rather than a bare variable. Those become the null constant of their type as well, so a
 * compute compiled at the performance level reads its zero like a fragment compiled at none.
 */
public final class LocalZeroes {

	/**
	 * What the module cache hashes into its key for this pass: any change to what the pass emits
	 * for a given module bumps it, so that a blob zeroed by the old walk is never served under the
	 * new one, with nothing in the log to say why.
	 */
	public static final String VERSION = "locals-2";

	/**
	 * What one pass did to one module.
	 *
	 * @param variables the bare variables given an initialiser
	 * @param undefs    the undefined values given a constant instead
	 */
	public record Result(int[] words, int variables, int undefs) {

		/** Whether the module came back changed at all. */
		public boolean changed() {
			return this.variables > 0 || this.undefs > 0;
		}
	}

	private static final int MAGIC = 0x07230203;

	private static final int HEADER_WORDS = 5;

	private static final int OP_UNDEF = 1;
	private static final int OP_ENTRY_POINT = 15;
	private static final int OP_TYPE_FIRST = 19;
	private static final int OP_TYPE_LAST = 39;
	private static final int OP_TYPE_IMAGE = 25;
	private static final int OP_TYPE_SAMPLER = 26;
	private static final int OP_TYPE_SAMPLED_IMAGE = 27;
	private static final int OP_TYPE_ARRAY = 28;
	private static final int OP_TYPE_RUNTIME_ARRAY = 29;
	private static final int OP_TYPE_STRUCT = 30;
	private static final int OP_TYPE_OPAQUE = 31;
	private static final int OP_TYPE_POINTER = 32;
	private static final int OP_TYPE_FORWARD_POINTER = 39;
	private static final int OP_CONSTANT_NULL = 46;
	private static final int OP_FUNCTION = 54;
	private static final int OP_FUNCTION_PARAMETER = 55;
	private static final int OP_FUNCTION_END = 56;
	private static final int OP_FUNCTION_CALL = 57;
	private static final int OP_VARIABLE = 59;
	private static final int OP_LOAD = 61;
	private static final int OP_STORE = 62;
	private static final int OP_COPY_MEMORY = 63;
	private static final int OP_ACCESS_CHAIN = 65;
	private static final int OP_IN_BOUNDS_ACCESS_CHAIN = 66;
	private static final int OP_PTR_ACCESS_CHAIN = 67;
	private static final int OP_COPY_OBJECT = 83;
	private static final int OP_LABEL = 248;
	private static final int OP_BRANCH = 249;
	private static final int OP_BRANCH_CONDITIONAL = 250;
	private static final int OP_SWITCH = 251;
	private static final int OP_KILL = 252;
	private static final int OP_RETURN = 253;
	private static final int OP_RETURN_VALUE = 254;
	private static final int OP_UNREACHABLE = 255;
	private static final int OP_TERMINATE_INVOCATION = 4416;

	private static final int STORAGE_PRIVATE = 6;
	private static final int STORAGE_FUNCTION = 7;

	/** The instruction header of an OpConstantNull, three words long. */
	private static final int CONSTANT_NULL_HEAD = (3 << 16) | OP_CONSTANT_NULL;

	/** The instruction header of an OpVariable that carries an initialiser, five words long. */
	private static final int VARIABLE_WITH_INITIALISER_HEAD = (5 << 16) | OP_VARIABLE;

	/**
	 * How many rounds the summaries get before the pass stops refining them. Walked in the
	 * module's order, a chain of callers each listed before its callee settles one level a round,
	 * and no pack's call graph is anywhere near this deep; a module that has not settled by then
	 * keeps its conservative summaries and zeroes more, never less.
	 */
	private static final int MOST_ROUNDS = 32;

	private LocalZeroes() {
	}

	/**
	 * The module with every variable some path reads before writing initialised to zero, and
	 * every undefined value replaced by the zero of its type.
	 *
	 * @param words the module in the platform's word order, the magic number first
	 * @return the same array when nothing needed changing or the module could not be read as
	 *         SPIR-V, a new one otherwise
	 */
	public static Result apply(int[] words) {
		int firstFunction = firstFunctionOrInvalid(words);
		if (firstFunction < 0) {
			return new Result(words, 0, 0);
		}

		int idBound = Math.min(Math.max(words[3], 1), words.length);
		Types types = new Types(idBound);
		List<Integer> entryPoints = new ArrayList<>();
		List<Integer> privateIds = new ArrayList<>();
		List<Integer> privateAt = new ArrayList<>();
		Map<Integer, Integer> undefAt = new LinkedHashMap<>();

		// Single pre-function scan collecting types, entry points, module-scope private variables,
		// and global OpUndefs. In SPIR-V all OpType*, OpEntryPoint, and StorageClass Private
		// OpVariable instructions strictly precede the first OpFunction.
		int at = HEADER_WORDS;
		while (at < firstFunction) {
			int count = words[at] >>> 16;
			int opcode = words[at] & 0xFFFF;
			if (opcode >= OP_TYPE_FIRST && opcode <= OP_TYPE_LAST
					&& opcode != OP_TYPE_FORWARD_POINTER && count >= 2) {
				types.record(words, at, opcode, count);
			} else if (opcode == OP_ENTRY_POINT && count >= 3) {
				entryPoints.add(words[at + 2]);
			} else if (opcode == OP_VARIABLE && count == 4 && words[at + 3] == STORAGE_PRIVATE) {
				if (types.zeroablePointee(words[at + 1]) >= 0) {
					privateIds.add(words[at + 2]);
					privateAt.add(at);
				}
			} else if (opcode == OP_UNDEF && count == 3 && types.zeroable(words[at + 1])) {
				undefAt.put(at, words[at + 1]);
			}

			at += count;
		}

		int[] privateIdArray = new int[privateIds.size()];
		for (int i = 0; i < privateIdArray.length; i++) {
			privateIdArray[i] = privateIds.get(i);
		}

		int[] scratchDirect = new int[idBound];
		int[] scratchAlias = new int[idBound];
		Arrays.fill(scratchDirect, -1);
		Arrays.fill(scratchAlias, -1);

		List<Function> functions = new ArrayList<>();
		at = firstFunction;
		while (at < words.length) {
			int count = words[at] >>> 16;
			if ((words[at] & 0xFFFF) == OP_FUNCTION) {
				Function function = Function.read(words, at, types, privateIdArray,
						scratchDirect, scratchAlias, undefAt);
				functions.add(function);
				at = function.end;
				continue;
			}

			at += count;
		}

		// The variables to zero, keyed by the position of their instruction.
		Map<Integer, Integer> zeroAt = new LinkedHashMap<>();
		readFirst(words, idBound, functions, entryPoints, privateIdArray, privateAt, types,
				scratchDirect, scratchAlias, zeroAt);

		if (zeroAt.isEmpty() && undefAt.isEmpty()) {
			return new Result(words, 0, 0);
		}

		// One null constant per pointee type, in first-use order so the output is deterministic.
		// An undefined value keeps its own id, and its constant is declared where a new one would
		// be: behind the type, which stands before every use of the value wherever the value was.
		Map<Integer, Integer> nulls = new LinkedHashMap<>();
		Map<Integer, List<Integer>> undefsByType = new LinkedHashMap<>();
		int bound = words[3];
		for (int pointee : zeroAt.values()) {
			if (!nulls.containsKey(pointee)) {
				nulls.put(pointee, bound++);
			}
		}

		for (Map.Entry<Integer, Integer> undef : undefAt.entrySet()) {
			undefsByType.computeIfAbsent(undef.getValue(), _ -> new ArrayList<>())
					.add(words[undef.getKey() + 2]);
		}

		int[] out = new int[words.length + 3 * nulls.size() + zeroAt.size()];
		System.arraycopy(words, 0, out, 0, HEADER_WORDS);
		out[3] = bound;
		int to = HEADER_WORDS;
		at = HEADER_WORDS;
		while (at < words.length) {
			int count = words[at] >>> 16;
			int opcode = words[at] & 0xFFFF;
			Integer pointee = zeroAt.get(at);
			if (pointee != null) {
				out[to] = VARIABLE_WITH_INITIALISER_HEAD;
				out[to + 1] = words[at + 1];
				out[to + 2] = words[at + 2];
				out[to + 3] = words[at + 3];
				out[to + 4] = nulls.get(pointee);
				to += 5;
				at += count;
				continue;
			}

			if (undefAt.containsKey(at)) {
				// Declared behind its type instead, under the same id.
				at += count;
				continue;
			}

			System.arraycopy(words, at, out, to, count);
			to += count;
			at += count;

			// Right behind the type it zeroes: that is after the type and before any pointer to it,
			// so before any variable of it, wherever the module declares those. A struct or an
			// array is a type like any other here, which is what a textual initialiser could not
			// have said in one line. A forward pointer declaration names no type of its own.
			if (opcode >= OP_TYPE_FIRST && opcode <= OP_TYPE_LAST && opcode != OP_TYPE_FORWARD_POINTER
					&& count >= 2) {
				int type = words[at - count + 1];
				Integer zero = nulls.get(type);
				if (zero != null) {
					out[to] = CONSTANT_NULL_HEAD;
					out[to + 1] = type;
					out[to + 2] = zero;
					to += 3;
				}

				List<Integer> undefIds = undefsByType.get(type);
				if (undefIds != null) {
					for (int i = 0; i < undefIds.size(); i++) {
						out[to] = CONSTANT_NULL_HEAD;
						out[to + 1] = type;
						out[to + 2] = undefIds.get(i);
						to += 3;
					}
				}
			}
		}

		return new Result(out, zeroAt.size(), undefAt.size());
	}

	/**
	 * Whether the words can be walked as SPIR-V at all: the magic number first, and every
	 * instruction's word count keeping inside the module. Shared with {@link DebugNames}, which
	 * walks the same words for its own reason and needs the same guarantee before it indexes an
	 * operand: past this, an instruction that declares four words HAS four words.
	 */
	static boolean readable(int[] words) {
		return firstFunctionOrInvalid(words) >= 0;
	}

	/**
	 * Validates the SPIR-V header and every instruction word count in a single pass, returning the
	 * word offset of the first {@code OpFunction} (or {@code words.length} if there are none), or
	 * {@code -1} if the module is malformed.
	 */
	static int firstFunctionOrInvalid(int[] words) {
		if (words.length < HEADER_WORDS || words[0] != MAGIC) {
			return -1;
		}

		int firstFunction = words.length;
		int at = HEADER_WORDS;
		while (at < words.length) {
			int word = words[at];
			int count = word >>> 16;
			if (count == 0 || at + count > words.length) {
				return -1;
			}

			if (firstFunction == words.length && (word & 0xFFFF) == OP_FUNCTION) {
				firstFunction = at;
			}

			at += count;
		}

		return firstFunction;
	}

	/**
	 * The type declarations of a module, which all stand before its first function: each type's
	 * opcode and the types it is made of. Stored in dense arrays indexed by SPIR-V id with
	 * memoized zeroability, falling back to maps only for malformed ids outside the module bound.
	 */
	private static final class Types {

		private static final byte UNKNOWN = 0;
		private static final byte NOT_ZEROABLE = 1;
		private static final byte ZEROABLE = 2;

		private final int[] opcodes;
		private final int[] pointees;
		private final int[][] members;
		private final byte[] zeroableMemo;
		private Map<Integer, Integer> extraOpcodes;
		private Map<Integer, Integer> extraPointees;
		private Map<Integer, int[]> extraMembers;

		Types(int idBound) {
			this.opcodes = new int[idBound];
			this.pointees = new int[idBound];
			this.members = new int[idBound][];
			this.zeroableMemo = new byte[idBound];
		}

		void record(int[] words, int at, int opcode, int count) {
			int id = words[at + 1];
			if (id > 0 && id < this.opcodes.length) {
				this.opcodes[id] = opcode;
				if (opcode == OP_TYPE_POINTER && count >= 4) {
					this.pointees[id] = words[at + 3];
				} else if (opcode == OP_TYPE_ARRAY && count >= 3) {
					this.members[id] = new int[] {words[at + 2]};
				} else if (opcode == OP_TYPE_STRUCT) {
					int[] made = new int[count - 2];
					System.arraycopy(words, at + 2, made, 0, made.length);
					this.members[id] = made;
				}
				return;
			}

			if (this.extraOpcodes == null) {
				this.extraOpcodes = new HashMap<>();
				this.extraPointees = new HashMap<>();
				this.extraMembers = new HashMap<>();
			}

			this.extraOpcodes.put(id, opcode);
			if (opcode == OP_TYPE_POINTER && count >= 4) {
				this.extraPointees.put(id, words[at + 3]);
			} else if (opcode == OP_TYPE_ARRAY && count >= 3) {
				this.extraMembers.put(id, new int[] {words[at + 2]});
			} else if (opcode == OP_TYPE_STRUCT) {
				int[] made = new int[count - 2];
				System.arraycopy(words, at + 2, made, 0, made.length);
				this.extraMembers.put(id, made);
			}
		}

		/**
		 * The pointee a null constant would name for a variable of this pointer type, or -1 when
		 * that pointee is not one {@code OpConstantNull} may name.
		 */
		int zeroablePointee(int pointerType) {
			int pointee;
			if (pointerType > 0 && pointerType < this.pointees.length) {
				pointee = this.pointees[pointerType];
				if (pointee == 0) {
					return -1;
				}
			} else if (this.extraPointees != null) {
				Integer extra = this.extraPointees.get(pointerType);
				if (extra == null) {
					return -1;
				}
				pointee = extra;
			} else {
				return -1;
			}

			return zeroable(pointee) ? pointee : -1;
		}

		/**
		 * Whether {@code OpConstantNull} may name this type: anything but an opaque handle, a
		 * runtime array, a pointer, or a composite holding one of those at any depth.
		 */
		boolean zeroable(int type) {
			boolean inRange = type > 0 && type < this.opcodes.length;
			if (inRange) {
				byte cached = this.zeroableMemo[type];
				if (cached != UNKNOWN) {
					return cached == ZEROABLE;
				}
			}

			int opcode;
			if (inRange) {
				opcode = this.opcodes[type];
			} else {
				Integer extra = this.extraOpcodes == null ? null : this.extraOpcodes.get(type);
				opcode = extra == null ? 0 : extra;
			}

			if (opcode == 0
					|| opcode == OP_TYPE_IMAGE
					|| opcode == OP_TYPE_SAMPLER
					|| opcode == OP_TYPE_SAMPLED_IMAGE
					|| opcode == OP_TYPE_RUNTIME_ARRAY
					|| opcode == OP_TYPE_OPAQUE
					|| opcode == OP_TYPE_POINTER) {
				if (inRange) {
					this.zeroableMemo[type] = NOT_ZEROABLE;
				}
				return false;
			}

			if (inRange) {
				// Guard against malformed cyclic type definitions before recursing.
				this.zeroableMemo[type] = NOT_ZEROABLE;
			}

			int[] sub = inRange ? this.members[type]
					: (this.extraMembers == null ? null : this.extraMembers.get(type));
			if (sub != null) {
				for (int i = 0; i < sub.length; i++) {
					if (!zeroable(sub[i])) {
						return false;
					}
				}
			}

			if (inRange) {
				this.zeroableMemo[type] = ZEROABLE;
			}

			return true;
		}
	}

	/** One basic block of a function: where its instructions start and end, and where it goes. */
	private record Block(int start, int end, int[] successors, boolean returns) {
	}

	/**
	 * What a call site may assume of a function, over its parameters and then the module's bare
	 * globals: which it can read before it writes them, and which it has written on every path
	 * that returns.
	 */
	private record Summary(BitSet readsFirst, BitSet defines) {

		/** The summary of a function nothing is known about: reads everything, defines nothing. */
		static Summary unknown(int shared) {
			BitSet reads = new BitSet(shared);
			reads.set(0, shared);

			return new Summary(reads, new BitSet(shared));
		}
	}

	/**
	 * One function, read once: its blocks, precomputed CFG predecessors, and compact tables of its
	 * tracked pointer ids and alias ids.
	 */
	private static final class Function {

		final int id;
		final int end;
		final int parameters;
		final int shared;
		final Block[] blocks;
		final int[][] predecessors;
		final int[] directIds;
		final int[] directIndices;
		final int[] aliasIds;
		final int[] aliasIndices;
		final int[] localAt;

		Function(int id, int end, int parameters, int shared, Block[] blocks, int[][] predecessors,
				int[] directIds, int[] directIndices, int[] aliasIds, int[] aliasIndices,
				int[] localAt) {
			this.id = id;
			this.end = end;
			this.parameters = parameters;
			this.shared = shared;
			this.blocks = blocks;
			this.predecessors = predecessors;
			this.directIds = directIds;
			this.directIndices = directIndices;
			this.aliasIds = aliasIds;
			this.aliasIndices = aliasIndices;
			this.localAt = localAt;
		}

		static Function read(int[] words, int start, Types types, int[] privateIds,
				int[] scratchDirect, int[] scratchAlias, Map<Integer, Integer> undefAt) {
			int id = words[start + 2];
			int bound = scratchDirect.length;
			List<Block> blocks = new ArrayList<>();
			Map<Integer, Integer> labelToBlock = new HashMap<>();
			IntList directIds = new IntList();
			IntList directIndices = new IntList();
			IntList aliasIds = new IntList();
			IntList aliasIndices = new IntList();
			IntList localAt = new IntList();
			Map<Integer, Integer> extraDirect = null;
			Map<Integer, Integer> extraAlias = null;

			int parameters = 0;
			int at = start + (words[start] >>> 16);
			while (at < words.length && (words[at] & 0xFFFF) == OP_FUNCTION_PARAMETER) {
				if (types.zeroablePointee(words[at + 1]) >= 0) {
					int paramId = words[at + 2];
					directIds.add(paramId);
					directIndices.add(parameters);
					if (paramId > 0 && paramId < bound) {
						scratchDirect[paramId] = parameters;
					} else {
						if (extraDirect == null) {
							extraDirect = new HashMap<>();
						}
						extraDirect.put(paramId, parameters);
					}
				}

				parameters++;
				at += words[at] >>> 16;
			}

			for (int k = 0; k < privateIds.length; k++) {
				int privId = privateIds[k];
				int idx = parameters + k;
				if (privId > 0 && privId < bound) {
					scratchDirect[privId] = idx;
				} else {
					if (extraDirect == null) {
						extraDirect = new HashMap<>();
					}
					extraDirect.put(privId, idx);
				}
			}

			int shared = parameters + privateIds.length;
			int blockStart = -1;
			while (at < words.length) {
				int count = words[at] >>> 16;
				int opcode = words[at] & 0xFFFF;
				if (opcode == OP_FUNCTION_END) {
					at += count;
					break;
				}

				if (opcode == OP_LABEL) {
					blockStart = at;
					labelToBlock.put(words[at + 1], blocks.size());
				} else if (opcode == OP_VARIABLE && count == 4 && words[at + 3] == STORAGE_FUNCTION) {
					if (types.zeroablePointee(words[at + 1]) >= 0) {
						int varId = words[at + 2];
						int idx = shared + localAt.size();
						directIds.add(varId);
						directIndices.add(idx);
						localAt.add(at);
						if (varId > 0 && varId < bound) {
							scratchDirect[varId] = idx;
						} else {
							if (extraDirect == null) {
								extraDirect = new HashMap<>();
							}
							extraDirect.put(varId, idx);
						}
					}
				} else if (opcode == OP_UNDEF && count == 3 && types.zeroable(words[at + 1])) {
					undefAt.put(at, words[at + 1]);
				} else if (opcode == OP_ACCESS_CHAIN || opcode == OP_IN_BOUNDS_ACCESS_CHAIN
						|| opcode == OP_PTR_ACCESS_CHAIN || opcode == OP_COPY_OBJECT) {
					int src = words[at + 3];
					int base = lookupBase(src, scratchDirect, scratchAlias, extraDirect, extraAlias);
					if (base >= 0) {
						int aliasId = words[at + 2];
						aliasIds.add(aliasId);
						aliasIndices.add(base);
						if (aliasId > 0 && aliasId < bound) {
							scratchAlias[aliasId] = base;
						} else {
							if (extraAlias == null) {
								extraAlias = new HashMap<>();
							}
							extraAlias.put(aliasId, base);
						}
					}
				} else if (terminator(opcode)) {
					blocks.add(new Block(blockStart, at + count, successors(words, at),
							opcode == OP_RETURN || opcode == OP_RETURN_VALUE));
					blockStart = -1;
				}

				at += count;
			}

			// Clear touched scratch entries so the next function starts clean.
			for (int i = 0; i < directIds.size(); i++) {
				int did = directIds.get(i);
				if (did > 0 && did < bound) {
					scratchDirect[did] = -1;
				}
			}

			for (int i = 0; i < privateIds.length; i++) {
				int pid = privateIds[i];
				if (pid > 0 && pid < bound) {
					scratchDirect[pid] = -1;
				}
			}

			for (int i = 0; i < aliasIds.size(); i++) {
				int aid = aliasIds.get(i);
				if (aid > 0 && aid < bound) {
					scratchAlias[aid] = -1;
				}
			}

			int blockCount = blocks.size();
			Block[] blockArray = blocks.toArray(Block[]::new);
			int[] predCounts = new int[blockCount];
			for (int b = 0; b < blockCount; b++) {
				for (int label : blockArray[b].successors) {
					Integer target = labelToBlock.get(label);
					if (target != null) {
						predCounts[target]++;
					}
				}
			}

			int[][] predecessors = new int[blockCount][];
			for (int b = 0; b < blockCount; b++) {
				predecessors[b] = predCounts[b] == 0 ? EMPTY_INTS : new int[predCounts[b]];
			}

			Arrays.fill(predCounts, 0);
			for (int b = 0; b < blockCount; b++) {
				for (int label : blockArray[b].successors) {
					Integer target = labelToBlock.get(label);
					if (target != null) {
						int t = target;
						predecessors[t][predCounts[t]++] = b;
					}
				}
			}

			return new Function(id, at, parameters, shared, blockArray, predecessors,
					directIds.toArray(), directIndices.toArray(), aliasIds.toArray(),
					aliasIndices.toArray(), localAt.toArray());
		}

		int tracked() {
			return this.shared + this.localAt.length;
		}
	}

	private static final int[] EMPTY_INTS = new int[0];

	private static final class IntList {

		private int[] data = new int[16];
		private int size;

		void add(int value) {
			if (this.size == this.data.length) {
				this.data = Arrays.copyOf(this.data, this.data.length * 2);
			}
			this.data[this.size++] = value;
		}

		int size() {
			return this.size;
		}

		int get(int index) {
			return this.data[index];
		}

		int[] toArray() {
			return this.size == 0 ? EMPTY_INTS : Arrays.copyOf(this.data, this.size);
		}
	}

	/**
	 * Puts into {@code zeroAt} every bare variable of the module that some path reads before a
	 * store reaches it: a local by the walk of its function, a global by the walk of each entry
	 * point, the functions' summaries refined together until none moves.
	 */
	private static void readFirst(int[] words, int idBound, List<Function> functions,
			List<Integer> entryPoints, int[] privateIds, List<Integer> privateAt, Types types,
			int[] scratchDirect, int[] scratchAlias, Map<Integer, Integer> zeroAt) {
		int funcCount = functions.size();
		Function[] funcArray = functions.toArray(Function[]::new);
		Summary[] summaries = new Summary[funcCount];
		BitSet[] needs = new BitSet[funcCount];
		int[] idToFunc = new int[idBound];
		Arrays.fill(idToFunc, -1);
		Map<Integer, Integer> extraIdToFunc = null;
		for (int i = 0; i < funcCount; i++) {
			Function function = funcArray[i];
			summaries[i] = Summary.unknown(function.shared);
			needs[i] = new BitSet(function.tracked());
			if (function.id > 0 && function.id < idBound) {
				idToFunc[function.id] = i;
			} else {
				if (extraIdToFunc == null) {
					extraIdToFunc = new HashMap<>();
				}
				extraIdToFunc.put(function.id, i);
			}
		}

		for (int round = 0; round < MOST_ROUNDS; round++) {
			boolean moved = false;
			for (int i = 0; i < funcCount; i++) {
				Function function = funcArray[i];
				BitSet read = needs[i];
				read.clear();
				Summary summary = walk(words, function, privateIds, funcArray, summaries,
						idToFunc, extraIdToFunc, scratchDirect, scratchAlias, read);
				if (!summary.equals(summaries[i])) {
					summaries[i] = summary;
					moved = true;
				}
			}

			if (!moved) {
				break;
			}
		}

		for (int i = 0; i < funcCount; i++) {
			Function function = funcArray[i];
			BitSet read = needs[i];
			boolean root = entryPoints.contains(function.id);
			for (int index = read.nextSetBit(0); index >= 0; index = read.nextSetBit(index + 1)) {
				int position;
				if (index >= function.shared) {
					position = function.localAt[index - function.shared];
				} else if (root && index >= function.parameters) {
					position = privateAt.get(index - function.parameters);
				} else {
					continue;
				}

				zeroAt.put(position, types.zeroablePointee(words[position + 1]));
			}
		}
	}

	/**
	 * The must-analysis over one function: what is definitely stored on every path into each
	 * block, the entry starting empty and every other block full, the sets only ever shrinking.
	 * Marks in {@code read} every tracked pointer some block reads while it is not yet stored, and
	 * returns what the function's parameters and the globals look like from a call site.
	 */
	private static Summary walk(int[] words, Function function, int[] privateIds,
			Function[] functions, Summary[] summaries, int[] idToFunc,
			Map<Integer, Integer> extraIdToFunc, int[] scratchDirect, int[] scratchAlias,
			BitSet read) {
		int tracked = function.tracked();
		Block[] blocks = function.blocks;
		int blockCount = blocks.length;
		if (blockCount == 0) {
			return Summary.unknown(function.shared);
		}

		int bound = scratchDirect.length;
		Map<Integer, Integer> extraDirect = null;
		Map<Integer, Integer> extraAlias = null;
		for (int i = 0; i < function.directIds.length; i++) {
			int did = function.directIds[i];
			if (did > 0 && did < bound) {
				scratchDirect[did] = function.directIndices[i];
			} else {
				if (extraDirect == null) {
					extraDirect = new HashMap<>();
				}
				extraDirect.put(did, function.directIndices[i]);
			}
		}

		for (int k = 0; k < privateIds.length; k++) {
			int pid = privateIds[k];
			int idx = function.parameters + k;
			if (pid > 0 && pid < bound) {
				scratchDirect[pid] = idx;
			} else {
				if (extraDirect == null) {
					extraDirect = new HashMap<>();
				}
				extraDirect.put(pid, idx);
			}
		}

		for (int i = 0; i < function.aliasIds.length; i++) {
			int aid = function.aliasIds[i];
			if (aid > 0 && aid < bound) {
				scratchAlias[aid] = function.aliasIndices[i];
			} else {
				if (extraAlias == null) {
					extraAlias = new HashMap<>();
				}
				extraAlias.put(aid, function.aliasIndices[i]);
			}
		}

		try {
			BitSet[] in = new BitSet[blockCount];
			BitSet[] out = new BitSet[blockCount];
			for (int index = 0; index < blockCount; index++) {
				in[index] = new BitSet(tracked);
				if (index > 0) {
					in[index].set(0, tracked);
				}

				out[index] = new BitSet(tracked);
				transfer(words, function, blocks[index], in[index], out[index], functions,
						summaries, idToFunc, extraIdToFunc, scratchDirect, scratchAlias,
						extraDirect, extraAlias, null);
			}

			BitSet meet = new BitSet(tracked);
			boolean moved = true;
			while (moved) {
				moved = false;
				for (int index = 1; index < blockCount; index++) {
					int[] preds = function.predecessors[index];
					if (preds.length == 0) {
						continue;
					}

					meet.clear();
					meet.set(0, tracked);
					for (int p = 0; p < preds.length; p++) {
						meet.and(out[preds[p]]);
					}

					if (!meet.equals(in[index])) {
						in[index].clear();
						in[index].or(meet);
						transfer(words, function, blocks[index], in[index], out[index], functions,
								summaries, idToFunc, extraIdToFunc, scratchDirect, scratchAlias,
								extraDirect, extraAlias, null);
						moved = true;
					}
				}
			}

			// What is defined on every path that returns: a path that kills never hands anything
			// back, so it does not weaken the meet. A function with no returning block defines
			// everything.
			BitSet defined = new BitSet(tracked);
			defined.set(0, tracked);
			BitSet scratchOut = meet;
			for (int index = 0; index < blockCount; index++) {
				transfer(words, function, blocks[index], in[index], scratchOut, functions,
						summaries, idToFunc, extraIdToFunc, scratchDirect, scratchAlias,
						extraDirect, extraAlias, read);
				if (blocks[index].returns) {
					defined.and(out[index]);
				}
			}

			return new Summary(read.get(0, function.shared), defined.get(0, function.shared));
		} finally {
			for (int i = 0; i < function.directIds.length; i++) {
				int did = function.directIds[i];
				if (did > 0 && did < bound) {
					scratchDirect[did] = -1;
				}
			}

			for (int k = 0; k < privateIds.length; k++) {
				int pid = privateIds[k];
				if (pid > 0 && pid < bound) {
					scratchDirect[pid] = -1;
				}
			}

			for (int i = 0; i < function.aliasIds.length; i++) {
				int aid = function.aliasIds[i];
				if (aid > 0 && aid < bound) {
					scratchAlias[aid] = -1;
				}
			}
		}
	}

	/**
	 * Runs one block from {@code in} into {@code defined} (reused without cloning). With
	 * {@code read} given, also marks every pointer the block reads while it is not yet stored.
	 */
	private static void transfer(int[] words, Function function, Block block, BitSet in,
			BitSet defined, Function[] functions, Summary[] summaries, int[] idToFunc,
			Map<Integer, Integer> extraIdToFunc, int[] direct, int[] aliases,
			Map<Integer, Integer> extraDirect, Map<Integer, Integer> extraAlias, BitSet read) {
		defined.clear();
		defined.or(in);
		int at = block.start;
		int end = block.end;
		while (at < end) {
			int word = words[at];
			int count = word >>> 16;
			int opcode = word & 0xFFFF;
			switch (opcode) {
				case OP_STORE -> define(words[at + 1], defined, direct, extraDirect);
				case OP_LOAD -> use(words[at + 3], defined, direct, aliases, extraDirect,
						extraAlias, read);
				case OP_COPY_MEMORY -> {
					use(words[at + 2], defined, direct, aliases, extraDirect, extraAlias, read);
					define(words[at + 1], defined, direct, extraDirect);
				}
				case OP_FUNCTION_CALL -> call(words, at, function, functions, summaries, idToFunc,
						extraIdToFunc, direct, aliases, extraDirect, extraAlias, defined, read);
				default -> {
				}
			}

			at += count;
		}
	}

	/**
	 * A call: each argument the callee may read first is read here, each one it writes on every
	 * path is defined here, and the globals go the same way under the callee's own indices.
	 */
	private static void call(int[] words, int at, Function caller, Function[] functions,
			Summary[] summaries, int[] idToFunc, Map<Integer, Integer> extraIdToFunc, int[] direct,
			int[] aliases, Map<Integer, Integer> extraDirect, Map<Integer, Integer> extraAlias,
			BitSet defined, BitSet read) {
		int count = words[at] >>> 16;
		int calleeId = words[at + 3];
		int slot;
		if (calleeId > 0 && calleeId < idToFunc.length) {
			slot = idToFunc[calleeId];
		} else {
			Integer extra = extraIdToFunc == null ? null : extraIdToFunc.get(calleeId);
			slot = extra == null ? -1 : extra;
		}

		Function callee = slot >= 0 ? functions[slot] : null;
		Summary summary = slot >= 0 ? summaries[slot] : null;
		for (int argument = 0; argument + 4 < count; argument++) {
			int pointer = words[at + 4 + argument];
			if (summary == null || summary.readsFirst().get(argument)) {
				use(pointer, defined, direct, aliases, extraDirect, extraAlias, read);
			}

			if (summary != null && summary.defines().get(argument)) {
				define(pointer, defined, direct, extraDirect);
			}
		}

		if (callee == null || summary == null) {
			// A callee this module does not define reads every global and defines none.
			if (read != null) {
				for (int k = caller.parameters; k < caller.shared; k++) {
					if (!defined.get(k)) {
						read.set(k);
					}
				}
			}

			return;
		}

		int globals = caller.shared - caller.parameters;
		for (int k = 0; k < globals; k++) {
			int here = caller.parameters + k;
			int there = callee.parameters + k;
			if (read != null && summary.readsFirst().get(there) && !defined.get(here)) {
				read.set(here);
			}

			if (summary.defines().get(there)) {
				defined.set(here);
			}
		}
	}

	/** A store through the variable's own pointer defines it whole; one through a chain does not. */
	private static void define(int pointer, BitSet defined, int[] direct,
			Map<Integer, Integer> extraDirect) {
		int whole = lookupDirect(pointer, direct, extraDirect);
		if (whole >= 0) {
			defined.set(whole);
		}
	}

	/** A read of a pointer: the tracked variable behind it, if not yet stored, needs its zero. */
	private static void use(int pointer, BitSet defined, int[] direct, int[] aliases,
			Map<Integer, Integer> extraDirect, Map<Integer, Integer> extraAlias, BitSet read) {
		if (read == null) {
			return;
		}

		int base = lookupBase(pointer, direct, aliases, extraDirect, extraAlias);
		if (base >= 0 && !defined.get(base)) {
			read.set(base);
		}
	}

	private static int lookupDirect(int pointer, int[] direct, Map<Integer, Integer> extraDirect) {
		if (pointer > 0 && pointer < direct.length) {
			return direct[pointer];
		}

		if (extraDirect != null) {
			Integer extra = extraDirect.get(pointer);
			return extra == null ? -1 : extra;
		}

		return -1;
	}

	private static int lookupBase(int pointer, int[] direct, int[] aliases,
			Map<Integer, Integer> extraDirect, Map<Integer, Integer> extraAlias) {
		if (pointer > 0 && pointer < direct.length) {
			int d = direct[pointer];
			return d >= 0 ? d : aliases[pointer];
		}

		if (extraDirect != null) {
			Integer d = extraDirect.get(pointer);
			if (d != null) {
				return d;
			}
		}

		if (extraAlias != null) {
			Integer a = extraAlias.get(pointer);
			if (a != null) {
				return a;
			}
		}

		return -1;
	}

	private static boolean terminator(int opcode) {
		return opcode == OP_BRANCH || opcode == OP_BRANCH_CONDITIONAL || opcode == OP_SWITCH
				|| opcode == OP_KILL || opcode == OP_RETURN || opcode == OP_RETURN_VALUE
				|| opcode == OP_UNREACHABLE || opcode == OP_TERMINATE_INVOCATION;
	}

	/** The labels a terminator can go to. A switch's literals are read as single words. */
	private static int[] successors(int[] words, int at) {
		int count = words[at] >>> 16;
		int opcode = words[at] & 0xFFFF;
		if (opcode == OP_BRANCH) {
			return new int[] {words[at + 1]};
		}

		if (opcode == OP_BRANCH_CONDITIONAL) {
			return new int[] {words[at + 2], words[at + 3]};
		}

		if (opcode == OP_SWITCH) {
			int cases = Math.max(0, (count - 4 + 1) / 2);
			int[] targets = new int[1 + cases];
			targets[0] = words[at + 2];
			int write = 1;
			for (int label = at + 4; label < at + count; label += 2) {
				targets[write++] = words[label];
			}
			return write == targets.length ? targets : Arrays.copyOf(targets, write);
		}

		return EMPTY_INTS;
	}
}
