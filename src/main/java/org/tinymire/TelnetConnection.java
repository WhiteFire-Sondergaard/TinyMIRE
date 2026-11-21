package org.tinymire;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

final class TelnetConnection {
    private static final int IAC = 255;
    private static final int DONT = 254;
    private static final int DO = 253;
    private static final int WONT = 252;
    private static final int WILL = 251;
    private static final int SB = 250;
    private static final int SE = 240;
    private static final int MAX_LINE_BYTES = 4096;

    private final InputStream input;
    private final OutputStream output;

    TelnetConnection(InputStream input, OutputStream output) {
        this.input = input;
        this.output = output;
    }

    String readLine() throws IOException {
        byte[] line = new byte[MAX_LINE_BYTES];
        int length = 0;
        boolean pendingCr = false;
        while (true) {
            int value = readDataByte();
            if (value == -1) {
                return null;
            }
            if (pendingCr) {
                pendingCr = false;
                if (value == '\n') {
                    return new String(line, 0, length, StandardCharsets.US_ASCII);
                }
            }
            if (value == '\r') {
                pendingCr = true;
            } else if (value == '\n') {
                return new String(line, 0, length, StandardCharsets.US_ASCII);
            } else if (value == '\b' || value == 127) {
                if (length > 0) {
                    length--;
                }
            } else if (value == '\t' || (value >= 32 && value <= 126)) {
                if (length == MAX_LINE_BYTES) {
                    throw new LineTooLongException();
                }
                line[length++] = (byte) (value == '\t' ? ' ' : value);
            }
        }
    }

    static final class LineTooLongException extends IOException {
        LineTooLongException() {
            super("Telnet input line exceeds " + MAX_LINE_BYTES + " bytes");
        }
    }

    private int readDataByte() throws IOException {
        while (true) {
            int value = input.read();
            if (value != IAC) {
                return value;
            }
            int command = readRequiredByte();
            if (command == IAC) {
                return IAC;
            }
            if (command == DO || command == DONT || command == WILL || command == WONT) {
                int option = readRequiredByte();
                if (command == DO) {
                    sendCommand(WONT, option);
                } else if (command == WILL) {
                    sendCommand(DONT, option);
                }
            } else if (command == SB) {
                skipSubnegotiation();
            }
        }
    }

    private void skipSubnegotiation() throws IOException {
        while (true) {
            if (readRequiredByte() == IAC) {
                int command = readRequiredByte();
                if (command == SE) {
                    return;
                }
            }
        }
    }

    private int readRequiredByte() throws IOException {
        int value = input.read();
        if (value == -1) {
            throw new EOFException("Incomplete Telnet command");
        }
        return value;
    }

    private synchronized void sendCommand(int command, int option) throws IOException {
        output.write(IAC);
        output.write(command);
        output.write(option);
        output.flush();
    }

    synchronized void send(String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            output.write(unsigned);
            if (unsigned == IAC) {
                output.write(IAC);
            }
        }
        output.flush();
    }

    void sendLine(String text) throws IOException {
        send(text + "\r\n");
    }
}
