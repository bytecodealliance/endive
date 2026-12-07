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

/** Branches to blocks and loops with params, leaving values below the target label. */
public class BlockParamsBranchTest {

    private static final WasmModule MODULE =
            Parser.parse(CorpusResources.getResource("compiled/block_params_branch.wat.wasm"));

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
    public void br(String machine, Function<Instance, Machine> factory) {
        assertEquals(7L, instance(factory).export("block_br").apply()[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void brIf(String machine, Function<Instance, Machine> factory) {
        var instance = instance(factory);
        assertEquals(7L, instance.export("block_br_if").apply(1)[0]);
        assertEquals(7L, instance.export("block_br_if").apply(0)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void brTable(String machine, Function<Instance, Machine> factory) {
        var instance = instance(factory);
        for (int i = 0; i < 3; i++) {
            assertEquals(7L, instance.export("block_br_table").apply(i)[0]);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void ifBr(String machine, Function<Instance, Machine> factory) {
        var instance = instance(factory);
        assertEquals(7L, instance.export("if_br").apply(1)[0]);
        assertEquals(7L, instance.export("if_br").apply(0)[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void catchToBlock(String machine, Function<Instance, Machine> factory) {
        assertEquals(7L, instance(factory).export("catch_to_block").apply()[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void loopWithResults(String machine, Function<Instance, Machine> factory) {
        assertEquals(10L, instance(factory).export("loop_br_if").apply()[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("machines")
    public void nested(String machine, Function<Instance, Machine> factory) {
        var instance = instance(factory);
        assertEquals(0L, instance.export("nested").apply(0, 3, 4, 5, 0)[0]);
        assertEquals(4011L, instance.export("nested").apply(1, 3, 4, 5, 0)[0]);
        assertEquals(5584L, instance.export("nested").apply(144, 3, 4, 5, 0)[0]);
    }
}
