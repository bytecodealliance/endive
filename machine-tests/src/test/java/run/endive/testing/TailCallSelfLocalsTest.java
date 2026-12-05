package run.endive.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.corpus.CorpusResources;
import run.endive.runtime.Instance;
import run.endive.runtime.InterpreterMachine;
import run.endive.runtime.Machine;
import run.endive.wasm.Parser;
import run.endive.wasm.WasmModule;

/** Self tail calls from functions that declare locals. */
public class TailCallSelfLocalsTest {

    private static final WasmModule MODULE =
            Parser.parse(CorpusResources.getResource("compiled/tail_call_self_locals.wat.wasm"));

    private static Stream<Arguments> machines() {
        return Stream.of(
                Arguments.of("interpreter", (Function<Instance, Machine>) InterpreterMachine::new),
                Arguments.of(
                        "compiler", (Function<Instance, Machine>) MachineFactoryCompiler::compile));
    }

    private static Instance instance(Function<Instance, Machine> factory) {
        return Instance.builder(MODULE).withMachineFactory(factory).build();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void declaredI32Local(String machine, Function<Instance, Machine> factory) {
        assertEquals(0L, instance(factory).export("down_i32").apply(3)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void declaredI64Local(String machine, Function<Instance, Machine> factory) {
        assertEquals(0L, instance(factory).export("down_i64").apply(3)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void declaredV128Local(String machine, Function<Instance, Machine> factory) {
        assertEquals(10L, instance(factory).export("sum").apply(4, 0)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void declaredExternrefLocal(String machine, Function<Instance, Machine> factory) {
        assertEquals(0L, instance(factory).export("down_externref").apply(3)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void declaredFuncrefLocal(String machine, Function<Instance, Machine> factory) {
        assertEquals(0L, instance(factory).export("down_funcref").apply(3)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void noParams(String machine, Function<Instance, Machine> factory) {
        assertEquals(3L, instance(factory).export("no_params").apply()[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void returnCallIndirect(String machine, Function<Instance, Machine> factory) {
        assertEquals(0L, instance(factory).export("down_indirect").apply(3)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void returnCallRef(String machine, Function<Instance, Machine> factory) {
        assertEquals(0L, instance(factory).export("down_ref").apply(3)[0]);
    }
}
