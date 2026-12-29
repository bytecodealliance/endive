package run.endive.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.corpus.CorpusResources;
import run.endive.runtime.HostFunction;
import run.endive.runtime.ImportValues;
import run.endive.runtime.Instance;
import run.endive.wasm.Parser;
import run.endive.wasm.types.FunctionType;
import run.endive.wasm.types.ValType;

public class CallTest {

    @Test
    public void importedTailTargetsCanRetainArgumentsAcrossReentry() {
        for (String name : List.of("tail_call_import", "tail_call_import_indirect")) {
            var retained = new ArrayList<long[]>();
            var host =
                    new HostFunction(
                            "env",
                            "imported_callee",
                            FunctionType.of(
                                    Collections.nCopies(8, ValType.I32), List.of(ValType.I32)),
                            (inst, args) -> {
                                retained.add(args);
                                if (retained.size() == 1) {
                                    assertArrayEquals(
                                            new long[] {9},
                                            inst.export("f").apply(9, 8, 7, 6, 5, 4, 3));
                                }
                                return new long[] {args[0]};
                            });
            var module =
                    Parser.parse(CorpusResources.getResource("compiled/" + name + ".wat.wasm"));
            var instance =
                    Instance.builder(module)
                            .withMachineFactory(MachineFactoryCompiler::compile)
                            .withImportValues(ImportValues.builder().addFunction(host).build())
                            .build();
            assertArrayEquals(new long[] {1}, instance.export("f").apply(1, 2, 3, 4, 5, 6, 7));
            assertArrayEquals(new long[] {1, 2, 3, 132, 0, 5, 6, 7}, retained.get(0));
            assertArrayEquals(new long[] {9, 8, 7, 134, 0, 5, 4, 3}, retained.get(1));
        }
    }

    @Test
    public void tailCallsBoxOnlyTheFinalScalarResult() {
        var module =
                Parser.parse(
                        CorpusResources.getResource("compiled/tail_call_return_call.wat.wasm"));
        var instance =
                Instance.builder(module)
                        .withMachineFactory(MachineFactoryCompiler::compile)
                        .build();
        var fibonacci = instance.export("f");
        assertArrayEquals(new long[] {55}, fibonacci.apply(10, 0, 1));
        assertArrayEquals(new long[] {42}, fibonacci.apply(0, 42, 7));
        assertArrayEquals(new long[] {0}, fibonacci.apply(5, 0, 0));
    }

    @Test
    public void callLotsOfArgs() throws InterruptedException {
        var module = Parser.parse(CorpusResources.getResource("compiled/lots-of-args.wat.wasm"));
        var instance =
                Instance.builder(module)
                        .withMachineFactory(MachineFactoryCompiler::compile)
                        .build();

        var function = instance.export("test");
        long[] result = function.apply(2, 3);
        assertArrayEquals(new long[] {5}, result);
    }

    @Test
    public void callLotsOfArgsOnDeprecatedAotMachine() throws InterruptedException {
        var module = Parser.parse(CorpusResources.getResource("compiled/lots-of-args.wat.wasm"));
        var instance =
                Instance.builder(module)
                        .withMachineFactory(MachineFactoryCompiler::compile)
                        .build();

        var function = instance.export("test");
        long[] result = function.apply(2, 3);
        assertArrayEquals(new long[] {5}, result);
    }
}
