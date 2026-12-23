package org.capnproto;

import org.capnproto.rpctest.Test.TestCapabilityTableView;
import org.capnproto.rpctest.Test.TestInterface;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

public class CapabilityTableViewTest {
    private static TestInterface.Client newClient() {
        return new TestInterface.Client(new TestInterface.Server() {});
    }

    @org.junit.Test
    public void structAsReaderPreservesCapability() {
        var client = newClient();
        var builder = new MessageBuilder().initRoot(TestCapabilityTableView.factory);
        builder.setCap(client);
        assertSame(client.getHook(), builder.getCap().getHook());

        var reader = builder.asReader();
        assertSame(builder.capTable, reader.capTable);
        assertSame(client.getHook(), reader.getCap().getHook());
    }

    @org.junit.Test
    public void groupBuilderGetterPreservesCapability() {
        var client = newClient();
        var builder = new MessageBuilder().initRoot(TestCapabilityTableView.factory);
        assertNotNull(builder.capTable);

        var group = builder.getNested();
        assertSame(builder.capTable, group.capTable);
        group.setCap(client);
        assertSame(client.getHook(), group.getCap().getHook());
    }

    @org.junit.Test
    public void groupBuilderInitializerPreservesCapability() {
        var client = newClient();
        var builder = new MessageBuilder().initRoot(TestCapabilityTableView.factory);
        assertNotNull(builder.capTable);

        var group = builder.initNested();
        assertSame(builder.capTable, group.capTable);
        group.setCap(client);
        assertSame(client.getHook(), group.getCap().getHook());
    }

    @org.junit.Test
    public void groupReaderGetterPreservesCapability() {
        var client = newClient();
        var root = new MessageBuilder().getRoot(AnyPointer.factory);
        var builder = root.initAs(TestCapabilityTableView.factory);

        // Bypass generated asReader() to isolate the reader group accessor.
        var reader = root.asReader().getAs(TestCapabilityTableView.factory);
        assertNotNull(reader.capTable);
        var group = reader.getNested();
        assertSame(reader.capTable, group.capTable);

        builder.getNested().setCap(client);
        assertSame(client.getHook(), group.getCap().getHook());
    }

    @org.junit.Test
    public void capabilityListAsReaderPreservesCapability() {
        var client = newClient();
        var root = new MessageBuilder().getRoot(AnyPointer.factory);
        var list = root.initAs(CapabilityList.factory, 1);
        list.set(0, client);
        assertSame(client.getHook(), list.get(0).getHook());

        var reader = list.asReader();
        assertSame(list.capTable, reader.capTable);
        assertSame(client.getHook(), reader.get(0).getHook());
    }

    @org.junit.Test
    public void structListAsReaderPreservesCapability() {
        var client = newClient();
        var root = new MessageBuilder().getRoot(AnyPointer.factory);
        var list = root.initAs(TestCapabilityTableView.listFactory, 1);
        list.get(0).setCap(client);
        assertSame(client.getHook(), list.get(0).getCap().getHook());

        var reader = list.asReader(TestCapabilityTableView.factory);
        assertSame(list.capTable, reader.capTable);
        assertSame(client.getHook(), reader.get(0).getCap().getHook());
    }

    @org.junit.Test
    public void nestedListAsReaderPreservesCapability() {
        var client = newClient();
        var root = new MessageBuilder().getRoot(AnyPointer.factory);
        var factory = new ListList.Factory<>(CapabilityList.factory);
        var list = root.initAs(factory, 1);
        list.init(0, 1).set(0, client);
        assertSame(client.getHook(), list.get(0).get(0).getHook());

        var reader = list.asReader(CapabilityList.factory);
        assertSame(list.capTable, reader.capTable);
        assertSame(client.getHook(), reader.get(0).get(0).getHook());
    }
}
