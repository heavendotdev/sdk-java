package dev.heaven.sdk;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Decodes UTF-8 that arrives in pieces. A read can end in the middle of a
 * character, which then comes whole with the next piece. Bytes that are not
 * text are replaced.
 */
final class Utf8 {
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
    /** The start of a character that the last piece cut off. */
    private byte[] rest = new byte[0];

    /** The text of {@code piece}. At the {@code last} one, a character whose end never came is replaced. */
    String decode(byte[] piece, boolean last) {
        var in = ByteBuffer.allocate(rest.length + piece.length).put(rest).put(piece).flip();
        var out = CharBuffer.allocate(in.remaining() + 1);
        decoder.decode(in, out, last);
        rest = new byte[in.remaining()];
        in.get(rest);
        return out.flip().toString();
    }
}
