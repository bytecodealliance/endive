package run.endive.compiler.internal;

import static java.lang.invoke.MethodType.methodType;
import static java.util.stream.Collectors.joining;
import static org.objectweb.asm.Type.DOUBLE_TYPE;
import static org.objectweb.asm.Type.FLOAT_TYPE;
import static org.objectweb.asm.Type.INT_TYPE;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.Type.getInternalName;
import static org.objectweb.asm.Type.getMethodDescriptor;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;
import static run.endive.wasm.types.Value.REF_NULL_VALUE;

import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.InstructionAdapter;
import run.endive.compiler.MethodPrefixer;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.wasm.WasmModule;
import run.endive.wasm.types.ExternalType;
import run.endive.wasm.types.FunctionBody;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.TagImport;
import run.endive.wasm.types.ValType;
import run.endive.wasm.types.Value;

final class CompilerUtil {

    private CompilerUtil() {}

    // the JVM's limit on the parameter slots of a method descriptor
    static final int MAX_METHOD_PARAMETER_SLOTS = 255;

    // funcTableIdx, tableIdx, Memory and Instance: the most any generated method appends
    private static final Class<?>[] CALL_INDIRECT_EXTRA_PARAMS = {
        int.class, int.class, Memory.class, Instance.class
    };

    // wasm parameter slots above this are boxed, to stay within the JVM's limit
    private static final int MAX_PARAMETER_COUNT =
            MAX_METHOD_PARAMETER_SLOTS - CALL_INDIRECT_EXTRA_PARAMS.length;

    private static final Method LONG_TO_F32;
    private static final Method LONG_TO_F64;
    private static final Method F32_TO_LONG;
    private static final Method F64_TO_LONG;

    static {
        try {
            LONG_TO_F32 = Value.class.getMethod("longToFloat", long.class);
            LONG_TO_F64 = Value.class.getMethod("longToDouble", long.class);
            F32_TO_LONG = Value.class.getMethod("floatToLong", float.class);
            F64_TO_LONG = Value.class.getMethod("doubleToLong", double.class);
        } catch (NoSuchMethodException e) {
            throw new AssertionError(e);
        }
    }

    // ClassWriter.setComputeLimits exists since ASM 9.11
    private static final boolean HAS_COMPUTE_LIMITS = hasComputeLimits();

    private static boolean hasComputeLimits() {
        try {
            new ClassWriter(0).setComputeLimits(Integer.MAX_VALUE, Long.MAX_VALUE);
            return true;
        } catch (NoSuchMethodError e) {
            return false;
        }
    }

    /**
     * Returns a {@link ClassWriter} computing stack map frames, with no limit on the work ASM does
     * to compute them.
     */
    public static ClassWriter newClassWriter() {
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        if (HAS_COMPUTE_LIMITS) {
            writer.setComputeLimits(Integer.MAX_VALUE, Long.MAX_VALUE);
        }
        return writer;
    }

    public static Class<?> jvmType(ValType type) {
        switch (type.opcode()) {
            case ValType.ID.I32:
                return int.class;
            case ValType.ID.Ref:
            case ValType.ID.RefNull:
                return type.isObjectRef() ? Object.class : int.class;
            case ValType.ID.I64:
                return long.class;
            case ValType.ID.F32:
                return float.class;
            case ValType.ID.F64:
                return double.class;
            default:
                throw new IllegalArgumentException("Unsupported ValType: " + type);
        }
    }

    private static final Type OBJECT_ASM_TYPE = Type.getType(Object.class);

    public static Type asmType(ValType type) {
        switch (type.opcode()) {
            case ValType.ID.I32:
                return INT_TYPE;
            case ValType.ID.Ref:
            case ValType.ID.RefNull:
                return type.isObjectRef() ? OBJECT_ASM_TYPE : INT_TYPE;
            case ValType.ID.I64:
                return LONG_TYPE;
            case ValType.ID.F32:
                return FLOAT_TYPE;
            case ValType.ID.F64:
                return DOUBLE_TYPE;
            default:
                throw new IllegalArgumentException("Unsupported type: " + type);
        }
    }

    public static ValType localType(FunctionType type, FunctionBody body, int localIndex) {
        if (localIndex < type.params().size()) {
            return type.params().get(localIndex);
        } else {
            return body.localTypes().get(localIndex - type.params().size());
        }
    }

    public static void emitLongToJvm(MethodVisitor asm, ValType type) {
        switch (type.opcode()) {
            case ValType.ID.I32:
                asm.visitInsn(Opcodes.L2I);
                return;
            case ValType.ID.Ref:
            case ValType.ID.RefNull:
                if (type.isObjectRef()) {
                    // GC refs are Objects - this conversion should not be called for them
                    // when unboxing from long[]. They come from Object[] instead.
                    return;
                }
                asm.visitInsn(Opcodes.L2I);
                return;
            case ValType.ID.I64:
                return;
            case ValType.ID.F32:
                emitInvokeStatic(asm, LONG_TO_F32);
                return;
            case ValType.ID.F64:
                emitInvokeStatic(asm, LONG_TO_F64);
                return;
            default:
                throw new IllegalArgumentException("Unsupported ValType: " + type);
        }
    }

    public static void emitJvmToLong(MethodVisitor asm, ValType type) {
        switch (type.opcode()) {
            case ValType.ID.I32:
                asm.visitInsn(Opcodes.I2L);
                return;
            case ValType.ID.Ref:
            case ValType.ID.RefNull:
                if (type.isObjectRef()) {
                    // GC refs are Objects - this conversion should not be called for them
                    // when boxing into long[]. They go into Object[] instead.
                    return;
                }
                asm.visitInsn(Opcodes.I2L);
                return;
            case ValType.ID.I64:
                return;
            case ValType.ID.F32:
                emitInvokeStatic(asm, F32_TO_LONG);
                return;
            case ValType.ID.F64:
                emitInvokeStatic(asm, F64_TO_LONG);
                return;
            default:
                throw new IllegalArgumentException("Unsupported ValType: " + type);
        }
    }

    // [] -> [value] from a local
    public static void emitLoadValue(InstructionAdapter asm, int slot, ValType type) {
        if (type.isV128()) {
            V128Emitter.load(asm, slot);
        } else {
            asm.load(slot, asmType(type));
        }
    }

    // [value] -> [], into a local
    public static void emitStoreValue(InstructionAdapter asm, int slot, ValType type) {
        if (type.isV128()) {
            V128Emitter.store(asm, slot);
        } else {
            asm.store(slot, asmType(type));
        }
    }

    // entries a value takes in the long[] and Object[] of the call ABI: a v128 two, low word first
    public static int abiEntries(ValType type) {
        return type.isV128() ? 2 : 1;
    }

    public static int abiEntries(List<ValType> types) {
        return types.stream().mapToInt(CompilerUtil::abiEntries).sum();
    }

    // the type of each entry the values take in the call ABI: a v128 is two i64
    public static List<ValType> abiEntryTypes(List<ValType> types) {
        return types.stream()
                .flatMap(t -> t.isV128() ? Stream.of(ValType.I64, ValType.I64) : Stream.of(t))
                .collect(Collectors.toList());
    }

    // [] -> [value] from the entries at index of the long[] that loadArray pushes
    public static void emitLoadAbiValue(
            InstructionAdapter asm, ValType type, Runnable loadArray, int index) {
        for (int word = 0; word < abiEntries(type); word++) {
            loadArray.run();
            asm.iconst(index + word);
            asm.aload(LONG_TYPE);
        }
        if (!type.isV128()) {
            emitLongToJvm(asm, type);
        }
    }

    // [] -> [long] unboxed from index of the Object[] in the local at slot
    public static void emitUnboxAbiEntry(InstructionAdapter asm, int slot, int index) {
        asm.load(slot, OBJECT_TYPE);
        asm.iconst(index);
        asm.aload(OBJECT_TYPE);
        asm.checkcast(Type.getType(Long.class));
        asm.invokevirtual("java/lang/Long", "longValue", "()J", false);
    }

    // [long[]] -> [long[]], the value in the local at slot stored from index; object refs become 0
    public static void emitStoreAbiValue(
            InstructionAdapter asm, ValType type, int slot, int index) {
        for (int word = 0; word < abiEntries(type); word++) {
            asm.dup();
            asm.iconst(index + word);
            if (type.isV128()) {
                asm.load(slot + 2 * word, LONG_TYPE);
            } else if (type.isObjectRef()) {
                asm.lconst(0L);
            } else {
                asm.load(slot, asmType(type));
                emitJvmToLong(asm, type);
            }
            asm.astore(LONG_TYPE);
        }
    }

    // a v128 or more than one result: the function returns them boxed
    public static boolean boxesResults(List<ValType> results) {
        return results.size() > 1 || results.contains(ValType.V128);
    }

    public static MethodType valueMethodType(List<ValType> types) {
        boolean hasGcRef = types.stream().anyMatch(t -> t.isObjectRef());
        Class<?> returnType = hasGcRef ? Object[].class : long[].class;
        return methodType(returnType, jvmTypes(types));
    }

    // value_xxx takes the results as its only parameters; wider results are boxed inline
    public static boolean hasTooManyResults(List<ValType> types) {
        return hasTooManyResults(types.stream().mapToInt(CompilerUtil::slotCount).sum());
    }

    public static boolean hasTooManyResults(int resultSlots) {
        return resultSlots > MAX_METHOD_PARAMETER_SLOTS;
    }

    public static MethodType callIndirectMethodType(FunctionType functionType) {
        return rawMethodTypeFor(functionType).appendParameterTypes(CALL_INDIRECT_EXTRA_PARAMS);
    }

    public static MethodType methodTypeFor(FunctionType type) {
        return rawMethodTypeFor(type).appendParameterTypes(Memory.class, Instance.class);
    }

    public static boolean hasTooManyParameters(FunctionType type) {
        return paramSlots(type) > MAX_PARAMETER_COUNT;
    }

    public static int paramSlots(FunctionType type) {
        return type.params().stream().mapToInt(CompilerUtil::slotCount).sum();
    }

    // JVM slots taken by the wasm arguments in the method signature
    public static int argumentSlots(FunctionType type) {
        int slots = paramSlots(type);
        if (slots > MAX_PARAMETER_COUNT) {
            return type.hasObjectRefParams() ? 2 : 1;
        }
        return slots;
    }

    public static MethodType rawMethodTypeFor(FunctionType type) {
        Class<?>[] paramsTypes;
        if (!hasTooManyParameters(type)) {
            paramsTypes = jvmParameterTypes(type);
        } else if (type.hasObjectRefParams()) {
            paramsTypes = new Class[] {long[].class, Object[].class};
        } else {
            paramsTypes = new Class[] {long[].class};
        }
        return methodType(jvmReturnType(type), paramsTypes);
    }

    // loads the wasm arguments of a method whose signature starts with them
    public static void emitLoadArguments(MethodVisitor asm, FunctionType type) {
        if (hasTooManyParameters(type)) {
            asm.visitVarInsn(Opcodes.ALOAD, 0); // long[]
            if (type.hasObjectRefParams()) {
                asm.visitVarInsn(Opcodes.ALOAD, 1); // Object[]
            }
            return;
        }
        int slot = 0;
        for (ValType param : type.params()) {
            for (int word = 0; word < abiEntries(param); word++) {
                Type jvm = param.isV128() ? LONG_TYPE : asmType(param);
                asm.visitVarInsn(jvm.getOpcode(Opcodes.ILOAD), slot + 2 * word);
            }
            slot += slotCount(param);
        }
    }

    // leaves a long[] of the values in the locals from firstSlot on; object refs become 0
    public static void emitBoxValues(InstructionAdapter asm, List<ValType> types, int firstSlot) {
        asm.iconst(abiEntries(types));
        asm.newarray(LONG_TYPE);
        emitFillValues(asm, types, firstSlot);
    }

    static void emitFillValues(InstructionAdapter asm, List<ValType> types, int firstSlot) {
        int slot = firstSlot;
        int index = 0;
        for (ValType valType : types) {
            emitStoreAbiValue(asm, valType, slot, index);
            slot += slotCount(valType);
            index += abiEntries(valType);
        }
    }

    // leaves an Object[] with the object refs in the locals from firstSlot on, null elsewhere
    public static void emitBoxRefs(InstructionAdapter asm, List<ValType> types, int firstSlot) {
        int slot = firstSlot;
        int index = 0;
        asm.iconst(abiEntries(types));
        asm.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        for (ValType valType : types) {
            if (valType.isObjectRef()) {
                asm.dup();
                asm.iconst(index);
                asm.load(slot, asmType(valType));
                asm.astore(OBJECT_TYPE);
            }
            slot += slotCount(valType);
            index += abiEntries(valType);
        }
    }

    // leaves what value_xxx returns: a long[], or with object refs an Object[] with numbers as Long
    public static void emitBoxResults(InstructionAdapter asm, List<ValType> types, int firstSlot) {
        if (types.stream().noneMatch(ValType::isObjectRef)) {
            emitBoxValues(asm, types, firstSlot);
            return;
        }
        int slot = firstSlot;
        int index = 0;
        asm.iconst(abiEntries(types));
        asm.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        for (ValType valType : types) {
            for (int word = 0; word < abiEntries(valType); word++) {
                asm.dup();
                asm.iconst(index + word);
                if (valType.isV128()) {
                    asm.load(slot + 2 * word, LONG_TYPE);
                } else {
                    asm.load(slot, asmType(valType));
                }
                if (!valType.isObjectRef()) {
                    if (!valType.isV128()) {
                        emitJvmToLong(asm, valType);
                    }
                    asm.invokestatic("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
                }
                asm.astore(OBJECT_TYPE);
            }
            slot += slotCount(valType);
            index += abiEntries(valType);
        }
    }

    // a v128 is two longs
    public static Class<?>[] jvmTypes(List<ValType> types) {
        return types.stream()
                .flatMap(
                        t -> t.isV128() ? Stream.of(long.class, long.class) : Stream.of(jvmType(t)))
                .toArray(Class[]::new);
    }

    public static Class<?>[] jvmParameterTypes(FunctionType type) {
        return jvmTypes(type.params());
    }

    public static Class<?> jvmReturnType(FunctionType type) {
        if (type.returns().isEmpty()) {
            return void.class;
        }
        if (!boxesResults(type.returns())) {
            return jvmType(type.returns().get(0));
        }
        // If any return value is a GC ref (Object), use Object[] instead of long[]
        for (ValType ret : type.returns()) {
            if (ret.isObjectRef()) {
                return Object[].class;
            }
        }
        return long[].class;
    }

    public static Object defaultValue(ValType type) {
        switch (type.opcode()) {
            case ValType.ID.I32:
                return 0;
            case ValType.ID.I64:
                return 0L;
            case ValType.ID.F32:
                return 0.0f;
            case ValType.ID.F64:
                return 0.0d;
            case ValType.ID.Ref:
            case ValType.ID.RefNull:
                if (type.isObjectRef()) {
                    return null; // GC refs use null as their default
                }
                return REF_NULL_VALUE;
            default:
                throw new IllegalArgumentException("Unsupported ValType: " + type);
        }
    }

    public static int slotCount(ValType type) {
        return slotCount(type.id());
    }

    public static int slotCount(long valTypeId) {
        int opcode = (int) (valTypeId & 0xFFFFFFFFL);
        switch (opcode) {
            case ValType.ID.I32:
            case ValType.ID.F32:
            case ValType.ID.Ref:
            case ValType.ID.RefNull:
            case ValType.ID.ExnRef:
                return 1;
            case ValType.ID.I64:
            case ValType.ID.F64:
                return 2;
            case ValType.ID.V128:
                return 4;
            default:
                throw new IllegalArgumentException("Unsupported type id: " + valTypeId);
        }
    }

    public static void emitPop(MethodVisitor asm, ValType type) {
        if (type.isV128()) {
            asm.visitInsn(Opcodes.POP2);
            asm.visitInsn(Opcodes.POP2);
        } else if (type.isObjectRef()) {
            asm.visitInsn(Opcodes.POP); // Object refs are always 1 slot
        } else {
            asm.visitInsn(slotCount(type) == 1 ? Opcodes.POP : Opcodes.POP2);
        }
    }

    public static void emitInvokeStatic(MethodVisitor asm, Method method) {
        assert Modifier.isStatic(method.getModifiers());
        asm.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                getInternalName(method.getDeclaringClass()),
                method.getName(),
                getMethodDescriptor(method),
                false);
    }

    public static void emitInvokeVirtual(MethodVisitor asm, Method method) {
        assert !Modifier.isStatic(method.getModifiers());
        assert !method.getDeclaringClass().isInterface();
        asm.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                getInternalName(method.getDeclaringClass()),
                method.getName(),
                getMethodDescriptor(method),
                false);
    }

    public static void emitInvokeFunction(
            MethodVisitor asm,
            String internalClassName,
            String methodName,
            FunctionType functionType) {
        asm.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                internalClassName,
                methodName,
                methodTypeFor(functionType).toMethodDescriptorString(),
                false);
    }

    public static String valueMethodName(List<ValType> types) {
        return "value_"
                + types.stream()
                        .map(type -> type.name().toLowerCase(Locale.ROOT))
                        .collect(joining("_"));
    }

    /**
     * Builds the JVM method name for a WASM function as {@code <sanitized prefix>_<funcId>}. The
     * prefixer only supplies the prefix, so the {@code _<funcId>} suffix always makes the name
     * unique and keeps the function id recoverable via {@link #extractFuncId(String)}.
     */
    public static String methodNameForFunc(int funcId, MethodPrefixer prefixer, WasmModule module) {
        String prefix = prefixer == null ? null : prefixer.getMethodPrefix(funcId, module);
        if (prefix != null) {
            prefix = sanitizeWasmName(prefix);
        }
        if (prefix == null || prefix.isEmpty()) {
            prefix = MethodPrefixer.DEFAULT_PREFIX;
        }
        return prefix + "_" + funcId;
    }

    static String sanitizeWasmName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            // see https://docs.oracle.com/javase/specs/jvms/se21/html/jvms-4.html#jvms-4.2.2 for
            // reference
            if (c == '.' || c == ';' || c == '[' || c == '/' || c == '<' || c == '>') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Returns the WASM function id parsed from the {@code _<funcId>} suffix of a compiled method
     * name, or {@code -1} when the name does not end in one.
     */
    static int extractFuncId(String methodName) {
        int lastUnderscore = methodName.lastIndexOf('_');
        if (lastUnderscore < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(methodName.substring(lastUnderscore + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String callMethodName(int funcId) {
        return "call_" + funcId;
    }

    static String callWithRefsMethodName(int funcId) {
        return "callWithRefs_" + funcId;
    }

    public static String callIndirectMethodName(int typeId) {
        return "call_indirect_" + typeId;
    }

    public static String internalClassName(String name) {
        return name.replace('.', '/');
    }

    static String classNameForDispatch(String prefix, int id) {
        return prefix + "Dispatch_" + id;
    }

    static String callDispatchMethodName(int start) {
        return "call_dispatch_" + start;
    }

    static String classNameForCallWithRefsDispatch(String prefix, int id) {
        return prefix + "DispatchRefs_" + id;
    }

    static String callWithRefsDispatchMethodName(int start) {
        return "callWithRefs_dispatch_" + start;
    }

    static String classNameForCallIndirect(String prefix, int typeId, int start) {
        return prefix + "Indirect_" + typeId + "_" + start;
    }

    static FunctionType resolveTagType(int tagIdx, WasmModule module) {
        int tagImportCount = module.importSection().count(ExternalType.TAG);
        if (tagIdx < tagImportCount) {
            int seen = 0;
            for (int i = 0; i < module.importSection().importCount(); i++) {
                var imp = module.importSection().getImport(i);
                if (imp.importType() == ExternalType.TAG) {
                    if (seen == tagIdx) {
                        int typeIndex = ((TagImport) imp).tagType().typeIdx();
                        return module.typeSection().getType(typeIndex);
                    }
                    seen++;
                }
            }
            return null;
        } else if (module.tagSection().isPresent()) {
            int typeIndex = module.tagSection().get().getTag(tagIdx - tagImportCount).typeIdx();
            return module.typeSection().getType(typeIndex);
        }
        return null;
    }
}
