package org.capnproto;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class QueuedClientTest {

    private static class DelayedServer
            extends Capability.Server {

        final CompletableFuture<java.lang.Void> completion =
                new CompletableFuture<>();

        boolean dispatched = false;

        @Override
        protected DispatchCallResult dispatchCall(
                long interfaceId,
                short methodId,
                CallContext<AnyPointer.Reader,
                        AnyPointer.Builder> context) {

            dispatched = true;

            return result(completion.thenRun(() -> {
                context.getResults().setAs(
                        Text.factory,
                        new Text.Reader("completed"));
            }));
        }
    }

    @Test
    public void testQueuedCallCompletion() {
        var server = new DelayedServer();

        var resolution =
                new CompletableFuture<Capability.Client>();

        var client = new Capability.Client(resolution);

        var response = client.getHook()
                .newCall(1L, (short) 0)
                .sendInternal();

        assertFalse(server.dispatched);
        assertFalse(response.isDone());

        // Resolve the capability, but not the call.
        resolution.complete(new Capability.Client(server));

        assertTrue(server.dispatched);

        // This assertion fails before the fix.
        assertFalse(response.isDone(),
                "Queued call completed prematurely");

        // Complete the actual server operation.
        server.completion.complete(null);

        assertTrue(response.isDone());

        assertEquals("completed",
                response.join().getAs(Text.factory).toString());
    }

    @Test
    public void testQueuedCallException() {
        var server = new DelayedServer();

        var resolution =
                new CompletableFuture<Capability.Client>();

        var client = new Capability.Client(resolution);

        var response = client.getHook()
                .newCall(1L, (short) 0)
                .sendInternal();

        resolution.complete(new Capability.Client(server));

        assertTrue(server.dispatched);

        var failure = new IllegalStateException("Call failed");
        server.completion.completeExceptionally(failure);

        assertTrue(response.isCompletedExceptionally());

        var exception = assertThrows(
                CompletionException.class,
                response::join);

        assertSame(failure, exception.getCause());
    }
}