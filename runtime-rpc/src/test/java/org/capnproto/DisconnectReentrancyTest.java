package org.capnproto;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.Test;

import static org.junit.Assert.*;

public class DisconnectReentrancyTest {
    private static final class TestConnection implements VatNetwork.Connection<String> {
        final Queue<IncomingRpcMessage> incoming = new ArrayDeque<>();
        final List<RpcProtocol.Message.Reader> sent = new ArrayList<>();
        CompletableFuture<java.lang.Void> shutdownResult = CompletableFuture.completedFuture(null);
        TestConnection peer;
        int shutdownCount;

        @Override
        public OutgoingRpcMessage newOutgoingMessage(int firstSegmentWordSize) {
            var message = new MessageBuilder(firstSegmentWordSize);
            var body = message.getRoot(AnyPointer.factory);
            return new OutgoingRpcMessage() {
                @Override
                public AnyPointer.Builder getBody() {
                    return body;
                }

                @Override
                public void send() {
                    sent.add(body.asReader().getAs(RpcProtocol.Message.factory));
                    peer.incoming.add(body::asReader);
                }

                @Override
                public int sizeInWords() {
                    int words = 0;
                    for (var segment : message.getSegmentsForOutput()) {
                        words += segment.remaining() / Constants.BYTES_PER_WORD;
                    }
                    return words;
                }
            };
        }

        @Override
        public CompletableFuture<IncomingRpcMessage> receiveIncomingMessage() {
            // Tests poll only queued messages; an unexpected read must fail rather than hang.
            return CompletableFuture.completedFuture(incoming.remove());
        }

        @Override
        public CompletableFuture<java.lang.Void> shutdown() {
            ++shutdownCount;
            return shutdownResult;
        }

        @Override
        public String getPeerVatId() {
            return "peer";
        }

        @Override
        public void close() {
        }
    }

    private static final class PendingCapability implements ClientHook {
        final List<CompletableFuture<java.lang.Void>> calls = new ArrayList<>();
        int cancelledPipelines;

        @Override
        public Request<AnyPointer.Builder> newCall(long interfaceId, short methodId) {
            throw new UnsupportedOperationException("Only incoming calls are expected");
        }

        @Override
        public VoidPromiseAndPipeline call(long interfaceId, short methodId, CallContextHook context) {
            context.allowCancellation();
            var completion = new CompletableFuture<java.lang.Void>();
            calls.add(completion);
            return new VoidPromiseAndPipeline(completion, new PipelineHook() {
                @Override
                public ClientHook getPipelinedCap(short[] ops) {
                    return Capability.newBrokenCap("No pipelined results in this test");
                }

                @Override
                public void cancel(Throwable failure) {
                    ++cancelledPipelines;
                }
            });
        }

        @Override
        public Object getBrand() {
            return this;
        }
    }

    private static final class Fixture {
        final TestConnection connection = new TestConnection();
        final TestConnection peerConnection = new TestConnection();
        final PendingCapability server = new PendingCapability();
        final CompletableFuture<RpcState.DisconnectInfo> disconnected = new CompletableFuture<>();
        final CompletableFuture<RpcState.DisconnectInfo> peerDisconnected = new CompletableFuture<>();
        final RpcState<String> rpc = new RpcState<>(null, connection, disconnected);
        final RpcState<String> peerRpc = new RpcState<>(
                id -> new Capability.Client(server), peerConnection, peerDisconnected);
        final ClientHook client;

        Fixture() {
            connection.peer = peerConnection;
            peerConnection.peer = connection;
            var bootstrap = rpc.restore();
            drain(peerRpc, peerConnection);
            drain(rpc, connection);
            // Use a settled import so a broken bootstrap promise cannot mask missing guards.
            client = rpc.getInnermostClient(bootstrap);
            assertNull(client.whenMoreResolved());
            assertSame(rpc, client.getBrand());
        }

        RemotePromise<AnyPointer.Reader> call() {
            return client.newCall(1L, (short) 0).sendInternal();
        }
    }

    private static void assertCompleted(CompletableFuture<?> future) {
        assertTrue("Future is still pending", future.isDone());
        future.join();
    }

    private static void drain(RpcState<?> rpc, TestConnection connection) {
        while (!connection.incoming.isEmpty()) {
            assertCompleted(rpc.pollOnce());
        }
    }

    private static RpcException assertDisconnected(CompletableFuture<?> future) {
        assertTrue("RPC future is still pending", future.isDone());
        var failure = assertThrows(CompletionException.class, future::join).getCause();
        assertTrue("Expected RpcException, got " + failure, failure instanceof RpcException);
        var rpcFailure = (RpcException) failure;
        assertEquals(RpcException.Type.DISCONNECTED, rpcFailure.getType());
        return rpcFailure;
    }

    private static void assertShutdown(RpcState<?> rpc, TestConnection connection,
                                       CompletableFuture<RpcState.DisconnectInfo> notification) {
        assertTrue(rpc.isDisconnected());
        assertCompleted(notification);
        assertEquals(1, connection.shutdownCount);
    }

    private static void assertOnlyAbortSince(TestConnection connection, int sentBefore) {
        assertEquals("Only Abort may be sent during disconnect", sentBefore + 1, connection.sent.size());
        assertTrue(connection.sent.get(sentBefore).isAbort());
    }

    @Test
    public void testCallbacksSeeDisconnectedStateBeforeShutdownNotification() {
        var f = new Fixture();
        f.connection.shutdownResult = new CompletableFuture<>();
        var first = f.call();
        var second = f.call();
        var callback = first.handle((result, failure) -> {
            assertNotNull(failure);
            assertTrue("Failure callback observed a connected RPC state", f.rpc.isDisconnected());
            assertFalse("Shutdown notification was published before cleanup", f.disconnected.isDone());
            return null;
        });

        f.rpc.disconnect(new IllegalStateException("original failure"));

        assertCompleted(callback); // Observe assertions thrown inside the completion callback.
        assertSame(assertDisconnected(first), assertDisconnected(second));
        assertShutdown(f.rpc, f.connection, f.disconnected);
        var shutdown = f.disconnected.join().shutdownPromise;
        assertFalse("Transport shutdown has not finished yet", shutdown.isDone());
        f.connection.shutdownResult.complete(null);
        assertCompleted(shutdown);
    }

    @Test
    public void testReentrantDisconnectPreservesFirstFailureAndShutsDownOnce() {
        var f = new Fixture();
        var first = f.call();
        var second = f.call();
        int sentBefore = f.connection.sent.size();
        var callback = first.handle((result, failure) -> {
            f.rpc.disconnect(new IllegalStateException("reentrant failure"));
            return null;
        });

        f.rpc.disconnect(new IllegalStateException("original failure"));

        assertCompleted(callback);
        var failure = assertDisconnected(first);
        assertEquals("original failure", failure.getMessage());
        assertSame(failure, assertDisconnected(second));
        assertSame(failure, assertDisconnected(f.call()));
        f.rpc.disconnect(new IllegalStateException("later failure"));
        assertShutdown(f.rpc, f.connection, f.disconnected);
        assertOnlyAbortSince(f.connection, sentBefore);
    }

    @Test
    public void testCallbackCannotSendNewOrPreviouslyPreparedCalls() {
        var f = new Fixture();
        var first = f.call();
        var prepared = f.client.newCall(1L, (short) 0);
        int sentBefore = f.connection.sent.size();
        var callback = first.handle((result, failure) -> {
            assertDisconnected(f.call());
            assertDisconnected(prepared.sendInternal());
            assertEquals("Callback sent an RPC during disconnect", sentBefore, f.connection.sent.size());
            return null;
        });

        f.rpc.disconnect(new IllegalStateException("connection failed"));

        assertCompleted(callback);
        assertShutdown(f.rpc, f.connection, f.disconnected);
        assertOnlyAbortSince(f.connection, sentBefore);
    }

    @Test
    public void testRestoreFailsLocallyDuringAndAfterDisconnect() {
        var f = new Fixture();
        var first = f.call();
        int sentBefore = f.connection.sent.size();
        var callback = first.handle((result, failure) -> {
            var restored = f.rpc.restore();
            assertTrue("restore() must return a broken capability", restored.isError());
            assertDisconnected(restored.newCall(1L, (short) 0).sendInternal());
            assertEquals("Callback sent a Bootstrap", sentBefore, f.connection.sent.size());
            return null;
        });

        f.rpc.disconnect(new IllegalStateException("connection failed"));

        assertCompleted(callback);
        var restored = f.rpc.restore();
        assertTrue(restored.isError());
        assertSame(assertDisconnected(first),
                assertDisconnected(restored.newCall(1L, (short) 0).sendInternal()));
        assertShutdown(f.rpc, f.connection, f.disconnected);
        assertOnlyAbortSince(f.connection, sentBefore);
    }

    @Test
    public void testDisconnectCancelsMultipleIncomingCallsWithoutInvalidatingIterator() {
        var f = new Fixture();
        var first = f.call();
        var second = f.call();
        drain(f.peerRpc, f.peerConnection);
        assertEquals(2, f.server.calls.size());
        for (var call : f.server.calls) {
            assertFalse(call.isDone());
        }
        int sentBefore = f.peerConnection.sent.size();

        // Each cancellation removes an answer; a second answer exposes iterator invalidation.
        f.peerRpc.disconnect(new IllegalStateException("server disconnected"));

        for (var call : f.server.calls) {
            assertTrue("Incoming call was not cancelled", call.isCancelled());
        }
        assertEquals(2, f.server.cancelledPipelines);
        assertShutdown(f.peerRpc, f.peerConnection, f.peerDisconnected);
        assertCompleted(f.peerDisconnected.join().shutdownPromise);
        assertOnlyAbortSince(f.peerConnection, sentBefore);
        // Deliver Abort and verify that the caller also stops waiting for both calls.
        drain(f.rpc, f.connection);
        assertDisconnected(first);
        assertDisconnected(second);
        assertShutdown(f.rpc, f.connection, f.disconnected);
    }
}
