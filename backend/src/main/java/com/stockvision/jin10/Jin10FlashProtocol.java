package com.stockvision.jin10;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;

/** Wire format of the public, signed-out Jin10 flash stream. */
final class Jin10FlashProtocol {
    static final int FLASH = 1000;
    static final int CALENDAR = 1001;
    static final int HISTORY = 1200;
    static final int HEARTBEAT = 1201;
    static final int LOGIN = 4002;

    private Jin10FlashProtocol() {}

    record Message(int opcode, JsonNode data, boolean fullHistory) {}

    static String sessionKey(byte[] handshake) {
        var reader = new Jin10Binary.Reader(handshake);
        reader.u32();
        long right = reader.u32();
        String key = reader.u32() + "." + right;
        int shift = key.charAt(0) % key.length();
        return key.substring(shift) + key.substring(0, shift);
    }

    static byte[] guestLogin(String key) {
        byte[] login = new Jin10Binary.Writer().u16(LOGIN).u32(0).string("")
                .string("others").u32(0).string("web").toByteArray();
        return Jin10Binary.xor(login, key);
    }

    static Message decode(byte[] packet, String key, ObjectMapper mapper) throws IOException {
        var reader = new Jin10Binary.Reader(Jin10Binary.xor(packet, key));
        int opcode = reader.u16();
        if (opcode == FLASH || opcode == CALENDAR || opcode == LOGIN) {
            return new Message(opcode, mapper.readTree(reader.string()), false);
        }
        if (opcode == HISTORY) {
            long count = reader.u32();
            if (count > 200) throw new IOException("Unexpected flash history size");
            ArrayNode rows = mapper.createArrayNode();
            for (int i = 0; i < count; i++) rows.add(mapper.readTree(reader.string()));
            return new Message(opcode, rows, reader.u32() == 1);
        }
        return new Message(opcode, null, false);
    }
}
