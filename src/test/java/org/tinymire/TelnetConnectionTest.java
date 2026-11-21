package org.tinymire;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;

public class TelnetConnectionTest {
    @Test
    public void handlesNegotiationAndSubnegotiationAmongText() throws IOException {
        byte[] input = {
            'h', (byte) 255, (byte) 253, 1, 'e',
            (byte) 255, (byte) 251, 31,
            (byte) 255, (byte) 254, 2, (byte) 255, (byte) 252, 3,
            (byte) 255, (byte) 250, 31, 0, (byte) 255, (byte) 255, (byte) 240,
            (byte) 255, (byte) 240, 'l', 'l', 'o', '\r', '\n'
        };
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        TelnetConnection connection = new TelnetConnection(new ByteArrayInputStream(input), output);
        assertEquals("hello", connection.readLine());
        assertArrayEquals(new byte[] {(byte) 255, (byte) 252, 1, (byte) 255, (byte) 254, 31},
                output.toByteArray());
        assertNull(connection.readLine());
    }

    @Test
    public void handlesLineEndingsEscapedIacAndNonAscii() throws IOException {
        byte[] input = {'a', '\r', 0, 'b', '\n', (byte) 0xc3, (byte) 0xa9,
                (byte) 255, (byte) 255, '\r', '\n'};
        TelnetConnection connection = new TelnetConnection(
                new ByteArrayInputStream(input), new ByteArrayOutputStream());
        assertEquals("ab", connection.readLine());
        assertEquals("", connection.readLine());
        assertNull(connection.readLine());
    }

    @Test
    public void acceptsOnlyPrintableAsciiAndHandlesEditing() throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        input.write('\b');
        input.write(127);
        for (int value = 0; value <= 255; value++) {
            if (value == '\b' || value == '\t' || value == '\n' || value == '\r' || value == 127) {
                continue;
            }
            input.write(value);
            if (value == 255) {
                input.write(value);
            }
        }
        input.write('\r');
        input.write('\n');
        input.write("ab\tc\bD".getBytes(StandardCharsets.US_ASCII));
        input.write(127);
        input.write("e\n".getBytes(StandardCharsets.US_ASCII));
        TelnetConnection connection = new TelnetConnection(
                new ByteArrayInputStream(input.toByteArray()), new ByteArrayOutputStream());
        StringBuilder printable = new StringBuilder();
        for (int value = 32; value <= 126; value++) {
            printable.append((char) value);
        }
        assertEquals(printable.toString(), connection.readLine());
        assertEquals("ab e", connection.readLine());
        assertNull(connection.readLine());
    }

    @Test
    public void sendsUtf8AndNetworkLineEndings() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        TelnetConnection connection = new TelnetConnection(new ByteArrayInputStream(new byte[0]), output);
        connection.sendLine("héllo");
        assertArrayEquals("héllo\r\n".getBytes(StandardCharsets.UTF_8), output.toByteArray());
    }

    @Test
    public void rejectsOversizedInputAndIncompleteCommands() throws IOException {
        byte[] line = new byte[4098];
        Arrays.fill(line, (byte) 'a');
        line[line.length - 1] = '\n';
        TelnetConnection connection = new TelnetConnection(
                new ByteArrayInputStream(line), new ByteArrayOutputStream());
        try {
            connection.readLine();
            fail("Expected line limit error");
        } catch (IOException expected) {
            assertEquals("Telnet input line exceeds 4096 bytes", expected.getMessage());
        }
        connection = new TelnetConnection(
                new ByteArrayInputStream(new byte[] {(byte) 255, (byte) 253}), new ByteArrayOutputStream());
        try {
            connection.readLine();
            fail("Expected incomplete command error");
        } catch (EOFException expected) {
            assertEquals("Incomplete Telnet command", expected.getMessage());
        }
    }

    @Test
    public void acceptsLineAtExactLimit() throws IOException {
        byte[] line = new byte[4098];
        Arrays.fill(line, 0, 4096, (byte) 'a');
        line[4096] = '\r';
        line[4097] = '\n';
        TelnetConnection connection = new TelnetConnection(
                new ByteArrayInputStream(line), new ByteArrayOutputStream());
        assertEquals(4096, connection.readLine().length());
    }

    @Test
    public void editsAtLimitBeforeAcceptingMoreCharacters() throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        for (int i = 0; i < 4096; i++) {
            input.write('a');
        }
        input.write(1);
        input.write('\b');
        input.write('b');
        input.write('\n');
        TelnetConnection connection = new TelnetConnection(
                new ByteArrayInputStream(input.toByteArray()), new ByteArrayOutputStream());
        String line = connection.readLine();
        assertEquals(4096, line.length());
        assertEquals('b', line.charAt(4095));
    }
}
