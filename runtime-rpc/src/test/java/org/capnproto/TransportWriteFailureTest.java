package org.capnproto;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousByteChannel;
import java.nio.channels.Channels;
import java.nio.channels.CompletionHandler;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import org.junit.Test;

import static org.junit.Assert.*;

public class TransportWriteFailureTest {
    // The test controls all I/O completions, including inline failures.
    private static final class TestChannel implements AsynchronousByteChannel {
        private Consumer<ByteBuffer> pendingRead;
        private Consumer<Throwable> pendingWrite;
        private IOException nextWriteFailure;
        private boolean open = true;
        int readCount;
        int writeCount;

        @Override
        public <A> void read(ByteBuffer dst, A attachment,
                             CompletionHandler<Integer, ? super A> handler) {
            assertNull("Concurrent read", pendingRead);
            ++readCount;
            pendingRead = bytes -> {
                if (bytes == null) {
                    handler.completed(-1, attachment);
                } else {
                    int n = Math.min(dst.remaining(), bytes.remaining());
                    var slice = bytes.slice();
                    slice.limit(n);
                    dst.put(slice);
                    bytes.position(bytes.position() + n);
                    handler.completed(n, attachment);
                }
            };
        }

        @Override
        public <A> void write(ByteBuffer src, A attachment,
                              CompletionHandler<Integer, ? super A> handler) {
            assertNull("Concurrent write", pendingWrite);
            ++writeCount;
            pendingWrite = failure -> {
                if (failure != null) {
                    handler.failed(failure, attachment);
                } else {
                    int n = src.remaining();
                    src.position(src.limit());
                    handler.completed(n, attachment);
                }
            };
            if (nextWriteFailure != null) {
                var failure = nextWriteFailure;
                nextWriteFailure = null;
                finishWrite(failure);
            }
        }

        void finishWrite(Throwable failure) {
            var complete = pendingWrite;
            assertNotNull("No pending write", complete);
            pendingWrite = null;
            complete.accept(failure);
        }

        void finishWrites() {
            while (pendingWrite != null) {
                finishWrite(null);
            }
        }

        void finishRead(ByteBuffer bytes) {
            var complete = pendingRead;
            assertNotNull("No pending read", complete);
            pendingRead = null;
            complete.accept(bytes);
        }

        void deliver(MessageBuilder message) throws IOException {
            var out = new ByteArrayOutputStream();
            Serialize.write(Channels.newChannel(out), message);
            var bytes = ByteBuffer.wrap(out.toByteArray());
            while (bytes.hasRemaining()) {
                finishRead(bytes);
            }
        }

        @Override
        public Future<Integer> read(ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Future<Integer> write(ByteBuffer src) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
            if (pendingRead != null) {
                finishRead(null);
            }
        }
    }

    private static final class Fixture {
        final TestChannel channel = new TestChannel();
        final TwoPartyVatNetwork network = new TwoPartyVatNetwork(
                channel, RpcTwoPartyProtocol.Side.CLIENT);
        final CompletableFuture<RpcState.DisconnectInfo> disconnected = new CompletableFuture<>();
        final RpcState<RpcTwoPartyProtocol.VatId.Reader> rpc =
                new RpcState<>(null, network.asConnection(), disconnected);
        final ClientHook bootstrap = rpc.restore();

        RemotePromise<AnyPointer.Reader> call() {
            return bootstrap.newCall(1L, (short) 0).sendInternal();
        }

        void assertDisconnected() {
            assertTrue(rpc.isDisconnected());
            assertTrue(disconnected.isDone());
            assertFalse(disconnected.isCompletedExceptionally());
            var shutdown = disconnected.join().shutdownPromise;
            assertTrue("Shutdown is still pending", shutdown.isDone());
            shutdown.join();
            assertRpcDisconnected(rpc.onDisconnection());
        }
    }

    private static void assertFailure(CompletableFuture<?> future, Throwable failure) {
        assertTrue("Future is still pending", future.isDone());
        assertSame(failure, assertThrows(CompletionException.class, future::join).getCause());
    }

    private static void assertRpcDisconnected(CompletableFuture<?> future) {
        assertTrue("RPC future is still pending", future.isDone());
        var failure = assertThrows(CompletionException.class, future::join).getCause();
        assertTrue("Expected RpcException, got " + failure, failure instanceof RpcException);
        assertEquals(RpcException.Type.DISCONNECTED, ((RpcException) failure).getType());
    }

    @Test
    public void testWriteFailureRejectsAllOutstandingCalls() {
        var f = new Fixture();
        f.channel.finishWrites(); // Successfully send the bootstrap message first.
        var first = f.call();
        var second = f.call(); // Queued behind the first call's write.
        var poll = f.rpc.pollOnce();
        assertFalse(first.isDone());
        assertFalse(second.isDone());
        assertFalse(poll.isDone());
        int writes = f.channel.writeCount;

        var failure = new IOException("write failed");
        f.channel.finishWrite(failure);

        // The physical read has not completed. A failed write alone must disconnect RPC.
        assertNotNull(f.channel.pendingRead);
        assertFailure(poll, failure);
        f.assertDisconnected();
        assertRpcDisconnected(first);
        assertRpcDisconnected(second);
        assertEquals("No further writes after failure (including Abort)", writes, f.channel.writeCount);
        assertRpcDisconnected(f.rpc.pollOnce());
        assertEquals(1, f.channel.readCount);
        f.network.close();
    }

    @Test
    public void testWriteFailureBeforePollingIsRetained() {
        var f = new Fixture();
        var call = f.call();
        var failure = new IOException("bootstrap write failed");
        f.channel.finishWrite(failure);
        assertEquals(0, f.channel.readCount);

        assertFailure(f.rpc.pollOnce(), failure);
        f.assertDisconnected();
        assertRpcDisconnected(call);
        assertEquals("Do not start a read on a failed transport", 0, f.channel.readCount);
        // Later receives see the original failure too.
        assertFailure(f.network.receiveIncomingMessage(), failure);
        assertEquals(0, f.channel.readCount);
        f.network.close();
    }

    @Test
    public void testWriteFailureBetweenConditionalPolls() {
        var f = new Fixture();
        var call = f.call();
        var until = new CompletableFuture<java.lang.Void>();
        var poll = f.rpc.pollOnce(until);
        until.complete(null);
        assertTrue(poll.isDone());
        poll.join();
        assertFalse(call.isDone());
        assertEquals(1, f.channel.readCount);

        var failure = new IOException("write failed between polls");
        f.channel.finishWrite(failure);
        assertFailure(f.rpc.pollOnce(), failure);
        f.assertDisconnected();
        assertRpcDisconnected(call);
        assertEquals("Consume retained read, rather than start another", 1, f.channel.readCount);
        f.network.close();
    }

    @Test
    public void testInlineWriteFailureClosesConnection() {
        var channel = new TestChannel();
        var network = new TwoPartyVatNetwork(channel, RpcTwoPartyProtocol.Side.CLIENT);
        var system = new RpcSystem<RpcTwoPartyProtocol.VatId.Reader>(network);
        var bootstrap = system.bootstrap(network.getPeerVatId());
        channel.finishWrites();
        system.accept(network.asConnection()); // Start the receive loop.
        assertEquals(1, channel.readCount);
        assertTrue(channel.isOpen());

        // Failure notification may run synchronously inside send(). Shutdown
        // must see the already-published failed write chain.
        channel.nextWriteFailure = new IOException("inline write failure");
        var call = bootstrap.getHook().newCall(1L, (short) 0).sendInternal();

        assertRpcDisconnected(call);
        assertFalse("RpcSystem must close the failed connection", channel.isOpen());
        var closed = network.onDisconnect();
        assertTrue(closed.isDone());
        closed.join();
    }

    @Test
    public void testSuccessfulWritesDoNotCompleteRead() throws IOException {
        var channel = new TestChannel();
        var network = new TwoPartyVatNetwork(channel, RpcTwoPartyProtocol.Side.CLIENT);
        var read = network.receiveIncomingMessage();
        var outgoing = network.newOutgoingMessage(16);
        outgoing.getBody().setAs(Text.factory, new Text.Reader("outgoing"));
        outgoing.send();
        channel.finishWrites();
        assertFalse("Successful writes must not wake the read", read.isDone());

        var incoming = new MessageBuilder();
        incoming.getRoot(AnyPointer.factory).setAs(Text.factory, new Text.Reader("incoming"));
        channel.deliver(incoming);
        assertTrue(read.isDone());
        assertEquals("incoming", read.join().getBody().getAs(Text.factory).toString());

        var next = network.receiveIncomingMessage();
        assertFalse(next.isDone());
        channel.finishRead(null); // Preserve existing EOF behaviour.
        assertTrue(next.isDone());
        assertNull(next.join());
        network.shutdown().join();
        network.close();
    }
}
