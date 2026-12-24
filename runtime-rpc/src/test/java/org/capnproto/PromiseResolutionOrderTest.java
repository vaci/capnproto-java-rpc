package org.capnproto;

import java.io.FileDescriptor;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.Test;

import static org.junit.Assert.*;

public class PromiseResolutionOrderTest {
    private static final class TestConnection implements VatNetwork.Connection<String> {
        final Queue<IncomingRpcMessage> incoming = new ArrayDeque<>();
        final List<RpcProtocol.Message.Reader> sent = new ArrayList<>();
        TestConnection peer;
        RuntimeException callFailure;
        Runnable onCallSend;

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
                    var reader = body.asReader().getAs(RpcProtocol.Message.factory);
                    if (reader.isCall() && callFailure != null) {
                        throw callFailure;
                    }
                    sent.add(reader);
                    peer.incoming.add(body::asReader);
                    if (reader.isCall() && onCallSend != null) {
                        onCallSend.run();
                    }
                }
                @Override
                public int sizeInWords() {
                    int words = 0;
                    for (var segment: message.getSegmentsForOutput()) {
                        words += segment.remaining() / Constants.BYTES_PER_WORD;
                    }
                    return words;
                }
            };
        }
        @Override
        public CompletableFuture<IncomingRpcMessage> receiveIncomingMessage() {
            // An unexpected read fails immediately instead of hanging the test.
            return CompletableFuture.completedFuture(incoming.remove());
        }
        @Override
        public CompletableFuture<java.lang.Void> shutdown() {
            return CompletableFuture.completedFuture(null);
        }
        @Override
        public String getPeerVatId() {
            return "peer";
        }
        @Override
        public void close() {
        }
    }

    private static final class TestServer extends Capability.Server {
        Capability.Client returned;
        Capability.Client received;

        @Override
        protected DispatchCallResult dispatchCall(long interfaceId, short methodId,
                CallContext<AnyPointer.Reader, AnyPointer.Builder> context) {
            if (!context.getParams().isNull()) {
                received = context.getParams().getAs(Capability.factory);
            }
            if (returned != null) {
                context.getResults().setAs(Capability.factory, returned);
            }
            return result(READY_NOW);
        }
    }

    private static final class Fixture {
        final TestConnection connection = new TestConnection();
        final TestConnection peerConnection = new TestConnection();
        final RpcState<String> rpc;
        final RpcState<String> peerRpc;

        Fixture(Capability.Client bootstrap) {
            this(new Capability.Client(), bootstrap);
        }
        Fixture(Capability.Client localBootstrap, Capability.Client peerBootstrap) {
            connection.peer = peerConnection;
            peerConnection.peer = connection;
            rpc = new RpcState<>(id -> localBootstrap, connection, new CompletableFuture<>());
            peerRpc = new RpcState<>(id -> peerBootstrap, peerConnection, new CompletableFuture<>());
        }
        ClientHook bootstrap() {
            var client = rpc.restore();
            drain();
            return client;
        }
        void drain() {
            while (!connection.incoming.isEmpty() || !peerConnection.incoming.isEmpty()) {
                PromiseResolutionOrderTest.drain(peerRpc, peerConnection);
                PromiseResolutionOrderTest.drain(rpc, connection);
            }
        }
        void clearSent() {
            connection.sent.clear();
            peerConnection.sent.clear();
        }
    }

    private static Capability.Client broken(String reason) {
        return new Capability.Client(new IllegalStateException(reason));
    }

    private static <T> T completed(CompletableFuture<T> future) {
        assertTrue("Future is still pending", future.isDone());
        return future.join();
    }

    private static void drain(RpcState<?> rpc, TestConnection connection) {
        while (!connection.incoming.isEmpty()) {
            completed(rpc.pollOnce());
            assertTrue("RPC disconnected while processing test traffic", rpc.isConnected());
        }
    }

    private static void assertRejected(CompletableFuture<?> future, String reason) {
        assertTrue("Capability resolution is still pending", future.isCompletedExceptionally());
        var failure = assertThrows(CompletionException.class, future::join);
        assertTrue(failure.getCause() instanceof RpcException);
        assertTrue(failure.getCause().getMessage().contains(reason));
    }

    private static void assertRejection(RpcProtocol.CapDescriptor.Reader descriptor,
                                        RpcProtocol.Message.Reader message) {
        assertTrue(descriptor.isSenderPromise());
        assertTrue(message.isResolve());
        assertEquals(descriptor.getSenderPromise(), message.getResolve().getPromiseId());
        assertTrue(message.getResolve().isException());
    }

    @Test
    public void testBrokenBootstrapIsIntroducedBeforeResolution() {
        var f = new Fixture(broken("broken bootstrap"));
        var resolution = f.rpc.restore().whenResolved();

        drain(f.peerRpc, f.peerConnection);
        assertEquals(2, f.peerConnection.sent.size());
        var returned = f.peerConnection.sent.get(0);
        assertTrue(returned.isReturn());
        assertRejection(returned.getReturn().getResults().getCapTable().get(0),
                f.peerConnection.sent.get(1));

        drain(f.rpc, f.connection);
        assertRejected(resolution, "broken bootstrap");
    }

    @Test
    public void testBrokenResultIsIntroducedBeforeResolution() {
        var server = new TestServer();
        server.returned = broken("broken result");
        var f = new Fixture(new Capability.Client(server));
        var client = f.bootstrap();
        f.clearSent();

        var response = client.newCall(1L, (short) 0).sendInternal();
        drain(f.peerRpc, f.peerConnection);
        assertEquals(2, f.peerConnection.sent.size());
        var returned = f.peerConnection.sent.get(0);
        assertTrue(returned.isReturn());
        assertRejection(returned.getReturn().getResults().getCapTable().get(0),
                f.peerConnection.sent.get(1));

        f.drain();
        var result = completed(response).getAs(Capability.factory);
        assertRejected(result.whenResolved(), "broken result");
    }

    @Test
    public void testBrokenParameterIsIntroducedBeforeResolution() {
        var server = new TestServer();
        var f = new Fixture(new Capability.Client(server));
        var client = f.bootstrap();
        f.clearSent();

        var request = client.newCall(1L, (short) 0);
        request.getParams().setAs(Capability.factory, broken("broken parameter"));
        var response = request.sendInternal();
        assertEquals(2, f.connection.sent.size());
        var call = f.connection.sent.get(0);
        assertTrue(call.isCall());
        assertRejection(call.getCall().getParams().getCapTable().get(0), f.connection.sent.get(1));

        f.drain();
        completed(response);
        assertNotNull(server.received);
        assertRejected(server.received.whenResolved(), "broken parameter");
    }

    @Test
    public void testRepeatedBrokenCapabilityResolvesOnce() {
        var f = new Fixture(new Capability.Client(new TestServer()));
        var client = f.bootstrap();
        f.clearSent();

        var request = client.newCall(1L, (short) 0);
        var list = request.getParams().initAs(CapabilityList.factory, 2);
        var cap = broken("shared failure");
        list.set(0, cap);
        list.set(1, cap);
        request.sendInternal();

        assertEquals(2, f.connection.sent.size());
        var call = f.connection.sent.get(0);
        assertTrue(call.isCall());
        var caps = call.getCall().getParams().getCapTable();
        assertEquals(2, caps.size());
        assertRejection(caps.get(0), f.connection.sent.get(1));
        assertRejection(caps.get(1), f.connection.sent.get(1));
    }

    @Test
    public void testPendingPromiseResolvesAfterSend() {
        var completion = new CompletableFuture<ClientHook>();
        var f = new Fixture(new Capability.Client(Capability.newLocalPromiseClient(completion)));
        var resolution = f.bootstrap().whenResolved();
        assertFalse(resolution.isDone());
        assertEquals(1, f.peerConnection.sent.size());
        int promiseId = f.peerConnection.sent.get(0).getReturn().getResults()
                .getCapTable().get(0).getSenderPromise();

        completion.complete(new Capability.Client(new TestServer()).getHook());
        assertEquals(2, f.peerConnection.sent.size());
        var resolved = f.peerConnection.sent.get(1);
        assertTrue(resolved.isResolve());
        assertEquals(promiseId, resolved.getResolve().getPromiseId());
        assertTrue(resolved.getResolve().getCap().isSenderHosted());
        f.drain();
        completed(resolution);
    }

    @Test
    public void testPromiseRejectedDuringSendIsNotLost() {
        var server = new TestServer();
        var f = new Fixture(new Capability.Client(server));
        var client = f.bootstrap();
        f.clearSent();
        var completion = new CompletableFuture<ClientHook>();
        var request = client.newCall(1L, (short) 0);
        request.getParams().setAs(Capability.factory,
                new Capability.Client(Capability.newLocalPromiseClient(completion)));
        f.connection.onCallSend = () -> completion.completeExceptionally(
                new IllegalStateException("rejected during send"));

        var response = request.sendInternal();
        assertEquals(2, f.connection.sent.size());
        var call = f.connection.sent.get(0);
        assertTrue(call.isCall());
        assertRejection(call.getCall().getParams().getCapTable().get(0), f.connection.sent.get(1));
        f.drain();
        completed(response);
        assertNotNull(server.received);
        assertRejected(server.received.whenResolved(), "rejected during send");
    }

    @Test
    public void testFailedSendDoesNotStartResolution() {
        var f = new Fixture(new Capability.Client(new TestServer()));
        var client = f.bootstrap();
        f.clearSent();
        var completion = new CompletableFuture<ClientHook>();
        var request = client.newCall(1L, (short) 0);
        request.getParams().setAs(Capability.factory,
                new Capability.Client(Capability.newLocalPromiseClient(completion)));
        var failure = new IllegalStateException("send failed");
        f.connection.callFailure = failure;

        var response = request.sendInternal();
        assertTrue(response.isCompletedExceptionally());
        assertSame(failure, assertThrows(CompletionException.class, response::join).getCause());
        assertTrue(f.connection.sent.isEmpty());

        // No callback should remain registered for a promise the peer never received.
        completion.completeExceptionally(new IllegalStateException("rejected after failed send"));
        assertTrue(f.connection.sent.isEmpty());
    }

    @Test
    public void testDisconnectDuringSendSuppressesResolution() {
        var f = new Fixture(new Capability.Client(new TestServer()));
        var client = f.bootstrap();
        f.clearSent();
        var request = client.newCall(1L, (short) 0);
        request.getParams().setAs(Capability.factory, broken("not sent after disconnect"));
        f.connection.onCallSend = () -> f.rpc.disconnect(RpcException.disconnected("send disconnected"));

        var response = request.sendInternal();
        assertTrue(f.rpc.isDisconnected());
        assertTrue(response.isCompletedExceptionally());
        assertEquals(2, f.connection.sent.size());
        assertTrue(f.connection.sent.get(0).isCall());
        assertTrue(f.connection.sent.get(1).isAbort());
    }

    @Test
    public void testResolveIntroducesNestedPromiseBeforeResolvingIt() {
        var completion = new CompletableFuture<ClientHook>();
        var f = new Fixture(broken("nested failure"),
                new Capability.Client(Capability.newLocalPromiseClient(completion)));
        var resolution = f.bootstrap().whenResolved();
        assertFalse(resolution.isDone());
        int promiseId = f.peerConnection.sent.get(0).getReturn().getResults()
                .getCapTable().get(0).getSenderPromise();

        var reflected = (RpcState<?>.RpcClient) f.peerRpc.restore();
        f.drain();
        assertRejected(reflected.whenResolved(), "nested failure");
        f.clearSent();

        // Retain a forwarding layer so Resolve.cap must encode the now-broken RPC promise.
        var forwarding = f.peerRpc.new RpcClient() {
            @Override
            public Integer writeDescriptor(RpcProtocol.CapDescriptor.Builder descriptor,
                                           List<FileDescriptor> fds, List<Runnable> afterSend) {
                return reflected.writeDescriptor(descriptor, fds, afterSend);
            }
            @Override
            public ClientHook writeTarget(RpcProtocol.MessageTarget.Builder target) {
                return reflected.writeTarget(target);
            }
        };
        completion.complete(forwarding);

        assertEquals(2, f.peerConnection.sent.size());
        var outer = f.peerConnection.sent.get(0);
        assertTrue(outer.isResolve());
        assertEquals(promiseId, outer.getResolve().getPromiseId());
        assertTrue(outer.getResolve().isCap());
        assertRejection(outer.getResolve().getCap(), f.peerConnection.sent.get(1));
        assertNotEquals(promiseId, outer.getResolve().getCap().getSenderPromise());
        f.drain();
        assertRejected(resolution, "nested failure");
    }
}
