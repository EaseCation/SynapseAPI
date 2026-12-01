package org.itxtech.synapseapi.multiprotocol.protocol121130.protocol;

import cn.nukkit.utils.BinaryStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TextPacket121130 协议编解码工具测试")
class TextPacket121130Test {

    private static final String[] STANDARD_MESSAGE_ONLY_PLACEHOLDERS = {
            "raw", "tip", "systemmessage", "textobjectwhisper", "textobjectannouncement", "textobject"
    };
    private static final String[] STANDARD_AUTHOR_AND_MESSAGE_PLACEHOLDERS = {
            "chat", "whisper", "announcement"
    };
    private static final String[] STANDARD_MESSAGE_AND_PARAMS_PLACEHOLDERS = {
            "translate", "popup", "jukeboxpopup"
    };

    private static TextPacket121130 decodeWire(BinaryStream wire, boolean neteaseMode) {
        TextPacket121130 packet = new TextPacket121130();
        packet.neteaseMode = neteaseMode;
        packet.setBuffer(wire.getBuffer(), 0);
        packet.decode();
        return packet;
    }

    private static BinaryStream writeMessageOnlyWire(
            boolean localized,
            String[] placeholders,
            byte type,
            String message,
            String xuid,
            String platformId,
            String filteredMessage
    ) {
        BinaryStream out = new BinaryStream();
        out.putBoolean(localized);
        out.putByte(TextPacket121130.BODY_TYPE_MESSAGE_ONLY);
        for (String placeholder : placeholders) {
            out.putString(placeholder);
        }
        out.putByte(type);
        out.putString(message);
        out.putString(xuid);
        out.putString(platformId);
        out.putOptional(filteredMessage, BinaryStream::putString);
        return out;
    }

    private static BinaryStream writeAuthorAndMessageWire(
            boolean localized,
            String[] placeholders,
            byte type,
            String primaryName,
            String message,
            String[] neteaseParams,
            String xuid,
            String platformId,
            String filteredMessage
    ) {
        BinaryStream out = new BinaryStream();
        out.putBoolean(localized);
        out.putByte(TextPacket121130.BODY_TYPE_AUTHOR_AND_MESSAGE);
        for (String placeholder : placeholders) {
            out.putString(placeholder);
        }
        out.putByte(type);
        out.putString(primaryName);
        out.putString(message);
        if (neteaseParams != null) {
            out.putUnsignedVarInt(neteaseParams.length);
            for (String param : neteaseParams) {
                out.putString(param);
            }
        }
        out.putString(xuid);
        out.putString(platformId);
        out.putOptional(filteredMessage, BinaryStream::putString);
        return out;
    }

    private static BinaryStream writeMessageAndParamsWire(
            boolean localized,
            String[] placeholders,
            byte type,
            String message,
            String[] params,
            String xuid,
            String platformId,
            String filteredMessage
    ) {
        BinaryStream out = new BinaryStream();
        out.putBoolean(localized);
        out.putByte(TextPacket121130.BODY_TYPE_MESSAGE_AND_PARAMS);
        for (String placeholder : placeholders) {
            out.putString(placeholder);
        }
        out.putByte(type);
        out.putString(message);
        out.putUnsignedVarInt(params.length);
        for (String param : params) {
            out.putString(param);
        }
        out.putString(xuid);
        out.putString(platformId);
        out.putOptional(filteredMessage, BinaryStream::putString);
        return out;
    }

    @DisplayName("标准 1.21.130 线协议字节流在三种 bodyType 下应准确解码并完整消费缓冲区")
    @Test
    void decodesStandardWirePayloadsAcrossAllBodyTypes() {
        TextPacket121130 messageOnly = decodeWire(
                writeMessageOnlyWire(false, STANDARD_MESSAGE_ONLY_PLACEHOLDERS, TextPacket121130.TYPE_RAW,
                        "hello raw", "2535412345678901", "plat-1", "filtered raw"),
                false
        );
        assertFalse(messageOnly.isLocalized);
        assertEquals(TextPacket121130.TYPE_RAW, messageOnly.type);
        assertEquals("hello raw", messageOnly.message);
        assertEquals("2535412345678901", messageOnly.sendersXUID);
        assertEquals("plat-1", messageOnly.platformIdString);
        assertEquals("filtered raw", messageOnly.filteredMessage);
        assertTrue(messageOnly.feof());

        TextPacket121130 authorAndMessage = decodeWire(
                writeAuthorAndMessageWire(false, STANDARD_AUTHOR_AND_MESSAGE_PLACEHOLDERS, TextPacket121130.TYPE_CHAT,
                        "Steve", "hello chat", null, "10001", "xbox", null),
                false
        );
        assertEquals(TextPacket121130.TYPE_CHAT, authorAndMessage.type);
        assertEquals("Steve", authorAndMessage.primaryName);
        assertEquals("hello chat", authorAndMessage.message);
        assertEquals("10001", authorAndMessage.sendersXUID);
        assertEquals("xbox", authorAndMessage.platformIdString);
        assertNull(authorAndMessage.filteredMessage);
        assertTrue(authorAndMessage.feof());

        TextPacket121130 messageAndParams = decodeWire(
                writeMessageAndParamsWire(true, STANDARD_MESSAGE_AND_PARAMS_PLACEHOLDERS, TextPacket121130.TYPE_TRANSLATION,
                        "chat.type.text", new String[]{"Alex", "hi"}, "10002", "", null),
                false
        );
        assertTrue(messageAndParams.isLocalized);
        assertEquals(TextPacket121130.TYPE_TRANSLATION, messageAndParams.type);
        assertEquals("chat.type.text", messageAndParams.message);
        assertArrayEquals(new String[]{"Alex", "hi"}, messageAndParams.parameters);
        assertEquals("10002", messageAndParams.sendersXUID);
        assertEquals("", messageAndParams.platformIdString);
        assertNull(messageAndParams.filteredMessage);
        assertTrue(messageAndParams.feof());
    }

    @DisplayName("非固定长度或全空占位字符串应按变长字符串逐个跳过，不发生字段错位")
    @Test
    void decodesVariableLengthAndEmptyPlaceholderStringsWithoutMisalignment() {
        TextPacket121130 emptyPlaceholdersMessageOnly = decodeWire(
                writeMessageOnlyWire(false, new String[]{"", "", "", "", "", ""}, TextPacket121130.TYPE_SYSTEM,
                        "system notice", "xuid-0", "pf-0", null),
                false
        );
        assertEquals(TextPacket121130.TYPE_SYSTEM, emptyPlaceholdersMessageOnly.type);
        assertEquals("system notice", emptyPlaceholdersMessageOnly.message);
        assertEquals("xuid-0", emptyPlaceholdersMessageOnly.sendersXUID);
        assertEquals("pf-0", emptyPlaceholdersMessageOnly.platformIdString);
        assertNull(emptyPlaceholdersMessageOnly.filteredMessage);
        assertTrue(emptyPlaceholdersMessageOnly.feof());

        TextPacket121130 customPlaceholdersAuthor = decodeWire(
                writeAuthorAndMessageWire(false, new String[]{"a", "bc", "defgh"}, TextPacket121130.TYPE_CHAT,
                        "Alice", "aligned chat", null, "xuid-1", "pf-1", "clean"),
                false
        );
        assertEquals(TextPacket121130.TYPE_CHAT, customPlaceholdersAuthor.type);
        assertEquals("Alice", customPlaceholdersAuthor.primaryName);
        assertEquals("aligned chat", customPlaceholdersAuthor.message);
        assertEquals("xuid-1", customPlaceholdersAuthor.sendersXUID);
        assertEquals("pf-1", customPlaceholdersAuthor.platformIdString);
        assertEquals("clean", customPlaceholdersAuthor.filteredMessage);
        assertTrue(customPlaceholdersAuthor.feof());

        TextPacket121130 customPlaceholdersParams = decodeWire(
                writeMessageAndParamsWire(true, new String[]{"", "p", "custom-placeholder"}, TextPacket121130.TYPE_POPUP,
                        "popup.key", new String[]{"arg1"}, "xuid-2", "pf-2", null),
                false
        );
        assertEquals(TextPacket121130.TYPE_POPUP, customPlaceholdersParams.type);
        assertEquals("popup.key", customPlaceholdersParams.message);
        assertArrayEquals(new String[]{"arg1"}, customPlaceholdersParams.parameters);
        assertEquals("xuid-2", customPlaceholdersParams.sendersXUID);
        assertEquals("pf-2", customPlaceholdersParams.platformIdString);
        assertTrue(customPlaceholdersParams.feof());
    }

    @DisplayName("入站空 message 在三种 bodyType 下不应抛出 IndexOutOfBoundsException")
    @Test
    void allowsEmptyInboundMessageWithoutThrowing() {
        TextPacket121130 messageOnly = decodeWire(
                writeMessageOnlyWire(false, STANDARD_MESSAGE_ONLY_PLACEHOLDERS, TextPacket121130.TYPE_RAW,
                        "", "xuid-empty-0", "pf-empty-0", null),
                false
        );
        assertEquals(TextPacket121130.TYPE_RAW, messageOnly.type);
        assertEquals("", messageOnly.message);
        assertEquals("xuid-empty-0", messageOnly.sendersXUID);
        assertEquals("pf-empty-0", messageOnly.platformIdString);
        assertTrue(messageOnly.feof());

        TextPacket121130 authorAndMessage = decodeWire(
                writeAuthorAndMessageWire(false, STANDARD_AUTHOR_AND_MESSAGE_PLACEHOLDERS, TextPacket121130.TYPE_CHAT,
                        "Bob", "", new String[]{"p1", "p2"}, "xuid-empty-1", "pf-empty-1", ""),
                true
        );
        assertEquals(TextPacket121130.TYPE_CHAT, authorAndMessage.type);
        assertEquals("Bob", authorAndMessage.primaryName);
        assertEquals("", authorAndMessage.message);
        assertArrayEquals(new String[]{"p1", "p2"}, authorAndMessage.parameters);
        assertEquals("xuid-empty-1", authorAndMessage.sendersXUID);
        assertEquals("pf-empty-1", authorAndMessage.platformIdString);
        assertEquals("", authorAndMessage.filteredMessage);
        assertTrue(authorAndMessage.feof());

        TextPacket121130 messageAndParams = decodeWire(
                writeMessageAndParamsWire(true, STANDARD_MESSAGE_AND_PARAMS_PLACEHOLDERS, TextPacket121130.TYPE_TRANSLATION,
                        "", new String[]{"k"}, "xuid-empty-2", "pf-empty-2", null),
                false
        );
        assertEquals(TextPacket121130.TYPE_TRANSLATION, messageAndParams.type);
        assertEquals("", messageAndParams.message);
        assertArrayEquals(new String[]{"k"}, messageAndParams.parameters);
        assertTrue(messageAndParams.feof());
    }

    @DisplayName("出站 encode 仍将空消息替换为单空格并按标准 6 占位串编码")
    @Test
    void encodeStillSubstitutesEmptyMessageWithSingleSpace() {
        TextPacket121130 packet = new TextPacket121130();
        packet.type = TextPacket121130.TYPE_RAW;
        packet.message = "";
        packet.sendersXUID = "xuid-out";
        packet.platformIdString = "pf-out";
        packet.encode();

        BinaryStream wire = new BinaryStream(packet.getBuffer());
        assertEquals(TextPacket121130.NETWORK_ID, wire.getUnsignedVarInt());
        assertFalse(wire.getBoolean());
        assertEquals(TextPacket121130.BODY_TYPE_MESSAGE_ONLY, wire.getByte());
        for (String expectedPlaceholder : STANDARD_MESSAGE_ONLY_PLACEHOLDERS) {
            assertEquals(expectedPlaceholder, wire.getString());
        }
        assertEquals(TextPacket121130.TYPE_RAW, (byte) wire.getByte());
        assertEquals(" ", wire.getString());
        assertEquals("xuid-out", wire.getString());
        assertEquals("pf-out", wire.getString());
        assertNull(wire.getOptional(BinaryStream::getString));
        assertTrue(wire.feof());
    }

    @DisplayName("非法 bodyType、超长占位串、超长字段及超限参数数组必须显式拒绝")
    @Test
    void rejectsUnknownBodyTypeAndOversizedFields() {
        BinaryStream invalidBodyType = new BinaryStream();
        invalidBodyType.putBoolean(false);
        invalidBodyType.putByte(3);
        invalidBodyType.putString("");
        invalidBodyType.putString("");
        invalidBodyType.putBoolean(false);
        assertThrows(IllegalArgumentException.class, () -> decodeWire(invalidBodyType, false));

        String oversizedPlaceholder = "x".repeat(65);
        BinaryStream hugePlaceholderWire = writeMessageOnlyWire(
                false,
                new String[]{oversizedPlaceholder, "", "", "", "", ""},
                TextPacket121130.TYPE_RAW,
                "hi",
                "",
                "",
                null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(hugePlaceholderWire, false));

        BinaryStream truncatedPlaceholder = new BinaryStream();
        truncatedPlaceholder.putBoolean(false);
        truncatedPlaceholder.putByte(TextPacket121130.BODY_TYPE_MESSAGE_ONLY);
        truncatedPlaceholder.putUnsignedVarInt(10);
        truncatedPlaceholder.put(new byte[]{1, 2, 3});
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(truncatedPlaceholder, false));

        BinaryStream oversizedMessage = writeMessageOnlyWire(
                false, STANDARD_MESSAGE_ONLY_PLACEHOLDERS, TextPacket121130.TYPE_RAW,
                "m".repeat(65537), "", "", null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(oversizedMessage, false));

        BinaryStream oversizedAuthor = writeAuthorAndMessageWire(
                false, STANDARD_AUTHOR_AND_MESSAGE_PLACEHOLDERS, TextPacket121130.TYPE_CHAT,
                "a".repeat(257), "hi", null, "", "", null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(oversizedAuthor, false));

        BinaryStream oversizedXuid = writeMessageOnlyWire(
                false, STANDARD_MESSAGE_ONLY_PLACEHOLDERS, TextPacket121130.TYPE_RAW,
                "hi", "9".repeat(65), "", null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(oversizedXuid, false));

        BinaryStream oversizedPlatformId = writeMessageOnlyWire(
                false, STANDARD_MESSAGE_ONLY_PLACEHOLDERS, TextPacket121130.TYPE_RAW,
                "hi", "", "p".repeat(257), null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(oversizedPlatformId, false));

        String[] thirteenParams = new String[13];
        Arrays.fill(thirteenParams, "p");
        BinaryStream oversizedNeteaseParams = writeAuthorAndMessageWire(
                false, STANDARD_AUTHOR_AND_MESSAGE_PLACEHOLDERS, TextPacket121130.TYPE_CHAT,
                "Steve", "hi", thirteenParams, "", "", null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(oversizedNeteaseParams, true));

        BinaryStream oversizedStandardParams = writeMessageAndParamsWire(
                true, STANDARD_MESSAGE_AND_PARAMS_PLACEHOLDERS, TextPacket121130.TYPE_TRANSLATION,
                "key", new String[]{"1", "2", "3", "4", "5"}, "", "", null
        );
        assertThrows(IndexOutOfBoundsException.class, () -> decodeWire(oversizedStandardParams, false));
    }
}
