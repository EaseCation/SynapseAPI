package org.itxtech.synapseapi;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.network.CompressionAlgorithm;
import cn.nukkit.network.input.ServerInputDispatcher;
import cn.nukkit.network.protocol.BatchPacket;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.utils.BinaryStream;
import cn.nukkit.utils.MainLogger;
import io.netty.channel.Channel;
import org.itxtech.synapseapi.multiprotocol.protocol11920.protocol.ModalFormResponsePacket11920;
import org.itxtech.synapseapi.network.SynapseInterface;
import org.itxtech.synapseapi.network.protocol.spp.PlayerLoginPacket;
import org.itxtech.synapseapi.network.protocol.spp.RedirectPacket;
import org.itxtech.synapseapi.network.synlib.Session;
import org.itxtech.synapseapi.network.synlib.SynapseClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import tools.jackson.core.JacksonException;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PacketDecodeAdmissionTest {
    private static final int PROTOCOL = 975;
    private static final int FORM_ID = 42;
    private static final String RESPONSE = "中文𠮷";

    @BeforeAll
    static void initializeProtocols() {
        LegacyMovementAdmissionTest.protocols();
    }

    @Test
    void redirectDropsMalformedFormAndDeliversValidUnicodeFormOnce() {
        Server server = mock(Server.class, RETURNS_DEEP_STUBS);
        doReturn(new Player[0]).when(server).getOnlinePlayerList();
        when(server.isPrimaryThread()).thenReturn(true);
        ServerInputDispatcher dispatcher = new ServerInputDispatcher(Thread.currentThread(), 16, 4096, 16, 4096,
                error -> fail(error));
        when(server.getInputDispatcher()).thenReturn(dispatcher);
        SynapseAPI api = mock(SynapseAPI.class);
        when(api.getServer()).thenReturn(server);
        when(api.isMainThreadInput()).thenReturn(true);
        Channel channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        Session transport = mock(Session.class);
        when(transport.getChannel()).thenReturn(channel);
        SynapseClient client = mock(SynapseClient.class);
        when(client.getSession()).thenReturn(transport);
        MainLogger logger = mock(MainLogger.class);

        try (MockedStatic<Server> servers = mockStatic(Server.class);
             MockedStatic<SynapseAPI> globals = mockStatic(SynapseAPI.class);
             MockedStatic<MainLogger> loggers = mockStatic(MainLogger.class);
             MockedConstruction<SynapseInterface> interfaces = mockConstruction(SynapseInterface.class,
                     (source, context) -> when(source.getClient()).thenReturn(client));
             MockedConstruction<SynapseEntry.AsyncTicker> tickers = mockConstruction(SynapseEntry.AsyncTicker.class);
             MockedConstruction<SynapsePlayer116100> players = mockConstruction(SynapsePlayer116100.class)) {
            servers.when(Server::getInstance).thenReturn(server);
            globals.when(SynapseAPI::getInstance).thenReturn(api);
            loggers.when(MainLogger::getLogger).thenReturn(logger);
            SynapseEntry entry = new SynapseEntry(api, "127.0.0.1", 10325, false, "0123456789abcdef", "test");
            PlayerLoginPacket login = new PlayerLoginPacket();
            login.protocol = PROTOCOL;
            login.uuid = UUID.randomUUID();
            login.sessionId = UUID.randomUUID();
            login.cachedLoginPacket = new byte[]{1};
            login.address = "127.0.0.1";
            login.port = 19132;
            entry.handleDataPacket(login);
            assertEquals(1, dispatcher.drainWorldTick(1));
            SynapsePlayer player = players.constructed().getFirst();
            when(player.getSessionId()).thenReturn(login.sessionId);

            entry.handleDataPacket(redirect(login.sessionId, form("[")));
            verifyJsonDecodeFailure(logger);
            verify(player, never()).handleInputDataPacket(any(), anyLong());

            entry.handleDataPacket(redirect(login.sessionId, form("\"" + RESPONSE + "\"")));
            ArgumentCaptor<DataPacket> delivered = ArgumentCaptor.forClass(DataPacket.class);
            verify(player).handleInputDataPacket(delivered.capture(), eq(0L));
            ModalFormResponsePacket11920 response = assertInstanceOf(ModalFormResponsePacket11920.class,
                    delivered.getValue());
            assertEquals(FORM_ID, response.formId);
            assertTrue(response.hasData);
            assertEquals(RESPONSE, response.data);
            assertFalse(response.canceled);
        }
    }

    @Test
    void malformedFormStillRejectsWholeBatch() {
        MainLogger logger = mock(MainLogger.class);
        try (MockedStatic<MainLogger> loggers = mockStatic(MainLogger.class)) {
            loggers.when(MainLogger::getLogger).thenReturn(logger);
            byte[] valid = form("\"" + RESPONSE + "\"");
            assertEquals(2, SynapseEntry.processBatch(batch(valid, valid), PROTOCOL, false,
                    CompressionAlgorithm.NONE).size());
            assertNull(SynapseEntry.processBatch(batch(valid, form("["), valid), PROTOCOL, false,
                    CompressionAlgorithm.NONE));
            verifyJsonDecodeFailure(logger);
        }
    }

    private static void verifyJsonDecodeFailure(MainLogger logger) {
        ArgumentCaptor<Throwable> logged = ArgumentCaptor.forClass(Throwable.class);
        verify(logger).logException(logged.capture());
        IllegalArgumentException failure = assertInstanceOf(IllegalArgumentException.class, logged.getValue());
        assertEquals("Invalid form response JSON", failure.getMessage());
        assertInstanceOf(JacksonException.class, failure.getCause());
    }

    private static byte[] form(String json) {
        BinaryStream wire = new BinaryStream();
        wire.putUnsignedVarInt(ProtocolInfo.MODAL_FORM_RESPONSE_PACKET);
        wire.putUnsignedVarInt(FORM_ID);
        wire.putBoolean(true);
        wire.putByteArray(json.getBytes(StandardCharsets.UTF_8));
        wire.putBoolean(false);
        return wire.getBuffer();
    }

    private static RedirectPacket redirect(UUID sessionId, byte[] wire) {
        RedirectPacket packet = new RedirectPacket();
        packet.sessionId = sessionId;
        packet.protocol = PROTOCOL;
        packet.mcpeBuffer = wire;
        return packet;
    }

    private static BatchPacket batch(byte[]... packets) {
        BinaryStream payload = new BinaryStream();
        for (byte[] packet : packets) {
            payload.putByteArray(packet);
        }
        BatchPacket batch = new BatchPacket();
        batch.payload = payload.getBuffer();
        return batch;
    }
}
