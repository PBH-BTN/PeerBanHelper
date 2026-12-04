package com.ghostchu.peerbanhelper.platform.impl.webview;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.ConcurrentHashMap;

import static java.lang.foreign.ValueLayout.*;

// Shared FFM descriptors keep pointers and C integer widths explicit at each call site.
final class NativeCalls {
    static final Linker LINKER = Linker.nativeLinker();
    static final AddressLayout PTR = ADDRESS.withTargetLayout(MemoryLayout.sequenceLayout(Long.MAX_VALUE, JAVA_BYTE));
    static final MemorySegment NIL = MemorySegment.NULL;
    private record Signature(MemorySegment symbol, FunctionDescriptor descriptor) {}
    private static final ConcurrentHashMap<Signature, MethodHandle> calls = new ConcurrentHashMap<>();

    static Object call(MemorySegment address, MemoryLayout result, MemoryLayout[] args, Object... values) {
        var descriptor = result == null ? FunctionDescriptor.ofVoid(args) : FunctionDescriptor.of(result, args);
        var handle = calls.computeIfAbsent(new Signature(address, descriptor),
                key -> LINKER.downcallHandle(key.symbol, key.descriptor));
        try {
            return handle.invokeWithArguments(values);
        } catch (Throwable e) {
            if (e instanceof Error error) throw error;
            throw new IllegalStateException(e);
        }
    }

    static MemoryLayout[] types(MemoryLayout... types) { return types; }

    static MemorySegment callback(Object receiver, String name, FunctionDescriptor descriptor, Arena arena) {
        try {
            MethodType type = descriptor.toMethodType();
            var lookup = MethodHandles.privateLookupIn(receiver.getClass(), MethodHandles.lookup());
            var target = lookup.findVirtual(receiver.getClass(), name, type).bindTo(receiver);
            return LINKER.upcallStub(target, descriptor, arena);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static MemorySegment symbol(SymbolLookup library, String name) {
        return library.find(name).orElseThrow(() -> new UnsatisfiedLinkError(name));
    }

    private NativeCalls() {}
}
