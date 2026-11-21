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
    public void handlesLineEndingsEscapedIacAndUtf8() throws IOException {
        byte[] input = {'a', '\r', 0, 'b', '\n', (byte) 0xc3, (byte) 0xa9,
                (byte) 255, (byte) 255, '\r', '\n'};
        TelnetConnection connection = new TelnetConnection(
                new ByteArrayInputStream(input), new ByteArrayOutputStream());
        assertEquals("a\rb", connection.readLine());
        assertEquals("é\uFFFD", connection.readLine());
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
}
