package org.itxtech.synapseapi.multiprotocol.protocol126.protocol;

import cn.nukkit.utils.BinaryStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TextPacket126 协议编解码工具测试")
class TextPacket126Test {

    private static TextPacket126 decodeWire(BinaryStream wire, boolean neteaseMode) {
        TextPacket126 packet = new TextPacket126();
        packet.neteaseMode = neteaseMode;
        packet.setBuffer(wire.getBuffer(), 0);
        packet.decode();
        return packet;
    }

    @DisplayName("入站空 message 在三种 bodyType 下不应抛出 IndexOutOfBoundsException")
    @Test
    void allowsEmptyInboundMessageAcrossAllBodyTypes() {
        BinaryStream messageOnlyWire = new BinaryStream();
        messageOnlyWire.putBoolean(false);
        messageOnlyWire.putByte(TextPacket126.BODY_TYPE_MESSAGE_ONLY);
        messageOnlyWire.putByte(TextPacket126.TYPE_RAW);
        messageOnlyWire.putString("");
        messageOnlyWire.putString("xuid-1");
        messageOnlyWire.putString("pf-1");
        messageOnlyWire.putOptional((String) null, BinaryStream::putString);

        TextPacket126 messageOnly = decodeWire(messageOnlyWire, false);
        assertEquals(TextPacket126.TYPE_RAW, messageOnly.type);
        assertEquals("", messageOnly.message);
        assertEquals("xuid-1", messageOnly.sendersXUID);
        assertEquals("pf-1", messageOnly.platformIdString);
        assertNull(messageOnly.filteredMessage);
        assertTrue(messageOnly.feof());

        BinaryStream authorWire = new BinaryStream();
        authorWire.putBoolean(false);
        authorWire.putByte(TextPacket126.BODY_TYPE_AUTHOR_AND_MESSAGE);
        authorWire.putByte(TextPacket126.TYPE_CHAT);
        authorWire.putString("Steve");
        authorWire.putString("");
        authorWire.putString("xuid-2");
        authorWire.putString("pf-2");
        authorWire.putOptional("filtered", BinaryStream::putString);

        TextPacket126 author = decodeWire(authorWire, false);
        assertEquals(TextPacket126.TYPE_CHAT, author.type);
        assertEquals("Steve", author.primaryName);
        assertEquals("", author.message);
        assertEquals("filtered", author.filteredMessage);
        assertTrue(author.feof());

        BinaryStream paramsWire = new BinaryStream();
        paramsWire.putBoolean(true);
        paramsWire.putByte(TextPacket126.BODY_TYPE_MESSAGE_AND_PARAMS);
        paramsWire.putByte(TextPacket126.TYPE_TRANSLATION);
        paramsWire.putString("");
        paramsWire.putUnsignedVarInt(2);
        paramsWire.putString("p1");
        paramsWire.putString("p2");
        paramsWire.putString("xuid-3");
        paramsWire.putString("pf-3");
        paramsWire.putOptional((String) null, BinaryStream::putString);

        TextPacket126 params = decodeWire(paramsWire, false);
        assertEquals(TextPacket126.TYPE_TRANSLATION, params.type);
        assertEquals("", params.message);
        assertArrayEquals(new String[]{"p1", "p2"}, params.parameters);
        assertTrue(params.feof());
    }

    @DisplayName("出站 encode 仍将空消息替换为单空格以维持 1.26 客户端 Cereal 约束")
    @Test
    void encodeStillSubstitutesEmptyMessageWithSingleSpace() {
        TextPacket126 packet = new TextPacket126();
        packet.type = TextPacket126.TYPE_CHAT;
        packet.primaryName = "Steve";
        packet.message = "";
        packet.sendersXUID = "xuid-out";
        packet.platformIdString = "pf-out";
        packet.encode();

        BinaryStream wire = new BinaryStream(packet.getBuffer());
        assertEquals(TextPacket126.NETWORK_ID, wire.getUnsignedVarInt());
        assertFalse(wire.getBoolean());
        assertEquals(TextPacket126.BODY_TYPE_AUTHOR_AND_MESSAGE, wire.getByte());
        assertEquals(TextPacket126.TYPE_CHAT, (byte) wire.getByte());
        assertEquals("Steve", wire.getString());
        assertEquals(" ", wire.getString());
        assertEquals("xuid-out", wire.getString());
        assertEquals("pf-out", wire.getString());
        assertNull(wire.getOptional(BinaryStream::getString));
        assertTrue(wire.feof());
    }

    @DisplayName("非法 bodyType 必须显式抛出 IllegalArgumentException")
    @Test
    void rejectsUnknownBodyType() {
        BinaryStream invalid = new BinaryStream();
        invalid.putBoolean(false);
        invalid.putByte(99);
        invalid.putString("");
        invalid.putString("");
        invalid.putBoolean(false);
        assertThrows(IllegalArgumentException.class, () -> decodeWire(invalid, false));
    }
}
