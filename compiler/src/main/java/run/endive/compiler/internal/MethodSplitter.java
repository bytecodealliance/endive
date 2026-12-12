package run.endive.compiler.internal;

import static java.lang.invoke.MethodType.methodType;
import static org.objectweb.asm.Type.INT_TYPE;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.Type.getType;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;
import static run.endive.compiler.internal.Compiler.emitFunction;
import static run.endive.compiler.internal.Compiler.emitInstruction;
import static run.endive.compiler.internal.Compiler.emitLocalsDefaultInit;
import static run.endive.compiler.internal.CompilerUtil.MAX_METHOD_PARAMETER_SLOTS;
import static run.endive.compiler.internal.CompilerUtil.abiEntries;
import static run.endive.compiler.internal.CompilerUtil.emitInvokeStatic;
import static run.endive.compiler.internal.CompilerUtil.emitJvmToLong;
import static run.endive.compiler.internal.CompilerUtil.emitLoadAbiValue;
import static run.endive.compiler.internal.CompilerUtil.emitLoadValue;
import static run.endive.compiler.internal.CompilerUtil.emitLongToJvm;
import static run.endive.compiler.internal.CompilerUtil.emitStoreAbiValue;
import static run.endive.compiler.internal.CompilerUtil.emitStoreValue;
import static run.endive.compiler.internal.CompilerUtil.hasTooManyParameters;
import static run.endive.compiler.internal.CompilerUtil.jvmParameterTypes;
import static run.endive.compiler.internal.CompilerUtil.jvmReturnType;
import static run.endive.compiler.internal.CompilerUtil.jvmTypes;
import static run.endive.compiler.internal.CompilerUtil.localType;
import static run.endive.compiler.internal.CompilerUtil.methodTypeFor;
import static run.endive.compiler.internal.CompilerUtil.slotCount;
import static run.endive.compiler.internal.Emitters.emitDefaultReturn;
import static run.endive.compiler.internal.ShadedRefs.CHECK_INTERRUPTION;

import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.wasm.types.FunctionBody;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.ValType;

/**
 * Splits functions too large for HotSpot to JIT into smaller methods. See
 * compiler/METHOD_SPLITTING.md.
 */
final class MethodSplitter {

    /** How to split one function. */
    static final class Plan {
        final int totalSize;
        final boolean trampoline;
        // index of the first instruction of each chunk
        final int[] starts;
        // trampoline only: operand-stack types each chunk receives through the frame
        final ValType[][] entryStacks;
        // trampoline only: chunks per driver, all of them when there are no sub-drivers
        final int groupSize;

        private Plan(
                int totalSize,
                boolean trampoline,
                int[] starts,
                ValType[][] entryStacks,
                int groupSize) {
            this.totalSize = totalSize;
            this.trampoline = trampoline;
            this.starts = starts;
            this.entryStacks = entryStacks;
            this.groupSize = groupSize;
        }

        boolean isTrampoline() {
            return trampoline;
        }

        int chunkCount() {
            return starts.length;
        }
    }

    private static final Type LONG_ARRAY_TYPE = Type.getType(long[].class);
    private static final ValType[] EMPTY_STACK = new ValType[0];

    private static final int MIN_INSTRUCTIONS = 200;
    // ASM widens the jumps of a method over 32 KB after it is measured: stay well under 64 KB.
    private static final int MAX_CHUNK_SIZE = Math.min(Compiler.HUGE_METHOD_LIMIT, 48000);
    private static final int SWITCH_CUT_MIN_TARGETS = 8;
    private static final int MAX_TRAMPOLINE_CHUNKS = 4096;
    private static final int MAX_SPILL = 8;
    private static final int CHUNK_BASE_COST = 64;
    private static final int LOCAL_SYNC_COST = 10;
    private static final int MAX_PLAN_ROUNDS = 8;
    private static final int PC_DONE = -1;

    private final Context ctx;
    private final FunctionType type;
    private final FunctionBody body;
    private final List<CompilerInstruction> instructions;
    private final int totalLocals;
    // trampoline frame: the locals (a v128 takes two), the PC, then the spilled operand stack
    private final int[] frameIndex;
    private final int pcIndex;
    private final int spillBase;
    private final Type returnType;
    private final String funcName;
    private final String chunkClass;
    private final Map<Long, Label> labels = new HashMap<>();
    private final Map<Long, Integer> labelPositions = new HashMap<>();
    private final Set<Long> visitedTargets = new HashSet<>();

    // bytecode size of the whole function after each instruction
    private int[] sizes;
    private final Map<Long, Frame<BasicValue>> labelFrames = new HashMap<>();
    // by chunk start: how much a measured chunk exceeded its estimate
    private final Map<Integer, Integer> directExcess = new HashMap<>();
    private final Map<Integer, Integer> trampolineExcess = new HashMap<>();

    private MethodSplitter(Context ctx, List<CompilerInstruction> instructions) {
        this.ctx = ctx;
        this.type = ctx.getType();
        this.body = ctx.getBody();
        this.instructions = instructions;
        this.totalLocals = type.params().size() + body.localTypes().size();
        this.frameIndex = new int[totalLocals];
        int index = 0;
        for (int i = 0; i < totalLocals; i++) {
            frameIndex[i] = index;
            index += abiEntries(localType(type, body, i));
        }
        this.pcIndex = index;
        this.spillBase = index + 1;
        this.returnType = getType(jvmReturnType(type));
        this.funcName = ctx.methodNameForFunc(ctx.getId());
        this.chunkClass = ctx.classNameForFuncGroup(ctx.internalClassName(), ctx.getId());
        for (var ins : instructions) {
            for (long target : ins.labelTargets()) {
                labels.putIfAbsent(target, new Label());
            }
        }
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() == CompilerOpCode.LABEL && labels.containsKey(ins.operand(0))) {
                labelPositions.put(ins.operand(0), i);
            }
        }
    }

    /**
     * Returns how to split the function compiled by {@code ctx}, or null to keep it whole. {@code
     * frameCtx} is the same function with the slot layout of trampoline chunks.
     */
    static Plan plan(Context ctx, Context frameCtx, List<CompilerInstruction> instructions) {
        var type = ctx.getType();
        if (instructions.size() <= MIN_INSTRUCTIONS
                || hasTooManyParameters(type)
                || type.hasObjectRefParams()
                || type.hasObjectRefReturns()
                || ctx.getBody().localTypes().stream().anyMatch(ValType::isObjectRef)) {
            return null;
        }
        var splitter = new MethodSplitter(ctx, instructions);
        var method = splitter.measure();
        int totalSize = splitter.sizes[instructions.size() - 1];
        if (totalSize <= MAX_CHUNK_SIZE || !splitter.analyze(method)) {
            return null;
        }
        var branches = splitter.branches();
        if (branches == null) {
            return null;
        }
        boolean direct = splitter.canSplitDirect();
        Plan plan = null;
        for (int round = 0; round < MAX_PLAN_ROUNDS; round++) {
            int[] starts = direct ? splitter.planDirect(branches) : null;
            direct = starts != null;
            Plan next =
                    starts != null
                            ? new Plan(totalSize, false, starts, null, 0)
                            : splitter.planTrampoline(totalSize, branches);
            if (next == null) {
                break;
            }
            plan = next;
            if (!splitter.addExcess(plan, measureChunks(plan, ctx, frameCtx, instructions))) {
                break;
            }
        }
        return plan == null || !plan.trampoline ? plan : splitter.withDriverGroups(plan);
    }

    /** Emits the function compiled by {@code ctx} as split by {@code plan}. */
    static void emit(
            Plan plan,
            ClassVisitor classWriter,
            Context ctx,
            Context frameCtx,
            List<CompilerInstruction> instructions,
            InstructionAdapter asm) {
        if (plan.trampoline) {
            new MethodSplitter(frameCtx, instructions).emitTrampoline(plan, classWriter, ctx, asm);
        } else {
            new MethodSplitter(ctx, instructions).emitDirect(plan.starts, classWriter, asm);
        }
    }

    private MethodNode measure() {
        String descriptor = methodTypeFor(type).toMethodDescriptorString();
        var method =
                new MethodNode(
                        Opcodes.ASM9,
                        Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                        "measure",
                        descriptor,
                        null,
                        null);
        var asm = new InstructionAdapter(method);
        int[] ends = new int[instructions.size()];
        emitLocalsDefaultInit(ctx, type, body, asm);
        for (int i = 0; i < instructions.size(); i++) {
            emitInstruction(ctx, labels, visitedTargets, instructions.get(i), asm);
            ends[i] = method.instructions.size();
        }

        // written into a class, the label after each instruction gives its exact offset
        var writer =
                new SizeRecorder()
                        .visitMethod(Opcodes.ACC_STATIC, "measure", descriptor, null, null);
        var nodes = method.instructions.toArray();
        sizes = new int[instructions.size()];
        int node = 0;
        for (int i = 0; i < ends.length; i++) {
            for (; node < ends[i]; node++) {
                nodes[node].accept(writer);
            }
            sizes[i] = offset(writer);
        }
        return method;
    }

    // The exact bytecode size of each chunk of the plan.
    private static int[] measureChunks(
            Plan plan, Context ctx, Context frameCtx, List<CompilerInstruction> instructions) {
        var recorder = new SizeRecorder();
        var splitter = new MethodSplitter(plan.trampoline ? frameCtx : ctx, instructions);
        if (plan.trampoline) {
            splitter.emitChunks(plan, recorder);
        } else {
            emitFunction(
                    recorder,
                    splitter.funcName,
                    methodTypeFor(splitter.type),
                    true,
                    asm -> splitter.emitDirect(plan.starts, recorder, asm));
        }
        int[] chunkSizes = new int[plan.starts.length];
        for (int k = 0; k < chunkSizes.length; k++) {
            // a direct split runs chunk 0 in the function's own method
            String name = k == 0 && !plan.trampoline ? splitter.funcName : splitter.chunkName(k);
            chunkSizes[k] = recorder.sizes.get(name);
        }
        return chunkSizes;
    }

    // Records how much each chunk over the limit exceeded its estimate; false if none is over.
    private boolean addExcess(Plan plan, int[] chunkSizes) {
        var excess = plan.trampoline ? trampolineExcess : directExcess;
        boolean over = false;
        for (int k = 0; k < chunkSizes.length; k++) {
            if (chunkSizes[k] > MAX_CHUNK_SIZE) {
                int from = plan.starts[k];
                int to = k + 1 < plan.starts.length ? plan.starts[k + 1] : instructions.size();
                int estimate =
                        plan.trampoline ? trampolineChunkCost(from, to) : bytecodeSize(from, to);
                excess.merge(from, chunkSizes[k] - estimate, Math::max);
                over = true;
            }
        }
        return over;
    }

    private int bytecodeSize(int from, int to) {
        return sizes[to - 1] - (from == 0 ? 0 : sizes[from - 1]);
    }

    private boolean analyze(MethodNode method) {
        method.visitEnd();
        Frame<BasicValue>[] frames;
        try {
            var analyzer = new Analyzer<>(new BasicInterpreter());
            // ASM's operation count is quadratic in the method size; keep only its memory cap
            analyzer.setComputeLimits(400 << 20, Long.MAX_VALUE);
            frames = analyzer.analyzeAndComputeMaxs(ctx.internalClassName(), method);
        } catch (AnalyzerException | RuntimeException e) {
            return false;
        }
        for (var label : labels.entrySet()) {
            if (label.getValue().info instanceof LabelNode) {
                int pos = method.instructions.indexOf((LabelNode) label.getValue().info);
                if (pos >= 0 && pos < frames.length && frames[pos] != null) {
                    labelFrames.put(label.getKey(), frames[pos]);
                }
            }
        }
        return true;
    }

    // Every branch as {source index, target index}, or null if a target is not placed.
    private List<int[]> branches() {
        List<int[]> branches = new ArrayList<>();
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            switch (ins.opcode()) {
                case GOTO:
                case IFEQ:
                case IFNE:
                case SWITCH:
                    for (long target : ins.labelTargets()) {
                        Integer pos = labelPositions.get(target);
                        if (pos == null) {
                            return null;
                        }
                        branches.add(new int[] {i, pos});
                    }
                    break;
                default:
                    break;
            }
        }
        return branches;
    }

    private boolean canSplitDirect() {
        int slots = 2; // Memory, Instance
        for (ValType param : type.params()) {
            slots += slotCount(param);
        }
        for (ValType local : body.localTypes()) {
            slots += slotCount(local);
        }
        return slots <= MAX_METHOD_PARAMETER_SLOTS
                && instructions.stream()
                        .noneMatch(ins -> ins.opcode() == CompilerOpCode.TRY_CATCH_BLOCK);
    }

    // Chunk starts for a direct split, or null. A cut after a label ends a chunk with it.
    private int[] planDirect(List<int[]> branches) {
        Set<Integer> loopHeaders = new HashSet<>();
        for (int[] branch : branches) {
            if (branch[1] <= branch[0]) {
                loopHeaders.add(branch[1]);
            }
        }

        TreeSet<Integer> candidates = new TreeSet<>();
        for (var label : labelPositions.entrySet()) {
            int pos = label.getValue();
            if (!loopHeaders.contains(pos)
                    && !isCrossed(branches, pos, -1)
                    && isStackEmpty(label.getKey())) {
                candidates.add(pos);
            }
        }

        // Each target of a large br_table that can be cut must be, ignoring its own branches.
        Set<Integer> mandatory = new HashSet<>();
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.SWITCH
                    || ins.operands().distinct().count() < SWITCH_CUT_MIN_TARGETS) {
                continue;
            }
            for (long target : ins.operands().distinct().toArray()) {
                Integer pos = labelPositions.get(target);
                if (pos == null
                        || loopHeaders.contains(pos)
                        || isCrossed(branches, pos, i)
                        || !isStackEmpty(target)) {
                    continue;
                }
                candidates.add(pos);
                mandatory.add(pos);
            }
        }

        List<Integer> cuts = new ArrayList<>();
        int chunkStart = 0;
        int chunkStartSize = 0;
        int limit = directLimit(0);
        int lastCandidate = -1;
        for (int pos : candidates) {
            if (sizes[pos] - chunkStartSize > limit) {
                if (lastCandidate <= chunkStart) {
                    return null;
                }
                cuts.add(lastCandidate);
                chunkStart = lastCandidate;
                chunkStartSize = sizes[lastCandidate];
                limit = directLimit(lastCandidate + 1);
                if (sizes[pos] - chunkStartSize > limit) {
                    return null;
                }
            }
            if (!mandatory.contains(pos)) {
                lastCandidate = pos;
            } else if (pos > chunkStart) {
                cuts.add(pos);
                chunkStart = pos;
                chunkStartSize = sizes[pos];
                limit = directLimit(pos + 1);
            }
        }
        int totalSize = sizes[sizes.length - 1];
        if (totalSize - chunkStartSize > limit) {
            if (lastCandidate <= chunkStart) {
                return null;
            }
            cuts.add(lastCandidate);
            if (totalSize - sizes[lastCandidate] > directLimit(lastCandidate + 1)) {
                return null;
            }
        }
        if (cuts.isEmpty()) {
            return null;
        }

        int[] starts = new int[cuts.size() + 1];
        for (int k = 0; k < cuts.size(); k++) {
            starts[k + 1] = cuts.get(k) + 1;
        }
        // A switch target in another chunk must be the label that ends a chunk.
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.SWITCH) {
                continue;
            }
            for (int t = 0; t < ins.operandCount(); t++) {
                Integer pos = labelPositions.get(ins.operand(t));
                if (pos == null) {
                    return null;
                }
                if (chunkOf(starts, pos) != chunkOf(starts, i)
                        && Arrays.binarySearch(starts, pos + 1) < 0) {
                    return null;
                }
            }
        }
        return starts;
    }

    // Bytecode a direct chunk starting at instruction first may take before its call to the next.
    private int directLimit(int first) {
        return MAX_CHUNK_SIZE - directExcess.getOrDefault(first, 0);
    }

    // True if a branch other than a forward one from skipSwitch jumps over the end of pos.
    private static boolean isCrossed(List<int[]> branches, int pos, int skipSwitch) {
        for (int[] branch : branches) {
            int from = Math.min(branch[0], branch[1]);
            int to = Math.max(branch[0], branch[1]);
            if (from != skipSwitch && from <= pos && pos < to) {
                return true;
            }
        }
        return false;
    }

    private boolean isStackEmpty(long label) {
        Frame<BasicValue> frame = labelFrames.get(label);
        return frame != null && frame.getStackSize() == 0;
    }

    private Plan planTrampoline(int totalSize, List<int[]> branches) {
        TreeSet<Integer> candidates = new TreeSet<>();
        Map<Integer, ValType[]> stacks = new HashMap<>();
        candidates.add(0);
        stacks.put(0, EMPTY_STACK);
        for (var label : labelPositions.entrySet()) {
            ValType[] stack = spillableStack(label.getKey());
            if (stack != null) {
                candidates.add(label.getValue());
                stacks.put(label.getValue(), stack);
            }
        }

        // A try_table's declaration, range and handler must be in one chunk.
        for (int i = 0; i < instructions.size(); i++) {
            var ins = instructions.get(i);
            if (ins.opcode() != CompilerOpCode.TRY_CATCH_BLOCK) {
                continue;
            }
            Integer start = labelPositions.get(ins.operand(0));
            Integer end = labelPositions.get(ins.operand(1));
            Integer handler = labelPositions.get(ins.operand(2));
            if (start == null || end == null || handler == null) {
                return null;
            }
            int lo = Math.min(i, Math.min(start, Math.min(end, handler)));
            int hi = Math.max(i, Math.max(start, Math.max(end, handler)));
            candidates.subSet(lo + 1, hi + 1).clear();
        }

        int budget =
                MAX_CHUNK_SIZE - CHUNK_BASE_COST - Math.min(totalLocals, 16) * LOCAL_SYNC_COST * 2;
        for (int attempt = 0; attempt < 3; attempt++) {
            int attemptBudget = budget - (budget / 4) * attempt;
            if (attemptBudget < 512) {
                break;
            }
            int[] starts = planTrampolineStarts(attemptBudget, candidates, branches);
            if (starts != null) {
                ValType[][] entryStacks = new ValType[starts.length][];
                for (int k = 0; k < starts.length; k++) {
                    entryStacks[k] = stacks.get(starts[k]);
                }
                return new Plan(totalSize, true, starts, entryStacks, starts.length);
            }
        }
        return null;
    }

    private int[] planTrampolineStarts(
            int budget, NavigableSet<Integer> candidates, List<int[]> branches) {
        TreeSet<Integer> starts = new TreeSet<>();
        starts.add(0);
        int chunkBase = 0;
        int prev = -1;
        for (int c : candidates) {
            if (c == 0) {
                continue;
            }
            if (sizes[c - 1] - chunkBase > budget) {
                if (prev > starts.last()) {
                    starts.add(prev);
                    chunkBase = sizes[prev - 1];
                }
                if (sizes[c - 1] - chunkBase > budget) {
                    starts.add(c);
                    chunkBase = sizes[c - 1];
                }
            }
            prev = c;
        }

        for (int round = 0; ; round++) {
            for (int pass = 0; ; pass++) {
                List<Integer> forced = new ArrayList<>();
                for (int[] branch : branches) {
                    int sourceChunk = starts.floor(branch[0]);
                    int targetChunk = starts.floor(branch[1]);
                    if (sourceChunk != targetChunk && targetChunk != branch[1]) {
                        forced.add(branch[1]);
                    }
                }
                if (forced.isEmpty()) {
                    break;
                }
                for (int target : forced) {
                    if (!candidates.contains(target)) {
                        return null;
                    }
                    starts.add(target);
                }
                if (starts.size() > MAX_TRAMPOLINE_CHUNKS || pass > 64) {
                    return null;
                }
            }

            List<Integer> list = new ArrayList<>(starts);
            int oversized = -1;
            for (int k = 0; k < list.size(); k++) {
                int to = k + 1 < list.size() ? list.get(k + 1) : instructions.size();
                if (!trampolineChunkFits(list.get(k), to)) {
                    oversized = k;
                    break;
                }
            }
            if (oversized < 0) {
                break;
            }
            if (round > 64 || starts.size() > MAX_TRAMPOLINE_CHUNKS) {
                return null;
            }

            int from = list.get(oversized);
            int to = oversized + 1 < list.size() ? list.get(oversized + 1) : instructions.size();
            var inside = candidates.subSet(from + 1, to);
            if (inside.isEmpty()) {
                return null;
            }
            int split = inside.first();
            for (int c : inside) {
                if (!trampolineChunkFits(from, c)) {
                    break;
                }
                split = c;
            }
            starts.add(split);
        }

        if (starts.size() < 2 || starts.size() > MAX_TRAMPOLINE_CHUNKS) {
            return null;
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private boolean trampolineChunkFits(int from, int to) {
        return trampolineChunkCost(from, to) + trampolineExcess.getOrDefault(from, 0)
                <= MAX_CHUNK_SIZE;
    }

    // Estimated, without the transitions: measureChunks has the exact size.
    private int trampolineChunkCost(int from, int to) {
        var slice = instructions.subList(from, to);
        boolean[] touched = localsUsed(slice, true);
        boolean[] written = localsUsed(slice, false);
        int synced = 0;
        for (int i = 0; i < totalLocals; i++) {
            synced += (touched[i] ? 1 : 0) + (written[i] ? 1 : 0);
        }
        return bytecodeSize(from, to) + CHUNK_BASE_COST + synced * LOCAL_SYNC_COST;
    }

    // Locals the slice writes, and also those it reads if withReads.
    private boolean[] localsUsed(List<CompilerInstruction> slice, boolean withReads) {
        boolean[] used = new boolean[totalLocals];
        for (var ins : slice) {
            switch (ins.opcode()) {
                case LOCAL_GET:
                    if (withReads) {
                        used[(int) ins.operand(0)] = true;
                    }
                    break;
                case LOCAL_SET:
                case LOCAL_TEE:
                    used[(int) ins.operand(0)] = true;
                    break;
                default:
                    break;
            }
        }
        return used;
    }

    // Operand-stack types at the label if a trampoline chunk can start there, else null.
    private ValType[] spillableStack(long label) {
        Frame<BasicValue> frame = labelFrames.get(label);
        if (frame == null || frame.getStackSize() > MAX_SPILL) {
            return null;
        }
        ValType[] stack = new ValType[frame.getStackSize()];
        for (int i = 0; i < stack.length; i++) {
            BasicValue value = frame.getStack(i);
            Type valueType = value == null ? null : value.getType();
            if (valueType == null) {
                return null;
            }
            switch (valueType.getSort()) {
                case Type.INT:
                    stack[i] = ValType.I32;
                    break;
                case Type.LONG:
                    stack[i] = ValType.I64;
                    break;
                case Type.FLOAT:
                    stack[i] = ValType.F32;
                    break;
                case Type.DOUBLE:
                    stack[i] = ValType.F64;
                    break;
                default:
                    return null;
            }
        }
        return stack;
    }

    private static int chunkOf(int[] starts, int pos) {
        int i = Arrays.binarySearch(starts, pos);
        return i >= 0 ? i : -i - 2;
    }

    private int labelChunk(int[] starts, long label) {
        return chunkOf(starts, labelPositions.get(label));
    }

    private List<CompilerInstruction> chunkInstructions(int[] starts, int chunk) {
        int end = chunk + 1 < starts.length ? starts[chunk + 1] : instructions.size();
        return instructions.subList(starts[chunk], end);
    }

    private void emitDirect(int[] starts, ClassVisitor classWriter, InstructionAdapter asm) {
        var chunkType = directChunkType();
        emitLocalsDefaultInit(ctx, type, body, asm);
        emitDirectChunk(starts, 0, chunkType, asm);
        for (int k = 1; k < starts.length; k++) {
            int chunk = k;
            emitFunction(
                    classWriter,
                    chunkName(chunk),
                    chunkType,
                    true,
                    chunkAsm -> emitDirectChunk(starts, chunk, chunkType, chunkAsm));
        }
    }

    private void emitDirectChunk(
            int[] starts, int chunk, MethodType chunkType, InstructionAdapter asm) {
        Map<Long, Label> stubs = new HashMap<>();
        Set<Long> stubsEmitted = new HashSet<>();
        for (var ins : chunkInstructions(starts, chunk)) {
            if (ins.opcode() == CompilerOpCode.SWITCH
                    && ins.operands().anyMatch(target -> labelChunk(starts, target) != chunk)) {
                emitDirectSwitch(starts, chunk, ins, chunkType, stubs, stubsEmitted, asm);
            } else {
                emitInstruction(ctx, labels, visitedTargets, ins, asm);
            }
        }
        if (chunk + 1 < starts.length) {
            emitDirectChunkCall(chunk + 1, chunkType, asm);
        }
    }

    // Targets in other chunks jump to a stub that calls the chunk after the target label.
    private void emitDirectSwitch(
            int[] starts,
            int chunk,
            CompilerInstruction ins,
            MethodType chunkType,
            Map<Long, Label> stubs,
            Set<Long> stubsEmitted,
            InstructionAdapter asm) {
        if (ins.operands().anyMatch(visitedTargets::contains)) {
            emitInvokeStatic(asm, CHECK_INTERRUPTION);
        }
        int n = ins.operandCount() - 1;
        Label[] table = new Label[n];
        for (int i = 0; i < n; i++) {
            table[i] = directSwitchLabel(starts, chunk, ins.operand(i), stubs);
        }
        Label defaultLabel = directSwitchLabel(starts, chunk, ins.operand(n), stubs);
        asm.tableswitch(0, n - 1, defaultLabel, table);

        for (long target : ins.operands().distinct().toArray()) {
            int targetChunk = labelChunk(starts, target);
            if (targetChunk != chunk && stubsEmitted.add(target)) {
                asm.mark(stubs.get(target));
                emitDirectChunkCall(targetChunk + 1, chunkType, asm);
            }
        }
    }

    private Label directSwitchLabel(int[] starts, int chunk, long target, Map<Long, Label> stubs) {
        if (labelChunk(starts, target) == chunk) {
            return labels.get(target);
        }
        return stubs.computeIfAbsent(target, t -> new Label());
    }

    // (params..., Memory, Instance, locals...)
    private MethodType directChunkType() {
        var params = new ArrayList<Class<?>>(List.of(jvmParameterTypes(type)));
        params.add(Memory.class);
        params.add(Instance.class);
        params.addAll(List.of(jvmTypes(body.localTypes())));
        return methodType(jvmReturnType(type), params.toArray(new Class<?>[0]));
    }

    private void emitDirectChunkCall(int chunk, MethodType chunkType, InstructionAdapter asm) {
        int paramCount = type.params().size();
        for (int i = 0; i < paramCount; i++) {
            emitLoadValue(asm, ctx.localSlotIndex(i), localType(type, body, i));
        }
        asm.load(ctx.memorySlot(), OBJECT_TYPE);
        asm.load(ctx.instanceSlot(), OBJECT_TYPE);
        for (int i = paramCount; i < totalLocals; i++) {
            emitLoadValue(asm, ctx.localSlotIndex(i), localType(type, body, i));
        }
        asm.invokestatic(chunkClass, chunkName(chunk), chunkType.toMethodDescriptorString(), false);
        asm.areturn(returnType);
    }

    // Ends in the function's name, so extractFuncId still finds the function.
    private String chunkName(int chunk) {
        return "chunk" + chunk + "_" + funcName;
    }

    private String driverName(int group) {
        return "driver" + group + "_" + funcName;
    }

    private void emitTrampoline(
            Plan plan, ClassVisitor classWriter, Context entryCtx, InstructionAdapter asm) {
        emitDrivers(plan, plan.groupSize, classWriter, entryCtx, asm);
        emitChunks(plan, classWriter);
    }

    private MethodType trampolineChunkType() {
        return methodType(jvmReturnType(type), long[].class, Memory.class, Instance.class);
    }

    // The function's own method, which sets up the frame, and the sub-drivers if any.
    private void emitDrivers(
            Plan plan,
            int groupSize,
            ClassVisitor classWriter,
            Context entryCtx,
            InstructionAdapter asm) {
        int chunks = plan.starts.length;
        int maxSpill = 0;
        for (ValType[] stack : plan.entryStacks) {
            maxSpill = Math.max(maxSpill, stack.length);
        }
        var chunkType = trampolineChunkType();

        // slots from trySaveBaseSlot() on are free
        int frame = entryCtx.trySaveBaseSlot() + 8;
        asm.iconst(spillBase + maxSpill);
        asm.newarray(LONG_TYPE);
        asm.store(frame, LONG_ARRAY_TYPE);
        for (int i = 0; i < type.params().size(); i++) {
            emitLocalToFrame(asm, frame, i, entryCtx.localSlotIndex(i));
        }

        String descriptor = chunkType.toMethodDescriptorString();
        if (groupSize == chunks) {
            emitDriver(
                    entryCtx,
                    descriptor,
                    frame,
                    entryCtx.memorySlot(),
                    entryCtx.instanceSlot(),
                    0,
                    chunks,
                    asm);
            return;
        }
        emitGroupDriver(entryCtx, descriptor, frame, chunks, groupSize, asm);
        for (int first = 0; first < chunks; first += groupSize) {
            int start = first;
            int end = Math.min(first + groupSize, chunks);
            emitFunction(
                    classWriter,
                    driverName(start / groupSize),
                    chunkType,
                    true,
                    driverAsm -> emitDriver(entryCtx, descriptor, 0, 1, 2, start, end, driverAsm));
        }
    }

    private void emitChunks(Plan plan, ClassVisitor classWriter) {
        var chunkType = trampolineChunkType();
        for (int k = 0; k < plan.starts.length; k++) {
            int chunk = k;
            emitFunction(
                    classWriter,
                    chunkName(chunk),
                    chunkType,
                    true,
                    chunkAsm -> emitTrampolineChunk(plan, chunk, chunkAsm));
        }
    }

    // The plan with the fewest sub-drivers, none if the function's own method can hold the
    // driver, that keeps every driver method within the limit.
    private Plan withDriverGroups(Plan plan) {
        int chunks = plan.starts.length;
        int best = chunks;
        int bestSize = Integer.MAX_VALUE;
        int previous = -1;
        for (int groups = 1; groups <= chunks; groups++) {
            int groupSize = (chunks + groups - 1) / groups;
            if (groupSize == previous) {
                continue;
            }
            previous = groupSize;
            var recorder = new SizeRecorder();
            emitFunction(
                    recorder,
                    funcName,
                    methodTypeFor(type),
                    true,
                    asm -> emitDrivers(plan, groupSize, recorder, ctx, asm));
            int largest = Collections.max(recorder.sizes.values());
            if (largest < bestSize) {
                best = groupSize;
                bestSize = largest;
            }
            // more groups only make the function's own method larger
            if (largest <= MAX_CHUNK_SIZE
                    || (groups > 1 && recorder.sizes.get(funcName) > MAX_CHUNK_SIZE)) {
                break;
            }
        }
        return new Plan(plan.totalSize, true, plan.starts, plan.entryStacks, best);
    }

    // Runs chunks [first, end) until the PC is DONE, returning the result, or leaves the range,
    // returning a default value.
    private void emitDriver(
            Context entryCtx,
            String descriptor,
            int frame,
            int memory,
            int instance,
            int first,
            int end,
            InstructionAdapter asm) {
        Label loop = new Label();
        Label outside = new Label();
        Label afterChunk = new Label();
        Label[] cases = new Label[end - first];
        for (int i = 0; i < cases.length; i++) {
            cases[i] = new Label();
        }
        asm.mark(loop);
        emitInvokeStatic(asm, CHECK_INTERRUPTION);
        emitLoadPc(frame, asm);
        asm.tableswitch(first, end - 1, outside, cases);
        for (int k = first; k < end; k++) {
            asm.mark(cases[k - first]);
            emitDriverCall(chunkName(k), descriptor, frame, memory, instance, asm);
            if (k + 1 < end) {
                asm.goTo(afterChunk);
            }
        }
        asm.mark(afterChunk);
        emitReturnIfDone(frame, asm);
        asm.goTo(loop);
        asm.mark(outside);
        emitDefaultReturn(entryCtx, asm);
    }

    // Calls the sub-driver of the PC's group until the PC is DONE.
    private void emitGroupDriver(
            Context entryCtx,
            String descriptor,
            int frame,
            int chunks,
            int groupSize,
            InstructionAdapter asm) {
        int groups = (chunks + groupSize - 1) / groupSize;
        Label loop = new Label();
        Label invalidPc = new Label();
        Label popInvalidPc = new Label();
        Label afterGroup = new Label();
        Label[] cases = new Label[groups];
        for (int g = 0; g < groups; g++) {
            cases[g] = new Label();
        }
        asm.mark(loop);
        emitLoadPc(frame, asm);
        // no sub-driver runs a PC outside the chunks, so it would loop forever
        asm.dup();
        asm.iflt(popInvalidPc);
        asm.dup();
        asm.iconst(chunks);
        asm.ificmpge(popInvalidPc);
        asm.iconst(groupSize);
        asm.div(INT_TYPE);
        asm.tableswitch(0, groups - 1, invalidPc, cases);
        for (int g = 0; g < groups; g++) {
            asm.mark(cases[g]);
            emitDriverCall(
                    driverName(g),
                    descriptor,
                    frame,
                    entryCtx.memorySlot(),
                    entryCtx.instanceSlot(),
                    asm);
            if (g + 1 < groups) {
                asm.goTo(afterGroup);
            }
        }
        asm.mark(afterGroup);
        emitReturnIfDone(frame, asm);
        asm.goTo(loop);
        asm.mark(popInvalidPc);
        asm.pop();
        asm.mark(invalidPc);
        emitDefaultReturn(entryCtx, asm);
    }

    private void emitDriverCall(
            String method,
            String descriptor,
            int frame,
            int memory,
            int instance,
            InstructionAdapter asm) {
        asm.load(frame, LONG_ARRAY_TYPE);
        asm.load(memory, OBJECT_TYPE);
        asm.load(instance, OBJECT_TYPE);
        asm.invokestatic(chunkClass, method, descriptor, false);
    }

    private void emitLoadPc(int frame, InstructionAdapter asm) {
        asm.load(frame, LONG_ARRAY_TYPE);
        asm.iconst(pcIndex);
        asm.aload(LONG_TYPE);
        asm.visitInsn(Opcodes.L2I);
    }

    // Returns the result on the stack if the PC is DONE, else drops it.
    private void emitReturnIfDone(int frame, InstructionAdapter asm) {
        Label next = new Label();
        emitLoadPc(frame, asm);
        asm.iconst(PC_DONE);
        asm.ificmpne(next);
        asm.areturn(returnType);
        asm.mark(next);
        if (returnType.getSize() == 2) {
            asm.pop2();
        } else if (returnType.getSize() == 1) {
            asm.pop();
        }
    }

    private void emitTrampolineChunk(Plan plan, int chunk, InstructionAdapter asm) {
        var slice = chunkInstructions(plan.starts, chunk);
        asm.load(0, LONG_ARRAY_TYPE);
        asm.iconst(pcIndex);
        asm.lconst(PC_DONE);
        asm.astore(LONG_TYPE);

        // a write may be on one path only, so written locals are loaded too
        boolean[] touched = localsUsed(slice, true);
        boolean[] written = localsUsed(slice, false);
        for (int i = 0; i < totalLocals; i++) {
            if (touched[i]) {
                var localType = localType(type, body, i);
                emitLoadAbiValue(asm, localType, () -> asm.load(0, LONG_ARRAY_TYPE), frameIndex[i]);
                emitStoreValue(asm, ctx.localSlotIndex(i), localType);
            }
        }
        ValType[] stack = plan.entryStacks[chunk];
        for (int i = 0; i < stack.length; i++) {
            asm.load(0, LONG_ARRAY_TYPE);
            asm.iconst(spillBase + i);
            asm.aload(LONG_TYPE);
            emitLongToJvm(asm, stack[i]);
        }

        Label exit = new Label();
        Map<Integer, Label> stubs = new TreeMap<>();
        for (var ins : slice) {
            emitTrampolineInstruction(plan, chunk, ins, exit, stubs, asm);
        }
        emitTransition(plan, chunk + 1 < plan.starts.length ? chunk + 1 : PC_DONE, exit, asm);
        for (var stub : stubs.entrySet()) {
            asm.mark(stub.getValue());
            emitTransition(plan, stub.getKey(), exit, asm);
        }

        asm.mark(exit);
        for (int i = 0; i < totalLocals; i++) {
            if (written[i]) {
                emitLocalToFrame(asm, 0, i, ctx.localSlotIndex(i));
            }
        }
        asm.load(0, LONG_ARRAY_TYPE);
        asm.iconst(pcIndex);
        asm.load(ctx.trySaveBaseSlot() + 8, INT_TYPE);
        asm.visitInsn(Opcodes.I2L);
        asm.astore(LONG_TYPE);
        emitDefaultReturn(ctx, asm);
    }

    // [] -> [], local i from its JVM slot into the frame in frameSlot
    private void emitLocalToFrame(InstructionAdapter asm, int frameSlot, int i, int slot) {
        asm.load(frameSlot, LONG_ARRAY_TYPE);
        emitStoreAbiValue(asm, localType(type, body, i), slot, frameIndex[i]);
        asm.pop();
    }

    // Like emitInstruction, but a branch to another chunk becomes a transition.
    private void emitTrampolineInstruction(
            Plan plan,
            int chunk,
            CompilerInstruction ins,
            Label exit,
            Map<Integer, Label> stubs,
            InstructionAdapter asm) {
        int[] starts = plan.starts;
        switch (ins.opcode()) {
            case GOTO:
            case IFEQ:
            case IFNE:
                {
                    int target = labelChunk(starts, ins.operand(0));
                    if (target == chunk) {
                        break;
                    }
                    Label notTaken = new Label();
                    if (ins.opcode() == CompilerOpCode.IFEQ) {
                        asm.ifne(notTaken);
                    } else if (ins.opcode() == CompilerOpCode.IFNE) {
                        asm.ifeq(notTaken);
                    }
                    emitTransition(plan, target, exit, asm);
                    if (ins.opcode() != CompilerOpCode.GOTO) {
                        asm.mark(notTaken);
                    }
                    return;
                }
            case SWITCH:
                {
                    if (ins.operands().allMatch(target -> labelChunk(starts, target) == chunk)) {
                        break;
                    }
                    if (ins.operands().anyMatch(visitedTargets::contains)) {
                        emitInvokeStatic(asm, CHECK_INTERRUPTION);
                    }
                    int n = ins.operandCount() - 1;
                    Label[] table = new Label[n];
                    for (int i = 0; i < n; i++) {
                        table[i] = trampolineSwitchLabel(starts, chunk, ins.operand(i), stubs);
                    }
                    Label defaultLabel =
                            trampolineSwitchLabel(starts, chunk, ins.operand(n), stubs);
                    asm.tableswitch(0, n - 1, defaultLabel, table);
                    return;
                }
            default:
                break;
        }
        emitInstruction(ctx, labels, visitedTargets, ins, asm);
    }

    private Label trampolineSwitchLabel(
            int[] starts, int chunk, long target, Map<Integer, Label> stubs) {
        int targetChunk = labelChunk(starts, target);
        if (targetChunk == chunk) {
            return labels.get(target);
        }
        return stubs.computeIfAbsent(targetChunk, k -> new Label());
    }

    private void emitTransition(Plan plan, int targetChunk, Label exit, InstructionAdapter asm) {
        ValType[] stack = targetChunk == PC_DONE ? EMPTY_STACK : plan.entryStacks[targetChunk];
        int temp = ctx.trySaveBaseSlot() + 16;
        for (int i = stack.length - 1; i >= 0; i--) {
            emitJvmToLong(asm, stack[i]);
            asm.store(temp + i * 2, LONG_TYPE);
        }
        for (int i = 0; i < stack.length; i++) {
            asm.load(0, LONG_ARRAY_TYPE);
            asm.iconst(spillBase + i);
            asm.load(temp + i * 2, LONG_TYPE);
            asm.astore(LONG_TYPE);
        }
        asm.iconst(targetChunk);
        asm.store(ctx.trySaveBaseSlot() + 8, INT_TYPE);
        asm.goTo(exit);
    }

    // Writes methods into a throwaway class and records the exact bytecode size of each.
    private static final class SizeRecorder extends ClassVisitor {
        final Map<String, Integer> sizes = new HashMap<>();

        SizeRecorder() {
            super(Opcodes.ASM9, new ClassWriter(0));
            var writer = (ClassWriter) cv;
            writer.visit(
                    Opcodes.V11, Opcodes.ACC_PUBLIC, "Measure", null, "java/lang/Object", null);
            // as in a large class, every ldc takes its 3-byte form
            for (int i = 0; i < 256; i++) {
                writer.newUTF8("pad" + i);
            }
        }

        @Override
        public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
            var method = super.visitMethod(access, name, descriptor, signature, exceptions);
            return new MethodVisitor(Opcodes.ASM9, method) {
                @Override
                public void visitMaxs(int maxStack, int maxLocals) {
                    sizes.put(name, offset(method));
                    super.visitMaxs(maxStack, maxLocals);
                }
            };
        }
    }

    // The bytecode size so far of a method written by a ClassWriter.
    private static int offset(MethodVisitor method) {
        Label label = new Label();
        method.visitLabel(label);
        return label.getOffset();
    }
}
