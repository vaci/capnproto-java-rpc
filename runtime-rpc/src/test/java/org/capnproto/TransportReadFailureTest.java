package org.capnproto;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.Test;

import static org.junit.Assert.*;

public class TransportReadFailureTest {
    private static final class TestConnection implements VatNetwork.Connection<String> {
        final CompletableFuture<IncomingRpcMessage> read = new CompletableFuture<>();
        final List<RpcProtocol.Message.Reader> sent = new ArrayList<>();
        CompletableFuture<java.lang.Void> shutdownResult = CompletableFuture.completedFuture(null);
        int readCount;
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
            ++readCount;
            return read;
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

    private static final class Fixture {
        final TestConnection connection = new TestConnection();
        final CompletableFuture<RpcState.DisconnectInfo> disconnectInfo = new CompletableFuture<>();
        final RpcState<String> rpc = new RpcState<>(null, connection, disconnectInfo);
        final ClientHook bootstrap = rpc.restore();

        RemotePromise<AnyPointer.Reader> call() {
            return bootstrap.newCall(1L, (short) 0).sendInternal();
        }

        void assertDisconnected() {
            assertTrue("RPC state must be disconnected", rpc.isDisconnected());
            assertTrue("Disconnect notification must complete", disconnectInfo.isDone());
            assertFalse(disconnectInfo.isCompletedExceptionally());
            assertEquals(1, connection.shutdownCount);
        }
    }

    private static void assertRpcDisconnected(CompletableFuture<?> future) {
        assertTrue("RPC future is still pending", future.isDone());
        assertTrue("RPC future did not fail", future.isCompletedExceptionally());
        var failure = assertThrows(CompletionException.class, future::join).getCause();
        assertTrue("Expected RpcException, got " + failure, failure instanceof RpcException);
        assertEquals(RpcException.Type.DISCONNECTED, ((RpcException) failure).getType());
    }

    private static void assertReadFailed(CompletableFuture<?> poll, IOException failure) {
        assertTrue("Poll is still pending", poll.isDone());
        assertSame(failure, assertThrows(CompletionException.class, poll::join).getCause());
    }

    @Test
    public void testReadFailureRejectsAllOutstandingCalls() {
        var fixture = new Fixture();
        var first = fixture.call();
        var second = fixture.call();
        assertFalse(first.isDone());
        assertFalse(second.isDone());

        var poll = fixture.rpc.pollOnce();
        assertFalse(poll.isDone());
        var failure = new IOException("connection reset");
        fixture.connection.read.completeExceptionally(failure);

        assertReadFailed(poll, failure);
        fixture.assertDisconnected();
        assertRpcDisconnected(first);
        assertRpcDisconnected(second);
        assertRpcDisconnected(fixture.rpc.onDisconnection());

        // A later poll must not initiate a new read or a second shutdown.
        assertRpcDisconnected(fixture.rpc.pollOnce());
        assertEquals(1, fixture.connection.readCount);
        assertEquals(1, fixture.connection.shutdownCount);
    }

    @Test
    public void testReadFailureWinsAgainstUntil() {
        var fixture = new Fixture();
        var call = fixture.call();
        var until = new CompletableFuture<java.lang.Void>();
        var poll = fixture.rpc.pollOnce(until);
        assertFalse(poll.isDone());

        var failure = new IOException("read failed");
        fixture.connection.read.completeExceptionally(failure);

        assertReadFailed(poll, failure);
        fixture.assertDisconnected();
        assertRpcDisconnected(call);
        assertRpcDisconnected(fixture.rpc.onDisconnection());
        assertFalse("Polling must not complete the until future", until.isDone());
    }

    @Test
    public void testAlreadyFailedReadTakesPrecedenceOverCompletedUntil() {
        var fixture = new Fixture();
        var call = fixture.call();
        var failure = new IOException("read already failed");
        fixture.connection.read.completeExceptionally(failure);

        var poll = fixture.rpc.pollOnce(CompletableFuture.completedFuture(null));

        assertReadFailed(poll, failure);
        fixture.assertDisconnected();
        assertRpcDisconnected(call);
    }

    @Test
    public void testUntilCompletesFirstPreservesPendingRead() {
        var fixture = new Fixture();
        var call = fixture.call();
        var until = new CompletableFuture<java.lang.Void>();
        var poll = fixture.rpc.pollOnce(until);
        until.complete(null);

        assertTrue(poll.isDone());
        poll.join();
        assertTrue(fixture.rpc.isConnected());
        assertFalse(call.isDone());
        assertFalse(fixture.connection.read.isDone());
        assertEquals(1, fixture.connection.readCount);

        // Complete the retained read with a valid Return for the pending call.
        var sent = fixture.connection.sent.get(1);
        assertTrue(sent.isCall());
        var body = new MessageBuilder().getRoot(AnyPointer.factory);
        var ret = body.initAs(RpcProtocol.Message.factory).initReturn();
        ret.setAnswerId(sent.getCall().getQuestionId());
        ret.initResults().getContent().setAs(Text.factory, new Text.Reader("ok"));
        fixture.connection.read.complete(body::asReader);

        var next = fixture.rpc.pollOnce();
        assertTrue(next.isDone());
        next.join();
        assertEquals(1, fixture.connection.readCount);
        assertTrue(fixture.rpc.isConnected());
        assertTrue(call.isDone());
        assertEquals("ok", call.join().getAs(Text.factory).toString());
    }

    @Test
    public void testExceptionalUntilIsNotATransportFailure() {
        var fixture = new Fixture();
        var call = fixture.call();
        var until = new CompletableFuture<java.lang.Void>();
        var poll = fixture.rpc.pollOnce(until);
        until.completeExceptionally(new IllegalStateException("local operation failed"));

        assertTrue(poll.isDone());
        poll.join();
        assertTrue(fixture.rpc.isConnected());
        assertFalse(fixture.disconnectInfo.isDone());
        assertFalse(call.isDone());
        assertFalse(fixture.connection.read.isDone());

        // A failure arriving between polls must still be consumed on the next poll.
        var failure = new IOException("retained read failed");
        fixture.connection.read.completeExceptionally(failure);
        assertReadFailed(fixture.rpc.pollOnce(), failure);
        fixture.assertDisconnected();
        assertRpcDisconnected(call);
        assertEquals(1, fixture.connection.readCount);
    }

    @Test
    public void testNormalEofPreservesSuccessfulPollCompletion() {
        var fixture = new Fixture();
        var call = fixture.call();
        var poll = fixture.rpc.pollOnce();
        fixture.connection.read.complete(null);

        assertTrue(poll.isDone());
        poll.join();
        fixture.assertDisconnected();
        assertRpcDisconnected(call);
        var loop = fixture.rpc.onDisconnection();
        assertTrue(loop.isDone());
        loop.join();
    }

    @Test
    public void testBackgroundLoopFailureWithExceptionalShutdown() {
        var fixture = new Fixture();
        var call = fixture.call();
        // The transport reports I/O errors via CompletionException, as required
        // by the existing shutdown assertion.
        fixture.connection.shutdownResult = CompletableFuture.failedFuture(
                new CompletionException(new ClosedChannelException()));
        fixture.rpc.runMessageLoop();
        assertEquals(1, fixture.connection.readCount);
        assertFalse(fixture.rpc.onDisconnection().isDone());

        fixture.connection.read.completeExceptionally(new IOException("read failed"));

        fixture.assertDisconnected();
        assertRpcDisconnected(call);
        assertRpcDisconnected(fixture.rpc.onDisconnection());
        var shutdown = fixture.disconnectInfo.join().shutdownPromise;
        assertTrue(shutdown.isDone());
        shutdown.join();
        assertEquals(1, fixture.connection.readCount);
    }

    @Test
    public void testCancelledReadDisconnects() {
        var fixture = new Fixture();
        var call = fixture.call();
        var poll = fixture.rpc.pollOnce();
        fixture.connection.read.cancel(false);

        assertTrue(poll.isCompletedExceptionally());
        fixture.assertDisconnected();
        assertRpcDisconnected(call);
        assertRpcDisconnected(fixture.rpc.onDisconnection());
    }
}
