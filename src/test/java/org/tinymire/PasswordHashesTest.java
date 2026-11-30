package org.tinymire;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import org.junit.Test;

public class PasswordHashesTest {
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    public void verifiesLibcryptBcryptAndHandlesTruncation() throws Exception {
        String hash = "$2a$04$abcdefghijklmnopqrstuuobFaEJANklW4I6zZpcLRbXjrME4Qa2m";
        assertTrue(PasswordHashes.verify(bytes("test-password"), hash));
        assertTrue(PasswordHashes.verify(bytes("test-password"), hash.replace("$2a$", "$2b$")));
        assertTrue(PasswordHashes.verify(bytes("test-password"), hash.replace("$2a$", "$2y$")));
        assertFalse(PasswordHashes.verify(bytes("wrong"), hash));
        assertFalse(PasswordHashes.verify(bytes("test-password"), PasswordHashes.LOCKED));
        assertFalse(PasswordHashes.verify(bytes("test-password"), null));
        String longHash = "$2a$04$abcdefghijklmnopqrstuusBdtCq5VHp1ZWh/QwIMafig7GoIpK9C";
        assertTrue(PasswordHashes.verify(bytes("A".repeat(72)), longHash));
        assertTrue(PasswordHashes.verify(bytes("A".repeat(72) + "B"), longHash));
        assertTrue(PasswordHashes.canMigrate(longHash, bytes("A".repeat(72))));
        assertFalse(PasswordHashes.canMigrate(longHash, bytes("A".repeat(72) + "B")));
    }

    @Test
    public void verifiesIndependentArgon2idVectorAndOwnHashes() throws Exception {
        String hash = "$argon2id$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg"
                + "$SigESwsv/MBmEkyUOYQwuo7OK+LnUtiouiGy/0F+fEg";
        assertTrue(PasswordHashes.verify(bytes("test-password"), hash));
        assertFalse(PasswordHashes.verify(bytes("wrong"), hash));
        String generated = PasswordHashes.argon2id(bytes("test-password"));
        assertTrue(PasswordHashes.verify(bytes("test-password"), generated));
        assertFalse(PasswordHashes.canMigrate(generated, bytes("test-password")));
    }

    @Test
    public void rejectsMalformedOrUnsupportedHashes() throws Exception {
        for (String hash : List.of("not-a-hash", "$2a$99$abcdefghijklmnopqrstuuobFaEJANklW4I6zZpcLRbXjrME4Qa2m",
                "$argon2id$v=19$m=65536,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg"
                        + "$SigESwsv/MBmEkyUOYQwuo7OK+LnUtiouiGy/0F+fEg")) {
            try {
                PasswordHashes.verify(bytes("test-password"), hash);
                fail("Invalid hash should be reported");
            } catch (SQLException expected) {
                assertTrue(expected.getMessage().contains("password hash")
                        || expected.getMessage().contains("work factor")
                        || expected.getMessage().contains("parameters"));
            }
        }
    }
}
