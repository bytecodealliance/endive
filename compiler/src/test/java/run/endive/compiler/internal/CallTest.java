package run.endive.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.corpus.CorpusResources;
import run.endive.runtime.Instance;
import run.endive.wasm.Parser;

public class CallTest {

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
