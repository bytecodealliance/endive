package run.endive.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import run.endive.corpus.BlockTypeTestModule;
import run.endive.wasm.Parser;

class TailCallStateTest {
    @Test
    void buffersAreBoundedAndLocalToTheInstanceAndArity() {
        var module = Parser.parse(BlockTypeTestModule.create());
        var first = Instance.builder(module).build();
        var second = Instance.builder(module).build();
        var pair = first.tailCallBuffer(2);
        first.setTailCall(0, pair);
        first.clearTailCall();
        assertEquals(0, first.tailCallBuffer(0).length);
        assertEquals(8, first.tailCallBuffer(8).length);
        assertSame(pair, first.tailCallBuffer(2));
        assertNotSame(pair, second.tailCallBuffer(2));
        assertNotSame(first.tailCallBuffer(9), first.tailCallBuffer(9));
    }

    @Test
    void clearsArgumentsAndKeepsCallsLocalToOneInstance() {
        var module = Parser.parse(BlockTypeTestModule.create());
        var first = Instance.builder(module).build();
        var second = Instance.builder(module).build();
        var args = new long[] {3, 5};
        var refs = new Object[] {new Object()};
        first.setTailCall(0, args, refs);
        assertTrue(first.isTailCallPending());
        assertFalse(second.isTailCallPending());
        assertEquals(-1, second.tailCallFuncId());
        assertEquals(0, first.tailCallFuncId());
        assertSame(args, first.tailCallArgs());
        assertSame(refs, first.tailCallRefArgs());

        first.clearTailCall();
        assertFalse(first.isTailCallPending());
        assertEquals(-1, first.tailCallFuncId());
        assertNull(first.tailCallArgs());
        assertNull(first.tailCallRefArgs());

        first.setTailCall(1, args, refs);
        first.setTailCall(2, args);
        assertEquals(2, first.tailCallFuncId());
        assertNull(first.tailCallRefArgs());
    }
}
