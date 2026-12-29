package org.capnproto;

import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LocalRequestOwnershipTest {
    private static Request<AnyPointer.Builder> request(Runnable dispatch) {
        var client = new Capability.Client(new Capability.Server() {
            @Override
            protected DispatchCallResult dispatchCall(
                    long interfaceId, short methodId,
                    CallContext<AnyPointer.Reader, AnyPointer.Builder> context) {
                assertEquals(123L, interfaceId);
                assertEquals((short) 4, methodId);
                dispatch.run();
                return result(READY_NOW);
            }
        });
        return client.getHook().newCall(123L, (short) 4);
    }

    @Test
    void dispatchRemainsSynchronous() {
        var calls = new AtomicInteger();
        var request = request(calls::incrementAndGet);

        var response = request.sendInternal();

        assertEquals(1, calls.get());
        assertDoesNotThrow(() -> response.join());
    }

    @Test
    void rejectsSecondSend() {
        var calls = new AtomicInteger();
        var request = request(calls::incrementAndGet);

        request.sendInternal().join();

        assertThrows(IllegalStateException.class, () -> request.sendInternal());
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsReentrantSendDuringDispatch() {
        var calls = new AtomicInteger();
        var current = new AtomicReference<Request<AnyPointer.Builder>>();
        current.set(request(() -> {
            // Bound the old implementation's recursion so a regression fails normally.
            if (calls.incrementAndGet() == 1) {
                assertThrows(IllegalStateException.class, () -> current.get().sendInternal());
            }
        }));

        current.get().sendInternal().join();

        assertEquals(1, calls.get());
    }

    @Test
    void dispatchFailureStillConsumesRequest() {
        var failure = new IllegalStateException("dispatch failed");
        var calls = new AtomicInteger();
        var request = request(() -> {
            calls.incrementAndGet();
            throw failure;
        });

        var response = request.sendInternal();

        var thrown = assertThrows(CompletionException.class, () -> response.join());
        assertSame(failure, thrown.getCause());
        assertThrows(IllegalStateException.class, () -> request.sendInternal());
        assertEquals(1, calls.get());
    }

    @Test
    void retainedHookCannotSendAgain() {
        var calls = new AtomicInteger();
        var request = request(calls::incrementAndGet);
        var hook = request.getHook();

        request.sendInternal().join();

        assertThrows(IllegalStateException.class, () -> hook.send());
        assertEquals(1, calls.get());
    }
}
