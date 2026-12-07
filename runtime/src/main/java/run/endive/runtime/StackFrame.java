package run.endive.runtime;

import static run.endive.wasm.types.ValType.sizeOf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import run.endive.wasm.types.AnnotatedInstruction;
import run.endive.wasm.types.OpCode;
import run.endive.wasm.types.ValType;
import run.endive.wasm.types.Value;

/**
 * Represents a frame, doesn't hold the stack, just local variables and the `pc` which
 * is the program counter in this function. Instead of keeping an absolute pointer
 * to positions in code the program counter is relative to the function and we store it
 * here so we know where to resume when we return from an inner function call.
 * This also means it's not possible to set the program counter to an instruction in another function
 * on accident, as this is not allowed in the spec. You can only jump to instructions
 * within the function you are in and only specific places.
 */
@SuppressWarnings("AvoidCommonTypeNames")
public class StackFrame {
    private final List<AnnotatedInstruction> code;
    private AnnotatedInstruction currentInstruction;

    private final int funcId;
    private int pc;
    private final long[] locals;
    private final Object[] localRefs;
    private final ValType[] localTypes;
    private final int[] localIdx;
    private final int paramCount;
    private final int paramSlots;
    private final Instance instance;

    private final List<CtrlFrame> ctrlStack = new ArrayList<>();

    public StackFrame(Instance instance, int funcId, long[] args) {
        this(
                instance,
                funcId,
                args,
                null,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList());
    }

    StackFrame(
            Instance instance,
            int funcId,
            long[] args,
            Object[] refArgs,
            List<ValType> argsTypes,
            List<ValType> localTypes,
            List<AnnotatedInstruction> code) {
        this.code = code;
        this.instance = instance;
        this.funcId = funcId;
        this.paramCount = argsTypes.size();
        this.paramSlots = sizeOf(argsTypes);
        this.locals = Arrays.copyOf(args, paramSlots + sizeOf(localTypes));
        this.localRefs = new Object[this.locals.length];
        if (refArgs != null) {
            System.arraycopy(refArgs, 0, this.localRefs, 0, refArgs.length);
        }
        int localsSize = argsTypes.size() + localTypes.size();
        this.localTypes = new ValType[localsSize];
        for (int i = 0; i < argsTypes.size(); i++) {
            this.localTypes[i] = argsTypes.get(i);
        }
        for (int i = 0; i < localTypes.size(); i++) {
            this.localTypes[argsTypes.size() + i] = localTypes.get(i);
        }
        this.localIdx = new int[localsSize];

        // initialize local indexes
        int j = 0;
        for (int i = 0; i < this.localTypes.length; i++) {
            this.localIdx[i] = j;
            if (!localType(i).isV128()) {
                j += 1;
            } else {
                j += 2;
            }
        }

        initDeclaredLocals();
    }

    // Declared locals come after the params and start at zero, or null for references.
    private void initDeclaredLocals() {
        for (int i = paramCount; i < localTypes.length; i++) {
            var type = localTypes[i];
            var idx = localIdx[i];
            if (type.isV128()) {
                locals[idx] = Value.zero(ValType.I64);
                locals[idx + 1] = Value.zero(ValType.I64);
            } else if (type.isReference()) {
                locals[idx] = Value.REF_NULL_VALUE;
            } else {
                locals[idx] = Value.zero(type);
            }
        }
    }

    void reset(long[] args) {
        reset(args, null);
    }

    // Restarts the frame for a call to the same function: args holds only the params,
    // so the declared locals go back to their initial values.
    void reset(long[] args, Object[] refArgs) {
        System.arraycopy(args, 0, locals, 0, paramSlots);
        initDeclaredLocals();
        Arrays.fill(localRefs, null);
        if (refArgs != null) {
            System.arraycopy(refArgs, 0, localRefs, 0, refArgs.length);
        }
        pc = 0;
    }

    int funcId() {
        return funcId;
    }

    ValType localType(int i) {
        return this.localTypes[i];
    }

    public int localIndexOf(int idx) {
        return this.localIdx[idx];
    }

    void setLocal(int i, long v) {
        this.locals[i] = v;
    }

    long local(int i) {
        return locals[i];
    }

    void setLocalRef(int i, Object ref) {
        this.localRefs[i] = ref;
        this.locals[i] = (ref == null) ? Value.REF_NULL_VALUE : 0;
    }

    Object localRef(int i) {
        return localRefs[i];
    }

    @Override
    public String toString() {
        var nameSec = instance.module().nameSection();
        var id = "[" + funcId + "]";
        if (nameSec != null) {
            var funcName = nameSec.nameOfFunction(funcId);
            if (funcName != null) {
                id = funcName + id;
            }
        }
        return id + "\n\tpc=" + pc + " locals=" + Arrays.toString(locals);
    }

    AnnotatedInstruction loadCurrentInstruction() {
        currentInstruction = code.get(pc++);
        return currentInstruction;
    }

    int currentPc() {
        return pc - 1;
    }

    boolean isLastBlock() {
        return currentInstruction.depth() == 0;
    }

    boolean terminated() {
        return pc >= code.size();
    }

    void pushCtrl(CtrlFrame ctrlFrame) {
        ctrlStack.add(ctrlFrame);
    }

    void pushCtrl(OpCode opcode, int startValues, int returnValues, int height) {
        ctrlStack.add(new CtrlFrame(opcode, startValues, returnValues, height));
    }

    void pushCtrl(OpCode opcode, int startValues, int returnValues, int height, int pc) {
        ctrlStack.add(new CtrlFrame(opcode, startValues, returnValues, height, pc));
    }

    int ctrlStackSize() {
        return ctrlStack.size();
    }

    CtrlFrame popCtrl() {
        var ctrlFrame = ctrlStack.remove(ctrlStack.size() - 1);
        return ctrlFrame;
    }

    CtrlFrame popCtrl(int n) {
        int mostRecentCallHeight = ctrlStack.size();
        while (true) {
            if (ctrlStack.get(--mostRecentCallHeight).opCode == OpCode.CALL) {
                break;
            }
        }
        var finalHeight = ctrlStack.size() - (mostRecentCallHeight + n + 1);
        CtrlFrame ctrlFrame = null;
        while (ctrlStack.size() > finalHeight) {
            ctrlFrame = popCtrl();
        }
        return ctrlFrame;
    }

    CtrlFrame popCtrlTillCall() {
        while (true) {
            var ctrlFrame = popCtrl();
            if (ctrlFrame.opCode == OpCode.CALL) {
                return ctrlFrame;
            }
        }
    }

    void jumpTo(int newPc) {
        pc = newPc;
    }

    static void doControlTransfer(CtrlFrame ctrlFrame, MStack stack) {
        doControlTransfer(ctrlFrame, ctrlFrame.endValues, stack);
    }

    static void doControlTransfer(CtrlFrame ctrlFrame, int endResults, MStack stack) {
        long[] returns = new long[endResults];
        Object[] returnRefs = new Object[endResults];
        Object[] stackRefArray = stack.refArray();
        for (int i = 0; i < returns.length; i++) {
            if (stack.size() > 0) {
                if (stackRefArray != null) {
                    returnRefs[i] = stackRefArray[stack.size() - 1];
                }
                returns[i] = stack.pop();
            }
        }

        stack.clearRefsTo(ctrlFrame.height);
        while (stack.size() > ctrlFrame.height) {
            stack.pop();
        }

        for (int i = 0; i < returns.length; i++) {
            int idx = returns.length - 1 - i;
            long value = returns[idx];
            Object ref = returnRefs[idx];
            if (ref != null) {
                // Was a ref (real Object or NULL_REF sentinel for null GC ref)
                stack.pushRef(ref == MStack.NULL_REF ? null : ref);
            } else {
                stack.push(value);
            }
        }
    }
}
