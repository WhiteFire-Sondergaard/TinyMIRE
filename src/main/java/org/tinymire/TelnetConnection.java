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
    private static final int TAB_WIDTH = 4;

    private final InputStream input;
    private final OutputStream output;

    TelnetConnection(InputStream input, OutputStream output) {
        this.input = input;
        this.output = output;
    }

    record InputLine(String text, boolean truncated, boolean rejected, boolean loginTransformed) {
        InputLine(String text, boolean truncated) {
            this(text, truncated, false, false);
        }

        InputLine(String text, boolean truncated, boolean rejected) {
            this(text, truncated, rejected, false);
        }
    }

    InputLine readLine() throws IOException {
        byte[] line = new byte[MAX_LINE_BYTES];
        int length = 0;
        boolean pendingCr = false;
        boolean truncated = false;
        boolean rejected = false;
        boolean loginTransformed = false;
        while (true) {
            int value = readDataByte();
            if (value == -1) {
                return null;
            }
            if (pendingCr) {
                pendingCr = false;
                if (value == '\n') {
                    return new InputLine(new String(line, 0, length, StandardCharsets.US_ASCII), truncated, rejected,
                            loginTransformed);
                }
                if (value == 0) {
                    loginTransformed = true;
                    continue;
                }
                rejected = true;
            }
            if (value == '\r') {
                pendingCr = true;
            } else if (value == '\n') {
                return new InputLine(new String(line, 0, length, StandardCharsets.US_ASCII), truncated, rejected,
                        loginTransformed);
            } else if (value == '\b' || value == 127) {
                if (length > 0) {
                    length--;
                }
            } else if (value == '\t') {
                loginTransformed = true;
                int spaces = TAB_WIDTH - length % TAB_WIDTH;
                for (int i = 0; i < spaces; i++) {
                    if (length < MAX_LINE_BYTES) {
                        line[length++] = ' ';
                    } else {
                        truncated = true;
                    }
                }
            } else if (value >= 32 && value <= 126) {
                if (length < MAX_LINE_BYTES) {
                    line[length++] = (byte) value;
                } else {
                    truncated = true;
                }
            } else {
                rejected = true;
            }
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
