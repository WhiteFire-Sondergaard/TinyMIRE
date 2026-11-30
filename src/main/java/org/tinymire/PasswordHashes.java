package org.tinymire;

import com.password4j.Argon2Function;
import com.password4j.BcryptFunction;
import com.password4j.SaltGenerator;
import com.password4j.types.Argon2;
import com.password4j.types.Bcrypt;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class PasswordHashes {
    static final String LOCKED = "!UNSET_LOCKED_ACCOUNT!";
    static final String DUMMY = "$2a$12$abcdefghijklmnopqrstuupHEX/1FapAcOf9JDp/3zq0PT1sXjg2W";
    private static final Pattern BCRYPT = Pattern.compile("\\$2[aby]\\$(\\d{2})\\$[./A-Za-z0-9]{53}");
    private static final Pattern ARGON = Pattern.compile(
            "\\$argon2id\\$v=19\\$m=(\\d{1,6}),t=(\\d{1,2}),p=([1-4])\\$([A-Za-z0-9+/]{11,86})\\$([A-Za-z0-9+/]{22,86})");

    private static final class ArgonHolder {
        private static final Argon2Function FUNCTION = Argon2Function.getInstance(19456, 2, 1, 32, Argon2.ID);
    }

    private PasswordHashes() { }

    static boolean verify(byte[] password, String hash) throws SQLException {
        if (hash == null || hash.equals(LOCKED)) {
            BcryptFunction.getInstanceFromHash(DUMMY).check(password, DUMMY.getBytes(StandardCharsets.US_ASCII));
            return false;
        }
        Matcher bcrypt = BCRYPT.matcher(hash);
        Matcher argon = ARGON.matcher(hash);
        try {
            if (bcrypt.matches()) {
                int cost = Integer.parseInt(bcrypt.group(1));
                if (cost < 4 || cost > 16) {
                    throw new SQLException("Stored bcrypt work factor is outside the supported range");
                }
                return BcryptFunction.getInstanceFromHash(hash).check(password, hash.getBytes(StandardCharsets.US_ASCII));
            }
            if (argon.matches()) {
                int memory = Integer.parseInt(argon.group(1));
                int iterations = Integer.parseInt(argon.group(2));
                int parallelism = Integer.parseInt(argon.group(3));
                int saltLength = Base64.getDecoder().decode(argon.group(4)).length;
                int resultLength = Base64.getDecoder().decode(argon.group(5)).length;
                if (memory != 19456 || iterations != 2 || parallelism != 1
                        || saltLength < 8 || saltLength > 64 || resultLength != 32) {
                    throw new SQLException("Stored Argon2id parameters are outside the supported range");
                }
                return ArgonHolder.FUNCTION.check(password, hash.getBytes(StandardCharsets.US_ASCII));
            }
        } catch (IllegalArgumentException e) {
            throw new SQLException("Invalid stored password hash");
        }
        throw new SQLException("Unsupported or invalid stored password hash");
    }

    static String bcrypt(byte[] password) {
        return BcryptFunction.getInstance(Bcrypt.A, 12).hash(password).getResult();
    }

    static String argon2id(byte[] password) {
        return ArgonHolder.FUNCTION.hash(password, SaltGenerator.generate(16)).getResult();
    }

    static boolean canMigrate(String hash, byte[] password) {
        return hash != null && BCRYPT.matcher(hash).matches() && password.length <= 72;
    }
}
