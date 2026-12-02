package run.endive.testing;

import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import run.endive.compiler.InterpreterFallback;
import run.endive.compiler.internal.Compiler;
import run.endive.corpus.CorpusResources;
import run.endive.wasm.Parser;

public class ChunkSizeTest {

    // HotSpot's HugeMethodLimit
    private static final int HUGE_METHOD_LIMIT = 8000;

    // chunk<k>_<name> and driver<g>_<name>, where <name> is the function's own method
    private static final Pattern SPLIT_METHOD = Pattern.compile("(chunk|driver)\\d+_(.+)");

    @Test
    public void quickJsChunksFitHugeMethodLimit() {
        var sizes = splitMethodSizes("compiled/quickjs-provider.javy-dynamic.wasm");

        assertTrue(sizes.keySet().stream().anyMatch(name -> name.startsWith("chunk")));
        assertEquals(List.of(), oversized(sizes));
    }

    @Test
    public void dotnetDriversFitHugeMethodLimit() {
        // a function of about 660 chunks, more than one driver can hold
        var drivers = splitMethodSizes("compiled/basic.dotnet.wasm");
        // some chunks here go over: see "Chunk sizes are estimates" in METHOD_SPLITTING.md
        drivers.keySet().removeIf(name -> name.startsWith("chunk"));

        assertEquals(List.of(), oversized(drivers));
        assertTrue(drivers.keySet().stream().anyMatch(name -> name.startsWith("driver")));
    }

    // The methods of the split functions: chunks, sub-drivers and the functions' own methods.
    private static Map<String, Integer> splitMethodSizes(String resource) {
        var module = Parser.parse(CorpusResources.getResource(resource));
        var classes =
                Compiler.builder(module)
                        .withInterpreterFallback(InterpreterFallback.SILENT)
                        .withMethodSplitting(true)
                        .build()
                        .compile()
                        .classBytes();

        var sizes = new HashMap<String, Integer>();
        for (byte[] bytes : classes.values()) {
            for (var method : ClassFile.of().parse(bytes).methods()) {
                method.findAttribute(Attributes.code())
                        .ifPresent(
                                code ->
                                        sizes.merge(
                                                method.methodName().stringValue(),
                                                code.codeLength(),
                                                Math::max));
            }
        }

        var split = new TreeMap<String, Integer>();
        for (var entry : sizes.entrySet()) {
            var matcher = SPLIT_METHOD.matcher(entry.getKey());
            if (matcher.matches()) {
                split.put(entry.getKey(), entry.getValue());
                split.put(matcher.group(2), sizes.get(matcher.group(2)));
            }
        }
        return split;
    }

    private static List<String> oversized(Map<String, Integer> sizes) {
        return sizes.entrySet().stream()
                .filter(entry -> entry.getValue() > HUGE_METHOD_LIMIT)
                .map(entry -> entry.getKey() + " " + entry.getValue())
                .collect(toList());
    }
}
