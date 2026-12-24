package org.capnproto;

import java.io.FileDescriptor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.Test;

import static org.junit.Assert.*;

public class ExportDeduplicationTest {
    private static final class TestConnection implements VatNetwork.Connection<String> {
        final List<RpcProtocol.Message.Reader> sent = new ArrayList<>();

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
            throw new UnsupportedOperationException();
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
        final CompletableFuture<Capability.Client> resolution;

        TestServer(CompletableFuture<Capability.Client> resolution) {
            this.resolution = resolution;
        }

        @Override
        public CompletableFuture<Capability.Client> shortenPath() {
            return resolution;
        }

        @Override
        protected DispatchCallResult dispatchCall(long interfaceId, short methodId,
                CallContext<AnyPointer.Reader, AnyPointer.Builder> context) {
            return result(READY_NOW);
        }
    }

    private static ClientHook settledCapability() {
        return new Capability.Client(new TestServer(null)).getHook();
    }

    private static final class Descriptor {
        final int id;
        final RpcProtocol.CapDescriptor.Reader reader;

        Descriptor(int id, RpcProtocol.CapDescriptor.Reader reader) {
            this.id = id;
            this.reader = reader;
        }
    }

    private static final class Fixture {
        final TestConnection connection = new TestConnection();
        final RpcState<String> rpc = new RpcState<>(null, connection,
                new CompletableFuture<RpcState.DisconnectInfo>());
        final Method writeDescriptor;
        final ExportTable<RpcState.Export> exports;
        final Map<ClientHook, Integer> reverse;

        @SuppressWarnings("unchecked")
        Fixture() throws ReflectiveOperationException {
            writeDescriptor = RpcState.class.getDeclaredMethod("writeDescriptor",
                    ClientHook.class, RpcProtocol.CapDescriptor.Builder.class, List.class, List.class);
            writeDescriptor.setAccessible(true);
            Field exportsField = RpcState.class.getDeclaredField("exports");
            exportsField.setAccessible(true);
            exports = (ExportTable<RpcState.Export>) exportsField.get(rpc);
            Field reverseField = RpcState.class.getDeclaredField("exportsByCap");
            reverseField.setAccessible(true);
            reverse = (Map<ClientHook, Integer>) reverseField.get(rpc);
        }

        Descriptor export(ClientHook cap) throws ReflectiveOperationException {
            var message = new MessageBuilder();
            var root = message.getRoot(AnyPointer.factory);
            var builder = root.initAs(RpcProtocol.CapDescriptor.factory);
            var afterSend = new ArrayList<Runnable>();
            var id = (Integer) writeDescriptor.invoke(rpc, cap, builder,
                    new ArrayList<FileDescriptor>(), afterSend);
            assertNotNull(id);
            // These descriptor-only tests simulate the enclosing message having been sent.
            afterSend.forEach(Runnable::run);
            return new Descriptor(id, root.asReader().getAs(RpcProtocol.CapDescriptor.factory));
        }

        RpcProtocol.Resolve.Reader resolve(int index, int expectedId) {
            var message = connection.sent.get(index);
            assertTrue(message.isResolve());
            var resolve = message.getResolve();
            assertEquals(expectedId, resolve.getPromiseId());
            return resolve;
        }
    }

    @Test
    public void testRepeatedSettledCapability() throws Exception {
        var f = new Fixture();
        var cap = settledCapability();
        var first = f.export(cap);
        var second = f.export(cap);

        assertTrue(first.reader.isSenderHosted());
        assertTrue(second.reader.isSenderHosted());
        assertEquals(first.id, first.reader.getSenderHosted());
        assertEquals(first.id, second.reader.getSenderHosted());
        assertEquals(first.id, second.id);
        assertEquals(2, f.exports.find(first.id).refcount);
        assertEquals(Integer.valueOf(first.id), f.reverse.get(cap));
        assertEquals(1, f.reverse.size());
        assertTrue(f.connection.sent.isEmpty());
    }

    @Test
    public void testDistinctCapabilitiesRemainDistinct() throws Exception {
        var f = new Fixture();
        var a = settledCapability();
        var b = settledCapability();
        var first = f.export(a);
        var second = f.export(b);

        assertNotEquals(first.id, second.id);
        assertSame(a, f.exports.find(first.id).clientHook);
        assertSame(b, f.exports.find(second.id).clientHook);
        assertEquals(1, f.exports.find(first.id).refcount);
        assertEquals(1, f.exports.find(second.id).refcount);
        assertEquals(2, f.reverse.size());
    }

    @Test
    public void testPartialAndFinalRelease() throws Exception {
        var f = new Fixture();
        var cap = settledCapability();
        var first = f.export(cap);
        var second = f.export(cap);
        assertEquals(first.id, second.id);
        var entry = f.exports.find(first.id);

        f.rpc.releaseExport(first.id, 1);
        assertSame(entry, f.exports.find(first.id));
        assertEquals(1, entry.refcount);
        assertEquals(Integer.valueOf(first.id), f.reverse.get(cap));

        f.rpc.releaseExport(first.id, 1);
        assertNull(f.exports.find(first.id));
        assertFalse(f.reverse.containsKey(cap));
        assertTrue(f.reverse.isEmpty());

        // A fresh export can safely reuse the freed ID.
        var fresh = f.export(cap);
        assertEquals(first.id, fresh.id);
        assertNotSame(entry, f.exports.find(fresh.id));
        assertEquals(1, f.exports.find(fresh.id).refcount);
    }

    @Test
    public void testRepeatedPromiseResolvesExactlyOnce() throws Exception {
        var f = new Fixture();
        var completion = new CompletableFuture<ClientHook>();
        var promise = Capability.newLocalPromiseClient(completion);
        var first = f.export(promise);
        var second = f.export(promise);

        assertTrue(first.reader.isSenderPromise());
        assertTrue(second.reader.isSenderPromise());
        assertEquals(first.id, first.reader.getSenderPromise());
        assertEquals(first.id, second.reader.getSenderPromise());
        assertEquals(first.id, second.id);
        assertEquals(2, f.exports.find(first.id).refcount);
        assertTrue(f.connection.sent.isEmpty());

        var target = settledCapability();
        completion.complete(target);

        assertEquals(1, f.connection.sent.size());
        var resolve = f.resolve(0, first.id);
        assertTrue(resolve.isCap());
        assertTrue(resolve.getCap().isSenderHosted());
        int targetId = resolve.getCap().getSenderHosted();
        assertNotEquals(first.id, targetId);
        assertSame(target, f.exports.find(first.id).clientHook);
        assertSame(target, f.exports.find(targetId).clientHook);
        assertEquals(2, f.exports.find(first.id).refcount);
        assertEquals(1, f.exports.find(targetId).refcount);
        assertFalse(f.reverse.containsKey(promise));
        assertEquals(Integer.valueOf(targetId), f.reverse.get(target));

        // Re-export the resolved capability, not the old promise ID.
        var third = f.export(promise);
        assertTrue(third.reader.isSenderHosted());
        assertEquals(targetId, third.id);
        assertEquals(2, f.exports.find(targetId).refcount);
        assertEquals(1, f.connection.sent.size());

        f.rpc.releaseExport(first.id, 2);
        assertNull(f.exports.find(first.id));
        assertEquals(Integer.valueOf(targetId), f.reverse.get(target));
        f.rpc.releaseExport(targetId, 2);
        assertTrue(f.reverse.isEmpty());
    }

    @Test
    public void testPromiseToNewPromiseReusesExport() throws Exception {
        var f = new Fixture();
        var firstCompletion = new CompletableFuture<ClientHook>();
        var secondCompletion = new CompletableFuture<ClientHook>();
        var firstPromise = Capability.newLocalPromiseClient(firstCompletion);
        var secondPromise = Capability.newLocalPromiseClient(secondCompletion);
        var first = f.export(firstPromise);

        firstCompletion.complete(secondPromise);
        assertTrue(f.connection.sent.isEmpty());
        assertFalse(f.reverse.containsKey(firstPromise));
        assertEquals(Integer.valueOf(first.id), f.reverse.get(secondPromise));
        assertSame(secondPromise, f.exports.find(first.id).clientHook);

        var repeated = f.export(secondPromise);
        assertEquals(first.id, repeated.id);
        assertTrue(repeated.reader.isSenderPromise());
        assertEquals(first.id, repeated.reader.getSenderPromise());
        assertEquals(2, f.exports.find(first.id).refcount);

        secondCompletion.complete(settledCapability());
        assertEquals(1, f.connection.sent.size());
        assertTrue(f.resolve(0, first.id).getCap().isSenderHosted());
    }

    @Test
    public void testPromiseToAlreadyExportedPromise() throws Exception {
        var f = new Fixture();
        var firstCompletion = new CompletableFuture<ClientHook>();
        var secondCompletion = new CompletableFuture<ClientHook>();
        var firstPromise = Capability.newLocalPromiseClient(firstCompletion);
        var secondPromise = Capability.newLocalPromiseClient(secondCompletion);
        var first = f.export(firstPromise);
        var second = f.export(secondPromise);
        assertNotEquals(first.id, second.id);

        firstCompletion.complete(secondPromise);

        assertEquals(1, f.connection.sent.size());
        var resolve = f.resolve(0, first.id);
        assertTrue(resolve.isCap());
        assertTrue(resolve.getCap().isSenderPromise());
        assertEquals(second.id, resolve.getCap().getSenderPromise());
        assertEquals(2, f.exports.find(second.id).refcount);
        assertEquals(Integer.valueOf(second.id), f.reverse.get(secondPromise));

        // Removing the alias must not remove the surviving reverse mapping.
        f.rpc.releaseExport(first.id, 1);
        assertNull(f.exports.find(first.id));
        assertEquals(Integer.valueOf(second.id), f.reverse.get(secondPromise));
        var repeated = f.export(secondPromise);
        assertEquals(second.id, repeated.id);
        assertTrue(repeated.reader.isSenderPromise());
        assertEquals(3, f.exports.find(second.id).refcount);

        secondCompletion.complete(settledCapability());
        assertEquals(2, f.connection.sent.size());
        assertTrue(f.resolve(1, second.id).getCap().isSenderHosted());
    }

    @Test
    public void testRejectedPromiseRemovesReverseMapping() throws Exception {
        var f = new Fixture();
        // Unlike QueuedClient, shortenPath() propagates exceptional completion
        // through whenMoreResolved(), exercising Resolve.exception directly.
        var completion = new CompletableFuture<Capability.Client>();
        var promise = new Capability.Client(new TestServer(completion)).getHook();
        var first = f.export(promise);
        var second = f.export(promise);
        assertEquals(first.id, second.id);
        assertTrue(first.reader.isSenderPromise());
        assertTrue(second.reader.isSenderPromise());

        completion.completeExceptionally(new IllegalStateException("resolution failed"));

        assertEquals(1, f.connection.sent.size());
        var resolve = f.resolve(0, first.id);
        assertTrue(resolve.isException());
        assertTrue(resolve.getException().getReason().toString().contains("resolution failed"));
        assertFalse(f.reverse.containsKey(promise));
        assertEquals(2, f.exports.find(first.id).refcount);

        f.rpc.releaseExport(first.id, 2);
        assertNull(f.exports.find(first.id));
        assertTrue(f.reverse.isEmpty());
    }

    @Test
    public void testLateResolutionAfterReleaseAndIdReuse() throws Exception {
        var f = new Fixture();
        var completion = new CompletableFuture<ClientHook>();
        var promise = Capability.newLocalPromiseClient(completion);
        var first = f.export(promise);
        f.rpc.releaseExport(first.id, 1);
        assertFalse(f.reverse.containsKey(promise));
        assertNull(f.exports.find(first.id));

        var replacement = settledCapability();
        var second = f.export(replacement);
        assertEquals(first.id, second.id);
        var entry = f.exports.find(second.id);

        completion.complete(settledCapability());

        assertTrue(f.connection.sent.isEmpty());
        assertSame(entry, f.exports.find(second.id));
        assertSame(replacement, entry.clientHook);
        assertEquals(1, entry.refcount);
        assertEquals(Integer.valueOf(second.id), f.reverse.get(replacement));
        assertEquals(1, f.reverse.size());
    }
}
