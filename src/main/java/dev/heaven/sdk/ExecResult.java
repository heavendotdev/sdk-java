package dev.heaven.sdk;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/**
 * A command run in a Computer: its standard output and error, combined, and
 * its exit status. A non-zero {@link #exitCode()} is the command's own
 * result, not a refusal, so it is not thrown.
 *
 * @param output the combined output; empty for a silent command
 * @param exitCode the command's exit status; 0 is success
 */
public record ExecResult(byte[] output, int exitCode) {

    public ExecResult {
        output = output == null ? new byte[0] : output.clone();
    }

    @Override
    public byte[] output() {
        return output.clone();
    }

    /** Whether the command exited 0. */
    public boolean ok() {
        return exitCode == 0;
    }

    /** The output as UTF-8, with undecodable bytes replaced. */
    public String text() {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(output))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * {@code GuestOutput}: {@code output} is base64, or null for a silent
     * command, which is no bytes.
     */
    static ExecResult fromJson(Map<String, Object> m) {
        String b64 = Fields.str(m, "output");
        byte[] out = b64 == null ? new byte[0] : Base64.getDecoder().decode(b64);
        if (!(m.get("exit_code") instanceof Number code)) {
            throw new IllegalArgumentException("exec's answer has no exit_code.");
        }
        return new ExecResult(out, code.intValue());
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ExecResult r && r.exitCode == exitCode && Arrays.equals(r.output, output);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(output) + exitCode;
    }

    @Override
    public String toString() {
        return "ExecResult{exitCode=" + exitCode + ", output=" + output.length + " bytes}";
    }
}
